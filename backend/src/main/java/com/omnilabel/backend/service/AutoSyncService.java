package com.omnilabel.backend.service;

import com.omnilabel.backend.dto.EmailDto;
import com.omnilabel.backend.model.*;
import com.omnilabel.backend.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Labels new mail in the background while OmniLabel is running. Off until the user turns it on.
 *
 * Each run covers everything received since the last clean run, so time spent switched off,
 * asleep or offline is caught up rather than skipped.
 */
@Service
public class AutoSyncService {

    private static final Logger log = LoggerFactory.getLogger(AutoSyncService.class);

    public static final int DEFAULT_INTERVAL_MINUTES = 10;
    private static final Duration MAX_RETRY_DELAY = Duration.ofMinutes(10);
    private static final Duration[] RETRY_DELAYS = {
            Duration.ofMinutes(1), Duration.ofMinutes(2), Duration.ofMinutes(5), MAX_RETRY_DELAY};
    /** Re-check a little before the saved moment, because Gmail can list a message late. */
    private static final Duration OVERLAP = Duration.ofHours(1);
    private static final int CHUNK = 48;
    /** A few emails that stay unreadable for this many runs are skipped, so they cannot block new mail. */
    private static final int MAX_UNREADABLE = 5;
    private static final int UNREADABLE_RUNS = 5;

    private final AutoSyncStateRepository stateRepository;
    private final GmailClient gmailClient;
    private final MlClient mlClient;
    private final LabelSyncService labelSyncService;
    private final SmartLabelRepository smartLabelRepository;
    private final LabeledEmailRepository labeledEmailRepository;
    private final CachedEmailRepository cachedEmailRepository;
    private final IgnoredEmailRepository ignoredEmailRepository;
    private final boolean scheduled;

    private final AtomicBoolean running = new AtomicBoolean(false);
    /** When to run regardless of the schedule: right after turning on, or after a failed run. */
    private volatile Instant retryAt = null;
    private volatile String status = "waiting";
    private volatile String message = "";
    private volatile long changes = 0;
    private int failedRuns = 0;
    private int unreadableRuns = 0;

    public AutoSyncService(AutoSyncStateRepository stateRepository, GmailClient gmailClient, MlClient mlClient,
                           LabelSyncService labelSyncService, SmartLabelRepository smartLabelRepository,
                           LabeledEmailRepository labeledEmailRepository, CachedEmailRepository cachedEmailRepository,
                           IgnoredEmailRepository ignoredEmailRepository,
                           @Value("${omnilabel.auto-sync.scheduled:true}") boolean scheduled) {
        this.stateRepository = stateRepository;
        this.gmailClient = gmailClient;
        this.mlClient = mlClient;
        this.labelSyncService = labelSyncService;
        this.smartLabelRepository = smartLabelRepository;
        this.labeledEmailRepository = labeledEmailRepository;
        this.cachedEmailRepository = cachedEmailRepository;
        this.ignoredEmailRepository = ignoredEmailRepository;
        this.scheduled = scheduled;
    }

    public record Snapshot(boolean enabled, boolean running, String status, String message,
                           Instant lastSuccessAt, long changes, int intervalMinutes, LocalTime dailyAt,
                           Instant nextCheckAt) {}

    public Snapshot snapshot() {
        AutoSyncState state = state();
        return state.isEnabled()
                ? new Snapshot(true, running.get(), status, message, state.getLastSuccessAt(), changes,
                        interval(state), state.getDailyAt(), retryAt != null ? retryAt : nextScheduled(state))
                : new Snapshot(false, false, "off", "", state.getLastSuccessAt(), changes,
                        interval(state), state.getDailyAt(), null);
    }

    /** Changing the schedule never skips mail, because each run starts from where the last one ended. */
    public synchronized void setSchedule(int intervalMinutes, LocalTime dailyAt) {
        AutoSyncState state = state();
        state.setIntervalMinutes(intervalMinutes);
        state.setDailyAt(dailyAt == null ? null : dailyAt.truncatedTo(ChronoUnit.MINUTES));
        stateRepository.saveAndFlush(state);
    }

    private static int interval(AutoSyncState state) {
        return state.getIntervalMinutes() == null ? DEFAULT_INTERVAL_MINUTES : state.getIntervalMinutes();
    }

    /**
     * Counted from the last clean run, which is saved, so restarting does not cause an extra check
     * and a daily check missed while the computer was off is already due when it comes back on.
     */
    private static Instant nextScheduled(AutoSyncState state) {
        Instant last = state.getSyncedThrough();
        if (last == null) return Instant.EPOCH;
        if (state.getDailyAt() == null) {
            return last.plus(Duration.ofMinutes(interval(state))).truncatedTo(ChronoUnit.SECONDS);
        }
        ZonedDateTime local = last.atZone(ZoneId.systemDefault());
        Instant sameDay = local.toLocalDate().atTime(state.getDailyAt()).atZone(local.getZone()).toInstant();
        return sameDay.isAfter(last) ? sameDay
                : local.toLocalDate().plusDays(1).atTime(state.getDailyAt()).atZone(local.getZone()).toInstant();
    }

    /** Turning it on covers mail from now on. Older mail is what "Add emails" is for. */
    public synchronized void setEnabled(boolean enabled) {
        AutoSyncState state = state();
        if (state.isEnabled() == enabled) return;
        state.setEnabled(enabled);
        if (enabled) {
            state.setSyncedThrough(Instant.now());
            failedRuns = 0;
            unreadableRuns = 0;
            status = "waiting";
            message = "First check starts within a minute";
            retryAt = Instant.EPOCH;
        }
        stateRepository.saveAndFlush(state);
        log.info("Automatic sync turned {}", enabled ? "on" : "off");
    }

    /**
     * Wakes often and compares clock times, so a computer returning from sleep syncs right away
     * instead of finishing a wait that was paused.
     */
    @Scheduled(initialDelay = 20_000, fixedDelay = 20_000)
    void tick() {
        if (scheduled) runIfDue(Instant.now());
    }

    void runIfDue(Instant now) {
        AutoSyncState state = state();
        if (!state.isEnabled() || !isDue(state, now)) return;
        if (!running.compareAndSet(false, true)) return;
        try {
            run(now);
        } finally {
            running.set(false);
        }
    }

    private boolean isDue(AutoSyncState state, Instant now) {
        Instant retry = retryAt;
        boolean clockMovedBack = retry != null
                ? retry.isAfter(now.plus(MAX_RETRY_DELAY))
                : state.getSyncedThrough() != null && state.getSyncedThrough().isAfter(now.plusSeconds(1));
        return clockMovedBack || !now.isBefore(retry != null ? retry : nextScheduled(state));
    }

    private void run(Instant now) {
        try {
            Instant saved = state().getSyncedThrough();
            Instant since = saved == null || saved.isAfter(now) ? now : saved;
            Result result = gmailClient.runUnattended(() -> syncSince(since));
            if (result.stopped()) return;

            boolean clean = result.unreadable() == 0;
            unreadableRuns = clean ? 0 : unreadableRuns + 1;
            boolean giveUp = !clean && result.unreadable() <= MAX_UNREADABLE && unreadableRuns >= UNREADABLE_RUNS;
            if (!clean && !giveUp) {
                retryLater(now, count(result.unreadable()) + " could not be read from Gmail");
                return;
            }
            if (giveUp) {
                log.warn("Skipping {} emails that stayed unreadable for {} runs", result.unreadable(), unreadableRuns);
                unreadableRuns = 0;
            }
            markSuccess(now);
            failedRuns = 0;
            retryAt = null;
            status = "ok";
            List<String> notes = new ArrayList<>(result.notes());
            if (giveUp) notes.add(count(result.unreadable()) + " could not be read and were skipped");
            message = notes.isEmpty()
                    ? (result.labeled() == 0 ? "No new emails to label" : count(result.labeled()) + " labeled")
                    : String.join(". ", notes);
        } catch (GmailClient.SignInRequiredException e) {
            status = "sign-in-needed";
            message = "Google sign-in is needed. Click \"Add emails\" on a trained label to sign in.";
            retryAt = now.plus(RETRY_DELAYS[0]);
        } catch (ServiceDownException e) {
            log.warn("Automatic sync could not finish: {}", e.getCause().getMessage());
            retryLater(now, e.getMessage());
        } catch (Exception e) {
            log.warn("Automatic sync could not finish: {}", e.toString());
            retryLater(now, "Something went wrong while syncing");
        }
    }

    private void retryLater(Instant now, String reason) {
        Duration delay = RETRY_DELAYS[Math.min(failedRuns++, RETRY_DELAYS.length - 1)];
        retryAt = now.plus(delay);
        status = "retrying";
        message = reason + ". Trying again in " + delay.toMinutes() + (delay.toMinutes() == 1 ? " minute." : " minutes.");
    }

    private synchronized void markSuccess(Instant startedAt) {
        AutoSyncState state = state();
        if (!state.isEnabled()) return;
        state.setSyncedThrough(startedAt);
        state.setLastSuccessAt(Instant.now());
        stateRepository.saveAndFlush(state);
    }

    private AutoSyncState state() {
        return stateRepository.findById(AutoSyncState.ID).orElseGet(AutoSyncState::new);
    }

    private static String count(int n) {
        return n + (n == 1 ? " email" : " emails");
    }

    private record Result(int labeled, int unreadable, List<String> notes, boolean stopped) {}

    private static class ServiceDownException extends RuntimeException {
        ServiceDownException(String message, Exception cause) {
            super(message, cause);
        }
    }

    private Result syncSince(Instant since) {
        List<String> notes = new ArrayList<>();
        List<String> ids;
        List<SmartLabel> labels;
        try {
            ids = gmailClient.listMessageIdsSince(since.minus(OVERLAP));
            log.info("Automatic sync: {} emails to check since {}", ids.size(), since.minus(OVERLAP));
            labels = lineUpWithGmail(notes);
        } catch (GmailClient.SignInRequiredException e) {
            throw e;
        } catch (Exception e) {
            throw new ServiceDownException("Could not reach Gmail", e);
        }

        int labeled = 0;
        int unreadable = 0;
        for (int i = 0; i < ids.size() && !labels.isEmpty(); i += CHUNK) {
            if (!state().isEnabled()) return new Result(labeled, unreadable, notes, true);
            GmailClient.FetchResult fetched;
            try {
                fetched = gmailClient.fetchEmails(ids.subList(i, Math.min(i + CHUNK, ids.size())), this::fromCache);
            } catch (GmailClient.SignInRequiredException e) {
                throw e;
            } catch (Exception e) {
                throw new ServiceDownException("Could not reach Gmail", e);
            }
            unreadable += fetched.failures();
            int added = labelChunk(labels, fetched.emails(), notes);
            labeled += added;
            if (added > 0) changes++;
        }
        return new Result(labeled, unreadable, notes, false);
    }

    /**
     * Picks up labels the user added or removed in Gmail and retries tags that did not go through. Returns
     * the labels to use. A label the user deleted in Gmail is left alone, because recreating it
     * behind their back would undo their choice.
     */
    private List<SmartLabel> lineUpWithGmail(List<String> notes) throws Exception {
        List<SmartLabel> usable = new ArrayList<>();
        for (SmartLabel label : smartLabelRepository.findAll()) {
            if (!labelSyncService.usesTrainedModel(label.getId())) continue;
            boolean usedBefore = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(label.getId())
                    .stream().anyMatch(LabeledEmail::isGmailTagged);
            if (usedBefore && gmailClient.fetchLabelId(label.getGmailLabelName()) == null) {
                notes.add("\"" + label.getName() + "\" was deleted or renamed in Gmail, so it was skipped. "
                        + "Use \"Add emails\" to bring it back");
                continue;
            }
            labelSyncService.automaticSyncLock().lock();
            try {
                if (labelSyncService.learnFromGmail(label)) {
                    changes++;
                    labelSyncService.retrainLabel(label.getId());
                }
            } catch (Exception e) {
                log.warn("Could not line up '{}' with Gmail: {}", label.getName(), e.getMessage());
            } finally {
                labelSyncService.automaticSyncLock().unlock();
            }
            usable.add(label);
        }
        if (usable.isEmpty() && notes.isEmpty()) {
            notes.add("No trained labels yet. Pick examples for a label to start");
        }
        return usable;
    }

    private EmailDto fromCache(String id) {
        return cachedEmailRepository.findById(id)
                .map(c -> new EmailDto(c.getId(), c.getSender(), c.getSubject(), c.getSnippet(), "",
                        c.getEmailDate() != null ? c.getEmailDate().toEpochMilli() : 0L,
                        Boolean.TRUE.equals(c.getIsPromotional())))
                .orElse(null);
    }

    private int labelChunk(List<SmartLabel> labels, List<EmailDto> emails, List<String> notes) {
        if (emails.isEmpty()) return 0;
        for (EmailDto e : emails) {
            if (!cachedEmailRepository.existsById(e.id())) {
                cachedEmailRepository.save(new CachedEmail(e.id(), e.from(), e.subject(), e.snippet(), received(e), e.isPromotional()));
            }
        }
        labelSyncService.automaticSyncLock().lock();
        try {
            // Skip emails already labeled or rejected, per label
            Map<Long, Set<String>> settled = new HashMap<>();
            for (SmartLabel label : labels) {
                Set<String> done = ignoredEmailRepository.findBySmartLabelId(label.getId()).stream()
                        .map(IgnoredEmail::getEmailId).collect(Collectors.toSet());
                labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(label.getId()).forEach(e -> done.add(e.getId()));
                settled.put(label.getId(), done);
            }
            List<EmailDto> open = emails.stream()
                    .filter(e -> settled.values().stream().anyMatch(done -> !done.contains(e.id()))).toList();
            if (open.isEmpty()) return 0;

            Map<String, List<MlClient.TrainedItemResult>> scores = classify(labels, open, notes);
            Map<String, EmailDto> byId = open.stream().collect(Collectors.toMap(EmailDto::id, e -> e));
            int added = 0;
            for (SmartLabel label : labels) {
                List<String> matches = new ArrayList<>();
                for (MlClient.TrainedItemResult r : scores.getOrDefault(LabelSyncService.modelKey(label), List.of())) {
                    if (!r.is_match() || settled.get(label.getId()).contains(r.id())) continue;
                    EmailDto e = byId.get(r.id());
                    labeledEmailRepository.save(new LabeledEmail(e.id(), label, e.from(), e.subject(), e.snippet(),
                            received(e), (float) r.score(), "auto-sync"));
                    matches.add(e.id());
                }
                labelSyncService.tagInGmail(label.getId(), label.getGmailLabelName(), matches);
                added += matches.size();
            }
            return added;
        } finally {
            labelSyncService.automaticSyncLock().unlock();
        }
    }

    /** Scores each email against every label at once, retraining labels the ML service has forgotten. */
    private Map<String, List<MlClient.TrainedItemResult>> classify(List<SmartLabel> labels, List<EmailDto> emails, List<String> notes) {
        List<MlClient.EmailBatchItem> items = emails.stream()
                .map(e -> new MlClient.EmailBatchItem(e.id(), e.from(), e.subject(), e.snippet(), e.isPromotional())).toList();
        List<String> keys = labels.stream().map(LabelSyncService::modelKey).toList();
        try {
            MlClient.MultiLabelClassifyResponse resp = mlClient.classifyTrainedBatch(keys, items);
            if (!resp.missing_label_ids().isEmpty()) {
                for (SmartLabel label : labels) {
                    if (resp.missing_label_ids().contains(LabelSyncService.modelKey(label))
                            && !labelSyncService.retrainLabel(label.getId())) {
                        String note = "\"" + label.getName() + "\" could not be trained yet, so it was skipped";
                        if (!notes.contains(note)) notes.add(note);
                    }
                }
                resp = mlClient.classifyTrainedBatch(keys, items);
            }
            return resp.results_by_label();
        } catch (Exception e) {
            throw new ServiceDownException("The ML service is not responding", e);
        }
    }

    private static Instant received(EmailDto e) {
        return e.internalDate() > 0 ? Instant.ofEpochMilli(e.internalDate()) : Instant.now();
    }
}
