package com.omnilabel.backend.service;

import com.omnilabel.backend.dto.EmailDto;
import com.omnilabel.backend.dto.SyncProgressEvent;
import com.omnilabel.backend.dto.SyncResultDto;
import com.omnilabel.backend.model.CachedEmail;
import com.omnilabel.backend.model.GmailMember;
import com.omnilabel.backend.model.IgnoredEmail;
import com.omnilabel.backend.model.LabeledEmail;
import com.omnilabel.backend.model.SmartLabel;
import com.omnilabel.backend.repository.CachedEmailRepository;
import com.omnilabel.backend.repository.GmailMemberRepository;
import com.omnilabel.backend.repository.IgnoredEmailRepository;
import com.omnilabel.backend.repository.LabeledEmailRepository;
import com.omnilabel.backend.repository.SmartLabelRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

@Service
public class LabelSyncService {

    private static final Logger log = LoggerFactory.getLogger(LabelSyncService.class);
    private static final java.util.concurrent.ExecutorService GMAIL_TAGGING_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(8);

    private final GmailClient gmailClient;
    private final MlClient mlClient;
    private final SmartLabelRepository smartLabelRepository;
    private final LabeledEmailRepository labeledEmailRepository;
    private final CachedEmailRepository cachedEmailRepository;
    private final IgnoredEmailRepository ignoredEmailRepository;
    private final GmailMemberRepository gmailMemberRepository;

    public LabelSyncService(GmailClient gmailClient,
                            MlClient mlClient,
                            SmartLabelRepository smartLabelRepository,
                            LabeledEmailRepository labeledEmailRepository,
                            CachedEmailRepository cachedEmailRepository,
                            IgnoredEmailRepository ignoredEmailRepository,
                            GmailMemberRepository gmailMemberRepository) {
        this.gmailClient = gmailClient;
        this.mlClient = mlClient;
        this.smartLabelRepository = smartLabelRepository;
        this.labeledEmailRepository = labeledEmailRepository;
        this.cachedEmailRepository = cachedEmailRepository;
        this.ignoredEmailRepository = ignoredEmailRepository;
        this.gmailMemberRepository = gmailMemberRepository;
    }

    public static final int DESIGN_K = 10;
    public static final int CLIFF_TARGET = 40;
    private static final int SAMPLED_NEG_TARGET = 200;
    private static final int SYNC_DIFF_MAX_CHECK = 30;
    /** Emails labeled in Gmail that one check reads. The rest wait for the next check. */
    private static final int MAX_LEARNED_PER_CHECK = 50;
    /** Stop calling ml-service after this many failed batches in a row, so an outage cannot stall a sync. */
    private static final int MAX_CONSECUTIVE_BATCH_FAILURES = 2;

    /**
     * Manual syncs share the read side; automatic sync takes the write side one batch at a time.
     * This stops both from saving the same email at once.
     */
    private final ReentrantReadWriteLock syncLock = new ReentrantReadWriteLock(true);

    /** Spring wraps this class in a proxy, where fields are null, so other classes need a method. */
    public Lock automaticSyncLock() {
        return syncLock.writeLock();
    }

    @PostConstruct
    public void warmupCache() {
        try {
            long cachedCount = cachedEmailRepository.count();
            if (cachedCount < labeledEmailRepository.count()) {
                labeledEmailRepository.findAll().forEach(le -> {
                    if (!cachedEmailRepository.existsById(le.getId())) {
                        cachedEmailRepository.save(new CachedEmail(le.getId(), le.getSender(), le.getSubject(), le.getSnippet(), le.getEmailDate()));
                    }
                });
                log.info("Warmed up global email cache with {} emails", cachedEmailRepository.count());
            }
        } catch (Exception e) {
            log.warn("Cache warm-up exception: {}", e.getMessage());
        }
    }

    /**
     * Startup re-warm: asynchronously retrain all labels that already have enough
     * examples/confirmations so ml-service restarts never leave labels untrained.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void rewarmTrainedModelsAsync() {
        GMAIL_TAGGING_POOL.submit(() -> {
            try {
                List<SmartLabel> labels = smartLabelRepository.findAll();
                for (SmartLabel label : labels) {
                    try {
                        if (getPositiveCount(label.getId()) > 0) {
                            retrainLabel(label.getId());
                        }
                    } catch (Exception e) {
                        log.debug("Startup re-warm skipped for '{}': {}", label.getName(), e.getMessage());
                    }
                }
            } catch (Exception e) {
                log.debug("Startup re-warm exception: {}", e.getMessage());
            }
        });
    }

    public long getPositiveCount(Long labelId) {
        return labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(labelId).stream()
                .filter(le -> le.isExample() || le.isUserCorrected())
                .count();
    }

    public long getExampleCount(Long labelId) {
        return labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(labelId).stream()
                .filter(LabeledEmail::isExample)
                .count();
    }

    public long getConfirmedCount(Long labelId) {
        return labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(labelId).stream()
                .filter(le -> le.isUserCorrected() && !le.isExample())
                .count();
    }

    public long getUnlabelCount(Long labelId) {
        return ignoredEmailRepository.findBySmartLabelId(labelId).size();
    }

    public boolean usesTrainedModel(Long labelId) {
        return getPositiveCount(labelId) > 0;
    }

    /**
     * Build a cleaner-negative training set owned by the backend DB:
     *   - Positives: user-picked seed examples + explicit confirmations.
     *   - Explicit negatives: IgnoredEmail rows (from UI or Gmail sync-diff) — NEVER filtered by ML service.
     *   - Sampled negatives: up to 200 deterministic random emails from CachedEmail excluding
     *     current label emails and explicit ignores (ML service drops cosine > 0.45 to positives).
     *   - Other-label examples: seed/confirmed positives from OTHER SmartLabels (ML service keeps
     *     only those with cosine <= 0.75 to guard against cross-label overlap).
     */
    @Transactional
    public boolean retrainLabel(Long labelId) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));

        List<LabeledEmail> allLabelEmails = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(labelId);
        Set<String> currentLabelIds = allLabelEmails.stream().map(LabeledEmail::getId).collect(Collectors.toSet());

        List<MlClient.EmailBatchItem> positives = allLabelEmails.stream()
                .filter(le -> le.isExample() || le.isUserCorrected())
                .map(le -> new MlClient.EmailBatchItem(le.getId(), safe(le.getSender()), safe(le.getSubject()), safe(le.getSnippet()), false))
                .toList();

        if (positives.isEmpty()) {
            log.debug("Skipping retrain for '{}': no positive examples/confirmations yet", label.getName());
            return false;
        }

        Set<String> ignoredIds = ignoredEmailRepository.findBySmartLabelId(labelId).stream()
                .map(IgnoredEmail::getEmailId)
                .collect(Collectors.toSet());

        // 1. Explicit hard negatives (user rejections) — NEVER filtered
        List<MlClient.EmailBatchItem> explicitNegatives = new ArrayList<>();
        Set<String> explicitIds = new HashSet<>();
        for (String igId : ignoredIds) {
            cachedEmailRepository.findById(igId).ifPresent(ce -> {
                if (explicitIds.add(ce.getId())) {
                    explicitNegatives.add(toBatchItem(ce));
                }
            });
        }

        // 2. Deterministic sampled unlabeled negatives (up to 200)
        List<CachedEmail> pool = cachedEmailRepository.findAll().stream()
                .filter(ce -> !currentLabelIds.contains(ce.getId()) && !explicitIds.contains(ce.getId()))
                .collect(Collectors.toCollection(ArrayList::new));
        Collections.shuffle(pool, new Random(42L + labelId));
        List<MlClient.EmailBatchItem> sampledNegatives = new ArrayList<>();
        for (CachedEmail ce : pool) {
            if (sampledNegatives.size() >= SAMPLED_NEG_TARGET) {
                break;
            }
            sampledNegatives.add(toBatchItem(ce));
        }

        // 3. Other labels' seed/confirmed examples (cross-label overlap guarded by cosine <= 0.75 in ml-service)
        List<MlClient.EmailBatchItem> otherLabelExamples = new ArrayList<>();
        Set<String> otherIds = new HashSet<>();
        for (LabeledEmail le : labeledEmailRepository.findAll()) {
            if (le.getSmartLabel() == null || Objects.equals(le.getSmartLabel().getId(), labelId)) {
                continue;
            }
            if (!(le.isExample() || le.isUserCorrected())) {
                continue;
            }
            if (currentLabelIds.contains(le.getId()) || explicitIds.contains(le.getId())) {
                continue;
            }
            if (otherIds.add(le.getId())) {
                otherLabelExamples.add(new MlClient.EmailBatchItem(
                        le.getId(), safe(le.getSender()), safe(le.getSubject()), safe(le.getSnippet()), false
                ));
            }
        }

        if (explicitNegatives.isEmpty() && sampledNegatives.isEmpty() && otherLabelExamples.isEmpty()) {
            log.debug("Skipping retrain for '{}': no negative emails in cache yet", label.getName());
            return false;
        }

        int nextVersion = label.getModelVersion() + 1;
        MlClient.TrainLabelResponse resp = mlClient.trainLabel(
                modelKey(label),
                positives,
                explicitNegatives,
                sampledNegatives,
                otherLabelExamples,
                nextVersion
        );
        if (resp.applied()) {
            label.setModelVersion(resp.version());
            label.setLastTrainedAt(Instant.now());
            smartLabelRepository.save(label);
            log.info(
                    "Trained label '{}' v{} ({} pos, {} neg [exp={}, smp={}/{} drop, oth=+{} /{} drop], {}ms)",
                    label.getName(),
                    resp.version(),
                    resp.positives(),
                    resp.negatives(),
                    resp.explicit_negatives_kept(),
                    resp.sampled_negatives_kept(),
                    resp.sampled_negatives_dropped(),
                    resp.other_label_negatives_added(),
                    resp.other_label_negatives_dropped(),
                    resp.train_ms()
            );
        }
        return resp.applied();
    }

    /** Key for a label's model in ml-service. IDs are never reused, unlike slugs. */
    static String modelKey(SmartLabel label) {
        return "label-" + label.getId();
    }

    /**
     * Tag emails in Gmail in the background and record which ones Gmail accepted. Anything that
     * fails stays pending and is retried by the next sync. Waits for the current transaction to
     * commit so the rows are visible when the result is recorded.
     */
    private void tagInGmailAsync(SmartLabel label, Collection<String> messageIds) {
        Long labelId = label.getId();
        String gmailLabel = label.getGmailLabelName();
        List<String> ids = List.copyOf(messageIds);
        Runnable submit = () -> GMAIL_TAGGING_POOL.submit(() -> {
            try {
                tagInGmail(labelId, gmailLabel, ids);
            } catch (Exception e) {
                log.warn("Tagging in Gmail failed for '{}', will retry on next sync: {}", gmailLabel, e.getMessage());
            }
        });
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    submit.run();
                }
            });
        } else {
            submit.run();
        }
    }

    public void tagInGmail(Long labelId, String gmailLabel, Collection<String> messageIds) {
        if (messageIds.isEmpty()) return;
        Set<String> tagged = gmailClient.batchAddLabel(new ArrayList<>(messageIds), gmailLabel);
        if (!tagged.isEmpty()) {
            labeledEmailRepository.setGmailTagged(labelId, tagged, true);
            // So a label we added is never mistaken for one the user added, even after its row is gone
            rememberGmailMembers(labelId, tagged);
        }
    }

    private void rememberGmailMembers(Long labelId, Collection<String> ids) {
        Set<String> known = gmailMemberRepository.findEmailIds(labelId);
        gmailMemberRepository.saveAll(ids.stream().filter(id -> !known.contains(id)).distinct()
                .map(id -> new GmailMember(labelId, id)).toList());
    }

    /** Call when a label is deleted, here or in Gmail. */
    public void forgetGmailMembers(Long labelId, boolean labelIsNowEmpty) {
        gmailMemberRepository.deleteByLabel(labelId);
        smartLabelRepository.setGmailMembersKnown(labelId, labelIsNowEmpty);
    }

    /**
     * Bring Gmail and the DB back in line before a sync:
     *   1. If the whole Gmail label is gone, queue its emails for re-tagging.
     *   2. Retry tags Gmail has not accepted yet.
     *   3. Record emails the user unlabeled in Gmail as rejections.
     *   4. Learn from emails the user labeled in Gmail.
     * Only a message Gmail confirms is present without the label counts as an unlabel.
     * Returns true if the user changed anything there (caller should retrain).
     */
    public boolean learnFromGmail(SmartLabel label) throws Exception {
        List<LabeledEmail> existing = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(label.getId());
        String gmailLabelId = gmailClient.fetchLabelId(label.getGmailLabelName());
        if (gmailLabelId == null) {
            List<String> ids = existing.stream().map(LabeledEmail::getId).toList();
            if (!ids.isEmpty()) {
                // Mark pending before recreating the label, so a failed re-tag cannot look like an unlabel
                labeledEmailRepository.setGmailTagged(label.getId(), ids, false);
            }
            gmailClient.ensureLabelExists(label.getGmailLabelName());
            forgetGmailMembers(label.getId(), true);
            tagInGmail(label.getId(), label.getGmailLabelName(), ids);
            return false;
        }
        tagInGmail(label.getId(), label.getGmailLabelName(),
                existing.stream().filter(le -> !le.isGmailTagged()).map(LabeledEmail::getId).toList());

        Set<String> inGmail = new HashSet<>(gmailClient.listMessageIdsWithLabel(gmailLabelId));
        int checked = 0;
        boolean changed = false;
        for (LabeledEmail le : existing) {
            if (checked >= SYNC_DIFF_MAX_CHECK) break;
            if (!le.isGmailTagged() || inGmail.contains(le.getId())) continue;
            checked++;
            GmailClient.MessageState state = gmailClient.getMessageState(le.getId());
            if (state.status() == GmailClient.MessageState.Status.PRESENT && !state.labelIds().contains(gmailLabelId)) {
                recordRejection(le.getId(), label.getId());
                labeledEmailRepository.delete(le);
                changed = true;
                log.info("Sync-diff detected Gmail unlabel for {} under '{}'", le.getId(), label.getName());
            }
        }
        return learnAddedInGmail(label, inGmail) > 0 || changed;
    }

    /**
     * Emails that newly appeared under the label in Gmail were put there by the user, so each one is
     * a confirmed example. The first look only records what is there: those labels may be old, or
     * left over from an earlier removal that Gmail did not accept.
     */
    private int learnAddedInGmail(SmartLabel label, Set<String> inGmail) throws Exception {
        Long labelId = label.getId();
        if (inGmail.size() >= GmailClient.LABEL_LISTING_LIMIT) {
            log.info("'{}' holds too many emails in Gmail to tell which ones are new", label.getName());
            return 0;
        }
        Set<String> known = gmailMemberRepository.findEmailIds(labelId);
        Set<String> ours = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(labelId).stream()
                .map(LabeledEmail::getId).collect(Collectors.toSet());
        List<String> added = !smartLabelRepository.areGmailMembersKnown(labelId) ? List.of()
                : inGmail.stream().filter(id -> !known.contains(id) && !ours.contains(id)).sorted().toList();

        List<EmailDto> fetched = added.isEmpty() ? List.of() : gmailClient.fetchEmails(
                added.subList(0, Math.min(added.size(), MAX_LEARNED_PER_CHECK)), this::cachedAsDto).emails();
        Set<String> waiting = new HashSet<>(added);
        for (EmailDto e : fetched) {
            Instant date = e.internalDate() > 0 ? Instant.ofEpochMilli(e.internalDate()) : parseDate(e.date());
            if (!cachedEmailRepository.existsById(e.id())) {
                cachedEmailRepository.save(new CachedEmail(e.id(), e.from(), e.subject(), e.snippet(), date, e.isPromotional()));
            }
            ignoredEmailRepository.findBySmartLabelId(labelId).stream()
                    .filter(i -> i.getEmailId().equals(e.id())).forEach(ignoredEmailRepository::delete);
            LabeledEmail le = new LabeledEmail(e.id(), label, e.from(), e.subject(), e.snippet(), date, 1.0f, "gmail-user");
            le.setUserCorrected(true);
            le.setGmailTagged(true);
            labeledEmailRepository.save(le);
            waiting.remove(e.id());
        }

        // Emails that could not be read stay unknown, so the next check tries them again
        rememberGmailMembers(labelId, inGmail.stream().filter(id -> !waiting.contains(id)).toList());
        List<String> left = known.stream().filter(id -> !inGmail.contains(id)).toList();
        if (!left.isEmpty()) gmailMemberRepository.deleteMembers(labelId, left);
        smartLabelRepository.setGmailMembersKnown(labelId, true);
        if (!fetched.isEmpty()) log.info("Learned from {} emails labeled in Gmail under '{}'", fetched.size(), label.getName());
        return fetched.size();
    }

    private EmailDto cachedAsDto(String id) {
        return cachedEmailRepository.findById(id)
                .filter(ce -> ce.getEmailDate() != null)
                .map(ce -> new EmailDto(ce.getId(), ce.getSender(), ce.getSubject(), ce.getSnippet(), "",
                        ce.getEmailDate().toEpochMilli(), Boolean.TRUE.equals(ce.getIsPromotional())))
                .orElse(null);
    }

    private void recordRejection(String messageId, Long labelId) {
        if (!ignoredEmailRepository.existsByEmailIdAndSmartLabelId(messageId, labelId)) {
            ignoredEmailRepository.save(new IgnoredEmail(messageId, labelId));
        }
    }

    static MlClient.EmailBatchItem toBatchItem(CachedEmail ce) {
        return new MlClient.EmailBatchItem(
                ce.getId(),
                safe(ce.getSender()),
                safe(ce.getSubject()),
                safe(ce.getSnippet()),
                Boolean.TRUE.equals(ce.getIsPromotional())
        );
    }

    private static String safe(String s) {
        return s != null ? s : "";
    }

    public record PickerEmailsResponse(
            List<CachedEmail> emails,
            String source,
            String query,
            int count,
            String warning
    ) {}

    /**
     * Fetch emails live from Gmail for the Pick Examples modal and search box.
     * - Empty query -> most recent Gmail messages, sorted newest first.
     * - Non-empty query -> exact Gmail search (passes q to Gmail messages.list), sorted newest first.
     * - Newly fetched messages are persisted in CachedEmail so they can be used as seed examples.
     * - Cache is used ONLY as a fallback if Gmail fails, labeled explicitly with source="cache-fallback".
     */
    public PickerEmailsResponse fetchPickerEmails(String query, int max) {
        int limit = Math.max(1, Math.min(max, 100));
        String trimmedQuery = query != null ? query.trim() : "";

        try {
            List<EmailDto> live = gmailClient.fetchPickerEmails(
                    limit,
                    trimmedQuery,
                    this::cachedAsDto
            );

            List<CachedEmail> out = new ArrayList<>(live.size());
            for (EmailDto dto : live) {
                Instant ts = dto.internalDate() > 0 ? Instant.ofEpochMilli(dto.internalDate()) : parseDate(dto.date());
                CachedEmail ce = cachedEmailRepository.findById(dto.id()).orElse(null);
                if (ce == null) {
                    ce = new CachedEmail(dto.id(), dto.from(), dto.subject(), dto.snippet(), ts, dto.isPromotional());
                    ce = cachedEmailRepository.save(ce);
                } else if (ce.getEmailDate() == null) {
                    ce.setEmailDate(ts);
                    ce = cachedEmailRepository.save(ce);
                }
                out.add(ce);
            }
            out.sort(Comparator.comparing(CachedEmail::getEmailDate, Comparator.nullsLast(Comparator.reverseOrder())));
            return new PickerEmailsResponse(out, "gmail-live", trimmedQuery, out.size(), null);
        } catch (Exception e) {
            log.warn("Live Gmail picker fetch failed (q='{}'), falling back to cache: {}", trimmedQuery, e.getMessage());
            List<CachedEmail> fallback = new ArrayList<>(cachedEmailRepository.findAll());
            fallback.sort(Comparator.comparing(CachedEmail::getEmailDate, Comparator.nullsLast(Comparator.reverseOrder())));
            if (!trimmedQuery.isEmpty()) {
                List<String> terms = Arrays.stream(trimmedQuery.toLowerCase(Locale.ROOT).split("\\s+"))
                        .filter(t -> !t.isBlank())
                        .toList();
                fallback = fallback.stream().filter(ce -> matchesFallbackTerms(ce, terms)).collect(Collectors.toCollection(ArrayList::new));
            }
            if (fallback.size() > limit) {
                fallback = new ArrayList<>(fallback.subList(0, limit));
            }
            String reason = e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage() : "unknown error";
            String warning = "Gmail unavailable (" + reason + "). Showing cached fallback only; results may be stale or incomplete.";
            return new PickerEmailsResponse(fallback, "cache-fallback", trimmedQuery, fallback.size(), warning);
        }
    }

    private static boolean matchesFallbackTerms(CachedEmail ce, List<String> terms) {
        String sender = safe(ce.getSender()).toLowerCase(Locale.ROOT);
        String subject = safe(ce.getSubject()).toLowerCase(Locale.ROOT);
        String snippet = safe(ce.getSnippet()).toLowerCase(Locale.ROOT);
        String all = sender + " " + subject + " " + snippet;
        for (String term : terms) {
            String cleaned = term.replace("\"", "");
            if (cleaned.startsWith("from:")) {
                if (!sender.contains(cleaned.substring(5))) return false;
            } else if (cleaned.startsWith("subject:")) {
                if (!subject.contains(cleaned.substring(8))) return false;
            } else if (!all.contains(cleaned)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Fetch recent Gmail messages into CachedEmail without tagging or creating Gmail labels,
     * so users always have candidate emails to pick 5-10 seed examples from.
     */
    public List<CachedEmail> refreshEmailCache(int max) {
        try {
            gmailClient.streamRecentEmails(
                    max,
                    "",
                    msgId -> cachedEmailRepository.findById(msgId)
                            .filter(ce -> ce.getEmailDate() != null)
                            .map(ce -> new EmailDto(ce.getId(), ce.getSender(), ce.getSubject(), ce.getSnippet(), "",
                                    ce.getEmailDate().toEpochMilli(),
                                    Boolean.TRUE.equals(ce.getIsPromotional())))
                            .orElse(null),
                    null,
                    dto -> {
                        if (!cachedEmailRepository.existsById(dto.id())) {
                            Instant ts = dto.internalDate() > 0 ? Instant.ofEpochMilli(dto.internalDate()) : parseDate(dto.date());
                            cachedEmailRepository.save(new CachedEmail(dto.id(), dto.from(), dto.subject(), dto.snippet(), ts, dto.isPromotional()));
                        }
                    },
                    null
            );
        } catch (Exception e) {
            log.warn("Failed to refresh email cache from Gmail: {}", e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Gmail cache refresh failed: " + e.getMessage(), e);
        }
        List<CachedEmail> all = new ArrayList<>(cachedEmailRepository.findAll());
        all.sort(Comparator.comparing(CachedEmail::getEmailDate, Comparator.nullsLast(Comparator.reverseOrder())));
        return all;
    }

    public SyncResultDto syncLabel(Long labelId, int max) {
        return syncLabelWithProgress(labelId, max, 25, null, () -> false);
    }

    public SyncResultDto syncLabelWithProgress(Long labelId, int maxCandidates, int targetMatches,
                                               Consumer<SyncProgressEvent> progressListener) {
        return syncLabelWithProgress(labelId, maxCandidates, targetMatches, progressListener, () -> false);
    }

    public SyncResultDto syncLabelWithProgress(Long labelId, int maxCandidates, int targetMatches,
                                               Consumer<SyncProgressEvent> progressListener,
                                               BooleanSupplier isCancelled) {
        syncLock.readLock().lock();
        try {
            return runSync(labelId, maxCandidates, progressListener, isCancelled);
        } finally {
            syncLock.readLock().unlock();
        }
    }

    private SyncResultDto runSync(Long labelId, int maxCandidates,
                                  Consumer<SyncProgressEvent> progressListener,
                                  BooleanSupplier isCancelled) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));

        // Refuse silent zero-shot fallback tagging: user must pick examples to train first.
        if (!usesTrainedModel(label.getId())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Label '" + label.getName() + "' is untrained. Pick 5-10 example emails to train it before syncing."
            );
        }

        // Existing stored count for this label
        long existingCount = labeledEmailRepository.countBySmartLabelId(label.getId());
        int currentTotalMatched = (int) existingCount;

        // Collect all IDs untagged by user for this label so they are NEVER re-added
        final Set<String> ignoredIds = new HashSet<>(
                ignoredEmailRepository.findBySmartLabelId(label.getId()).stream()
                        .map(IgnoredEmail::getEmailId)
                        .collect(Collectors.toSet())
        );

        // Line up with Gmail first. This also creates the Gmail label on the first sync.
        String gmailLabelName = label.getGmailLabelName();
        try {
            // Retry pending tags and learn from labels the user added or removed inside Gmail
            if (learnFromGmail(label)) {
                ignoredIds.clear();
                ignoredEmailRepository.findBySmartLabelId(label.getId())
                        .forEach(ie -> ignoredIds.add(ie.getEmailId()));
                existingCount = labeledEmailRepository.countBySmartLabelId(label.getId());
                currentTotalMatched = (int) existingCount;
                try {
                    retrainLabel(label.getId());
                } catch (Exception re) {
                    log.warn("Retrain after sync-diff failed for '{}': {}", label.getName(), re.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("Failed to ensure/reconcile Gmail label '{}' on sync: {}", gmailLabelName, e.getMessage());
        }

        // Emit instant "init" event so the drawer appears on the frontend with 0 delay!
        if (progressListener != null) {
            progressListener.accept(new SyncProgressEvent(
                    "init",
                    0,
                    currentTotalMatched,
                    maxCandidates,
                    "Connecting to Gmail and downloading candidate messages...",
                    null,
                    false,
                    0.0,
                    "label-lr",
                    "Searching Gmail candidates..."
            ));
        }

        int[] scanTarget = new int[]{maxCandidates};
        int[] evaluated = new int[]{0};
        int[] matched = new int[]{0};
        int[] alreadyStored = new int[]{0};
        int[] failed = new int[]{0};
        int[] consecutiveFailures = new int[]{0};
        int[] currentTotalMatchedArr = new int[]{currentTotalMatched};
        int[] queryCountArr = new int[]{0};
        int[] fallbackCountArr = new int[]{0};
        String[] queryWarningArr = new String[]{null};

        List<com.omnilabel.backend.dto.EmailAuditDto> auditList = new ArrayList<>();
        List<String> newlyMatchedIds = new ArrayList<>();

        final int BATCH_SIZE = 6;
        List<EmailDto> pendingBatch = new ArrayList<>(BATCH_SIZE);

        Consumer<List<EmailDto>> flushBatch = (batchToProcess) -> {
            if (batchToProcess.isEmpty() || isCancelled.getAsBoolean()) return;
            if (consecutiveFailures[0] >= MAX_CONSECUTIVE_BATCH_FAILURES) {
                failed[0] += batchToProcess.size();
                batchToProcess.clear();
                return;
            }
            int evaluatedBefore = evaluated[0];
            try {
                List<MlClient.EmailBatchItem> items = batchToProcess.stream()
                        .map(d -> new MlClient.EmailBatchItem(d.id(), d.from(), d.subject(), d.snippet(), d.isPromotional()))
                        .toList();

                Map<String, Boolean> matchMap = new HashMap<>();
                Map<String, Double> scoreMap = new HashMap<>();
                Map<String, String> detailMap = new HashMap<>();
                String auditSource = "label-lr";

                MlClient.TrainedClassifyResponse tResp;
                try {
                    tResp = mlClient.classifyTrained(modelKey(label), items);
                } catch (MlClient.LabelNotTrainedException nte) {
                    // ml-service restarted and lost its models: retrain from DB and retry once
                    log.info("ml-service has no model for '{}'; retraining from DB...", label.getName());
                    if (!retrainLabel(label.getId())) {
                        throw new IllegalStateException("label could not be trained");
                    }
                    tResp = mlClient.classifyTrained(modelKey(label), items);
                }
                for (MlClient.TrainedItemResult r : tResp.results()) {
                    matchMap.put(r.id(), r.is_match());
                    scoreMap.put(r.id(), r.score());
                    detailMap.put(r.id(), String.format("Score: %.3f (thr %.2f)", r.score(), tResp.threshold_used()));
                }

                for (EmailDto dto : batchToProcess) {
                    if (isCancelled.getAsBoolean()) break;
                    evaluated[0]++;
                    boolean isMatch = Boolean.TRUE.equals(matchMap.get(dto.id()));
                    double score = scoreMap.getOrDefault(dto.id(), 0.0);

                    Instant emailTimestamp = dto.internalDate() > 0
                            ? Instant.ofEpochMilli(dto.internalDate())
                            : parseDate(dto.date());

                    // Save to global cache so future syncs across any label never need to re-download from Gmail
                    try {
                        if (!cachedEmailRepository.existsById(dto.id())) {
                            cachedEmailRepository.save(new CachedEmail(dto.id(), dto.from(), dto.subject(), dto.snippet(), emailTimestamp, dto.isPromotional()));
                        }
                    } catch (Exception ignored) {}

                    if (isMatch) {
                        LabeledEmail record = new LabeledEmail(
                                dto.id(),
                                label,
                                dto.from(),
                                dto.subject(),
                                dto.snippet(),
                                emailTimestamp,
                                (float) score,
                                auditSource
                        );
                        labeledEmailRepository.save(record);
                        matched[0]++;
                        currentTotalMatchedArr[0]++;
                        newlyMatchedIds.add(dto.id());
                    }

                    String detailText = detailMap.getOrDefault(dto.id(), "");

                    auditList.add(new com.omnilabel.backend.dto.EmailAuditDto(
                            dto.id(),
                            dto.from(),
                            dto.subject(),
                            isMatch,
                            score,
                            auditSource,
                            detailText
                    ));

                    if (progressListener != null) {
                        progressListener.accept(new SyncProgressEvent(
                                "progress",
                                alreadyStored[0] + evaluated[0],
                                currentTotalMatchedArr[0],
                                scanTarget[0],
                                dto.subject(),
                                dto.from(),
                                isMatch,
                                score,
                                auditSource,
                                null
                        ));
                    }
                }
                consecutiveFailures[0] = 0;
            } catch (Exception e) {
                consecutiveFailures[0]++;
                failed[0] += batchToProcess.size() - (evaluated[0] - evaluatedBefore);
                log.warn("Error processing batch of {} emails for label {}: {}", batchToProcess.size(), label.getName(), e.getMessage());
            } finally {
                batchToProcess.clear();
            }
        };

        try {
            int fetchFailures = gmailClient.streamRecentEmails(
                    maxCandidates,
                    label.getGmailQuery(),
                    msgId -> {
                        // 1. Check global email cache (stores ALL seen emails across all labels!)
                        var cached = cachedEmailRepository.findById(msgId);
                        if (cached.isPresent()) {
                            var ce = cached.get();
                            boolean isPromo = ce.getIsPromotional() != null ? ce.getIsPromotional() : false;
                            return new EmailDto(ce.getId(), ce.getSender(), ce.getSubject(), ce.getSnippet(), "",
                                    ce.getEmailDate() != null ? ce.getEmailDate().toEpochMilli() : 0L, isPromo);
                        }
                        // 2. Check labeled emails
                        return labeledEmailRepository.findFirstById(msgId).map(le ->
                                new EmailDto(le.getId(), le.getSender(), le.getSubject(), le.getSnippet(), "",
                                        le.getEmailDate() != null ? le.getEmailDate().toEpochMilli() : 0L)
                        ).orElse(null);
                    },
                    stats -> {
                        scanTarget[0] = stats.totalTarget();
                        queryCountArr[0] = stats.queryCount();
                        fallbackCountArr[0] = stats.fallbackCount();
                        if (label.getGmailQuery() != null && !label.getGmailQuery().isBlank() && stats.fallbackCount() > 0) {
                            queryWarningArr[0] = String.format(
                                    "%d results popped up from search query and %d results came from checking the most recent emails. Suggest updating the search query.",
                                    stats.queryCount(), stats.fallbackCount()
                            );
                        }
                    },
                    dto -> {
                        if (isCancelled.getAsBoolean()) return;
                        try {
                            // Check if user previously untagged / rejected this email
                            if (ignoredIds.contains(dto.id())) {
                                alreadyStored[0]++;
                                auditList.add(new com.omnilabel.backend.dto.EmailAuditDto(
                                        dto.id(),
                                        dto.from(),
                                        dto.subject(),
                                        false,
                                        0.0,
                                        "ignored",
                                        "Untagged by user (negative feedback)"
                                ));

                                if (progressListener != null) {
                                    progressListener.accept(new SyncProgressEvent(
                                            "progress",
                                            alreadyStored[0] + evaluated[0],
                                            currentTotalMatchedArr[0],
                                            scanTarget[0],
                                            dto.subject(),
                                            dto.from(),
                                            false,
                                            0.0,
                                            "ignored",
                                            null
                                    ));
                                }
                                return;
                            }

                            boolean isAlreadyStored = labeledEmailRepository.existsByIdAndSmartLabelId(dto.id(), label.getId());

                            if (isAlreadyStored) {
                                alreadyStored[0]++;
                                auditList.add(new com.omnilabel.backend.dto.EmailAuditDto(
                                        dto.id(),
                                        dto.from(),
                                        dto.subject(),
                                        true,
                                        0.0,
                                        "cached",
                                        "Already labeled in database"
                                ));

                                if (progressListener != null) {
                                    progressListener.accept(new SyncProgressEvent(
                                            "progress",
                                            alreadyStored[0] + evaluated[0],
                                            currentTotalMatchedArr[0],
                                            scanTarget[0],
                                            dto.subject(),
                                            dto.from(),
                                            true,
                                            0.0,
                                            "cached",
                                            null
                                    ));
                                }
                                return;
                            }

                            // Buffer candidate for batch vectorization
                            pendingBatch.add(dto);
                            if (pendingBatch.size() >= BATCH_SIZE) {
                                flushBatch.accept(pendingBatch);
                            }
                        } catch (Exception e) {
                            log.warn("Error queuing email {} for label {}: {}", dto.id(), label.getName(), e.getMessage());
                        }
                    },
                    () -> {
                        // Heartbeat callback: emitted if consumer is waiting on network I/O from Gmail API
                        if (progressListener != null && !isCancelled.getAsBoolean()) {
                            progressListener.accept(new SyncProgressEvent(
                                    "progress",
                                    alreadyStored[0] + evaluated[0],
                                    currentTotalMatchedArr[0],
                                    scanTarget[0],
                                    gmailClient.pausedSeconds() > 0
                                            ? "Gmail asked us to slow down. Continuing in " + gmailClient.pausedSeconds() + " seconds..."
                                            : "Downloading emails at the speed Gmail allows...",
                                    "Gmail Sync",
                                    false,
                                    0.0,
                                    "network",
                                    null
                            ));
                        }
                    },
                    isCancelled
            );

            failed[0] += fetchFailures;

            // Flush any remaining candidate emails in the buffer
            if (!pendingBatch.isEmpty() && !isCancelled.getAsBoolean()) {
                flushBatch.accept(pendingBatch);
            }
        } catch (Exception e) {
            if (!pendingBatch.isEmpty() && !isCancelled.getAsBoolean()) {
                try {
                    flushBatch.accept(pendingBatch);
                } catch (Exception ignored) {}
            }
            if (!isCancelled.getAsBoolean()) {
                log.error("Failed to fetch Gmail messages for label {}: {}", label.getName(), e.getMessage());
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Gmail fetch failed: " + e.getMessage(), e);
            }
        }

        if (isCancelled.getAsBoolean()) {
            log.info("Sync cancelled by user for label {}", label.getName());
            return new SyncResultDto(scanTarget[0], evaluated[0], matched[0], alreadyStored[0], failed[0]);
        }

        // Flush database changes
        labeledEmailRepository.flush();

        // 1. Emit "complete" event IMMEDIATELY so the audit report appears with 0ms delay!
        if (progressListener != null) {
            progressListener.accept(new SyncProgressEvent(
                    "complete",
                    alreadyStored[0] + evaluated[0],
                    currentTotalMatchedArr[0],
                    scanTarget[0],
                    null,
                    null,
                    false,
                    0.0,
                    null,
                    failed[0] == 0
                            ? "Sync complete. " + matched[0] + " new emails labeled."
                            : "Sync incomplete. " + matched[0] + " new emails labeled, "
                                    + failed[0] + (failed[0] == 1 ? " email" : " emails") + " could not be checked.",
                    auditList,
                    queryCountArr[0],
                    fallbackCountArr[0],
                    queryWarningArr[0],
                    failed[0]
            ));
        }

        // 2. Tag newly matched emails in Gmail without holding up the report
        if (!newlyMatchedIds.isEmpty()) {
            tagInGmailAsync(label, newlyMatchedIds);
        }

        return new SyncResultDto(
                scanTarget[0],
                evaluated[0],
                matched[0],
                alreadyStored[0],
                failed[0]
        );
    }

    @Transactional
    public void untagEmail(Long labelId, String messageId) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));

        LabeledEmail email = labeledEmailRepository.findByIdAndSmartLabelId(messageId, labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Email not found under label: " + messageId));

        // 1. Log negative feedback so this email is NEVER re-tagged on future syncs
        if (!ignoredEmailRepository.existsByEmailIdAndSmartLabelId(messageId, labelId)) {
            ignoredEmailRepository.save(new IgnoredEmail(messageId, labelId));
        }

        // 2. Remove label from Gmail
        gmailClient.removeLabel(messageId, label.getGmailLabelName());

        // 3. Remove from database
        labeledEmailRepository.delete(email);
        labeledEmailRepository.flush();

        // 4. Retrain label model with the new explicit negative
        try {
            retrainLabel(labelId);
        } catch (Exception e) {
            log.warn("Retrain after untag failed for label '{}': {}", label.getName(), e.getMessage());
        }

        log.info("Untagged email {} from label {} and recorded negative feedback", messageId, label.getName());
    }

    @Transactional
    public LabeledEmail confirmEmail(Long labelId, String messageId) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));
        LabeledEmail email = labeledEmailRepository.findByIdAndSmartLabelId(messageId, labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Email not found under label: " + messageId));
        email.setUserCorrected(true);
        LabeledEmail saved = labeledEmailRepository.saveAndFlush(email);
        try {
            retrainLabel(labelId);
        } catch (Exception e) {
            log.warn("Retrain after confirm failed for label '{}': {}", label.getName(), e.getMessage());
        }
        return saved;
    }

    @Transactional
    public void addSeedExamples(Long labelId, List<String> emailIds) {
        if (emailIds == null || emailIds.isEmpty()) return;
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));
        List<String> addedIds = new ArrayList<>();
        for (String id : emailIds) {
            if (id == null || id.isBlank()) continue;
            if (labeledEmailRepository.existsByIdAndSmartLabelId(id, labelId)) continue;
            cachedEmailRepository.findById(id).ifPresent(ce -> {
                LabeledEmail le = new LabeledEmail(
                        ce.getId(),
                        label,
                        ce.getSender(),
                        ce.getSubject(),
                        ce.getSnippet(),
                        ce.getEmailDate(),
                        1.0f,
                        "user-example"
                );
                le.setExample(true);
                le.setUserCorrected(true);
                labeledEmailRepository.save(le);
                addedIds.add(ce.getId());
            });
        }
        labeledEmailRepository.flush();
        // Keep Gmail in sync with newly added seed examples (never archive!)
        if (!addedIds.isEmpty()) {
            tagInGmailAsync(label, addedIds);
        }
        try {
            retrainLabel(labelId);
        } catch (Exception e) {
            log.warn("Initial train after seed examples failed for '{}': {}", label.getName(), e.getMessage());
        }
    }

    @Transactional
    public void resetFeedback(Long labelId) {
        ignoredEmailRepository.deleteBySmartLabelId(labelId);
        log.info("Cleared negative feedback exclusions for label id {}", labelId);
    }

    public record ReviewQueueItem(
            String id,
            String sender,
            String subject,
            String snippet,
            Instant emailDate,
            double score,
            boolean alreadyLabeled,
            String bucket
    ) {}

    public record ReviewQueueResponse(
            List<ReviewQueueItem> items,
            double threshold,
            int candidatesScored
    ) {}

    private static final int REVIEW_QUEUE_MAX_CANDIDATES = 120;

    /**
     * Build a compact Yes/No review batch using the single global threshold:
     * ~60% borderline (closest to threshold) + ~40% top-scoring unverified emails.
     * Purely score-based and local. Skipped IDs are passed by the caller so Skip
     * never records negative feedback.
     */
    @Transactional(readOnly = true)
    public ReviewQueueResponse getReviewQueue(Long labelId, int limit, Set<String> skipIds) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));
        if (!usesTrainedModel(labelId)) {
            return new ReviewQueueResponse(Collections.emptyList(), 0.45, 0);
        }

        int cappedLimit = Math.max(1, Math.min(limit, 10));
        List<LabeledEmail> labelRows = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(labelId);
        Set<String> verifiedIds = labelRows.stream()
                .filter(le -> le.isExample() || le.isUserCorrected())
                .map(LabeledEmail::getId)
                .collect(Collectors.toSet());
        Set<String> labeledUnverifiedIds = labelRows.stream()
                .filter(le -> !le.isExample() && !le.isUserCorrected())
                .map(LabeledEmail::getId)
                .collect(Collectors.toSet());
        Set<String> ignoredIds = ignoredEmailRepository.findBySmartLabelId(labelId).stream()
                .map(IgnoredEmail::getEmailId)
                .collect(Collectors.toSet());
        Set<String> skipped = skipIds != null ? skipIds : Collections.emptySet();

        List<CachedEmail> candidates = cachedEmailRepository.findAll().stream()
                .filter(ce -> !verifiedIds.contains(ce.getId())
                        && !ignoredIds.contains(ce.getId())
                        && !skipped.contains(ce.getId()))
                .sorted(Comparator.comparing(CachedEmail::getEmailDate, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(REVIEW_QUEUE_MAX_CANDIDATES)
                .toList();

        if (candidates.isEmpty()) {
            return new ReviewQueueResponse(Collections.emptyList(), 0.45, 0);
        }

        List<MlClient.EmailBatchItem> items = candidates.stream()
                .map(LabelSyncService::toBatchItem)
                .toList();
        MlClient.TrainedClassifyResponse resp;
        try {
            resp = mlClient.classifyTrained(modelKey(label), items);
        } catch (MlClient.LabelNotTrainedException nte) {
            boolean trained = retrainLabel(labelId);
            if (!trained) {
                return new ReviewQueueResponse(Collections.emptyList(), 0.45, 0);
            }
            resp = mlClient.classifyTrained(modelKey(label), items);
        }

        double thr = resp.threshold_used() > 0 ? resp.threshold_used() : 0.45;
        Map<String, CachedEmail> byId = candidates.stream()
                .collect(Collectors.toMap(CachedEmail::getId, ce -> ce, (a, b) -> a));

        List<MlClient.TrainedItemResult> scored = resp.results() != null ? resp.results() : Collections.emptyList();
        if (scored.isEmpty()) {
            return new ReviewQueueResponse(Collections.emptyList(), thr, 0);
        }

        int nBorder = Math.min(scored.size(), (int) Math.round(cappedLimit * 0.6));
        List<ReviewQueueItem> chosen = new ArrayList<>(cappedLimit);
        Set<String> pickedIds = new HashSet<>();

        List<MlClient.TrainedItemResult> byBorder = new ArrayList<>(scored);
        byBorder.sort(Comparator.comparingDouble(r -> Math.abs(r.score() - thr)));
        for (MlClient.TrainedItemResult r : byBorder) {
            if (chosen.size() >= nBorder) break;
            CachedEmail ce = byId.get(r.id());
            if (ce != null && pickedIds.add(ce.getId())) {
                chosen.add(new ReviewQueueItem(
                        ce.getId(), safe(ce.getSender()), safe(ce.getSubject()), safe(ce.getSnippet()),
                        ce.getEmailDate(), r.score(), labeledUnverifiedIds.contains(ce.getId()), "borderline"
                ));
            }
        }

        List<MlClient.TrainedItemResult> byTop = new ArrayList<>(scored);
        byTop.sort((a, b) -> Double.compare(b.score(), a.score()));
        for (MlClient.TrainedItemResult r : byTop) {
            if (chosen.size() >= cappedLimit) break;
            CachedEmail ce = byId.get(r.id());
            if (ce != null && pickedIds.add(ce.getId())) {
                chosen.add(new ReviewQueueItem(
                        ce.getId(), safe(ce.getSender()), safe(ce.getSubject()), safe(ce.getSnippet()),
                        ce.getEmailDate(), r.score(), labeledUnverifiedIds.contains(ce.getId()), "top"
                ));
            }
        }

        return new ReviewQueueResponse(chosen, thr, scored.size());
    }

    /**
     * Record a user's Yes/No answer on a review-queue email:
     *  - "yes": mark confirmed positive, add Gmail label asynchronously (never archive), retrain.
     *  - "no":  insert into IgnoredEmail (never filtered), remove from DB & Gmail if present, retrain.
     */
    @Transactional
    public void answerReviewItem(Long labelId, String messageId, String decision) {
        if (decision == null || decision.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Decision must be 'yes' or 'no'");
        }
        String norm = decision.trim().toLowerCase(Locale.ROOT);
        if (!norm.equals("yes") && !norm.equals("no")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Decision must be 'yes' or 'no'");
        }

        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));

        if (norm.equals("yes")) {
            LabeledEmail existing = labeledEmailRepository.findByIdAndSmartLabelId(messageId, labelId).orElse(null);
            if (existing != null) {
                existing.setUserCorrected(true);
                labeledEmailRepository.saveAndFlush(existing);
            } else {
                CachedEmail ce = cachedEmailRepository.findById(messageId)
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Email not found in cache: " + messageId));
                LabeledEmail le = new LabeledEmail(
                        ce.getId(), label, safe(ce.getSender()), safe(ce.getSubject()), safe(ce.getSnippet()),
                        ce.getEmailDate(), 1.0f, "user-review"
                );
                le.setUserCorrected(true);
                labeledEmailRepository.saveAndFlush(le);
            }
            // Clear any prior explicit rejection if user changed their mind
            if (ignoredEmailRepository.existsByEmailIdAndSmartLabelId(messageId, labelId)) {
                ignoredEmailRepository.findBySmartLabelId(labelId).stream()
                        .filter(ie -> messageId.equals(ie.getEmailId()))
                        .forEach(ignoredEmailRepository::delete);
            }
            // Add label in Gmail asynchronously (never removes INBOX)
            tagInGmailAsync(label, List.of(messageId));
        } else {
            // Explicit user rejection — NEVER filtered by cleaner negatives
            if (!ignoredEmailRepository.existsByEmailIdAndSmartLabelId(messageId, labelId)) {
                ignoredEmailRepository.save(new IgnoredEmail(messageId, labelId));
            }
            labeledEmailRepository.findByIdAndSmartLabelId(messageId, labelId).ifPresent(le -> {
                labeledEmailRepository.delete(le);
                try {
                    gmailClient.removeLabel(messageId, label.getGmailLabelName());
                } catch (Exception e) {
                    log.warn("Failed to remove Gmail label '{}' for rejected email {}: {}", label.getGmailLabelName(), messageId, e.getMessage());
                }
            });
            labeledEmailRepository.flush();
        }

        try {
            retrainLabel(labelId);
        } catch (Exception e) {
            log.warn("Retrain after review decision '{}' failed for '{}': {}", norm, label.getName(), e.getMessage());
        }
    }

    public record ReconcileResult(
            int gmailTotal,
            int dbTotal,
            int addedFromGmail,
            int removedFromDb,
            int unlabelsDetected,
            int deletedIgnored,
            int notChecked
    ) {}

    /**
     * Two-way reconciliation: Gmail is the source of truth for label membership.
     * - Emails present in Gmail label but missing from DB -> added to DB (from cache if present).
     * - Emails in DB but missing from Gmail label:
     *     * Status could not be read, or our own tag is still pending -> kept.
     *     * Deleted (404) or TRASH -> removed from DB display only (NO negative signal).
     *     * Still alive without label -> recorded as IgnoredEmail (user unlabel) and removed from DB.
     */
    @Transactional
    public ReconcileResult reconcileLabelFromGmail(Long labelId) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));
        String gLabel = label.getGmailLabelName();
        List<LabeledEmail> dbEmails = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(labelId);
        Set<String> dbIds = dbEmails.stream().map(LabeledEmail::getId).collect(Collectors.toSet());

        // Read everything from Gmail before changing the DB, so an outage changes nothing
        String gmailLabelId;
        Set<String> gmailIds;
        try {
            gmailLabelId = gmailClient.fetchLabelId(gLabel);
            gmailIds = gmailLabelId == null ? Set.of() : new HashSet<>(gmailClient.listMessageIdsWithLabel(gmailLabelId));
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not reach Gmail, nothing was changed: " + e.getMessage(), e);
        }
        if (gmailLabelId == null) {
            // Losing the whole label says nothing about individual emails, so put it back
            if (!dbEmails.isEmpty()) {
                labeledEmailRepository.setGmailTagged(labelId, dbIds, false);
                tagInGmailAsync(label, dbIds);
            }
            return new ReconcileResult(0, dbEmails.size(), 0, 0, 0, 0, 0);
        }

        int removedFromDb = 0;
        int unlabelsDetected = 0;
        int deletedIgnored = 0;
        int notChecked = 0;
        boolean needsRetrain = false;
        List<String> nowTagged = new ArrayList<>();
        List<String> stillPending = new ArrayList<>();

        for (LabeledEmail le : dbEmails) {
            if (gmailIds.contains(le.getId())) {
                if (!le.isGmailTagged()) nowTagged.add(le.getId());
                continue;
            }
            GmailClient.MessageState state = gmailClient.getMessageState(le.getId());
            switch (state.status()) {
                case UNKNOWN -> notChecked++;
                case GONE -> {
                    deletedIgnored++;
                    labeledEmailRepository.delete(le);
                    removedFromDb++;
                }
                case PRESENT -> {
                    if (state.labelIds().contains(gmailLabelId)) {
                        continue; // labeled, just beyond the listing limit
                    }
                    if (!le.isGmailTagged()) {
                        stillPending.add(le.getId());
                        continue;
                    }
                    recordRejection(le.getId(), labelId);
                    unlabelsDetected++;
                    needsRetrain = true;
                    labeledEmailRepository.delete(le);
                    removedFromDb++;
                }
            }
        }

        int addedFromGmail = 0;
        try {
            addedFromGmail = learnAddedInGmail(label, gmailIds);
            needsRetrain |= addedFromGmail > 0;
        } catch (Exception e) {
            log.warn("Could not read emails labeled in Gmail under '{}': {}", label.getName(), e.getMessage());
        }
        for (String gid : gmailIds) {
            if (!dbIds.contains(gid) && !labeledEmailRepository.existsByIdAndSmartLabelId(gid, labelId)) {
                var ceOpt = cachedEmailRepository.findById(gid);
                if (ceOpt.isPresent()) {
                    CachedEmail ce = ceOpt.get();
                    LabeledEmail le = new LabeledEmail(
                            ce.getId(), label, ce.getSender(), ce.getSubject(), ce.getSnippet(),
                            ce.getEmailDate(), 0.0f, "gmail-sync"
                    );
                    le.setGmailTagged(true);
                    labeledEmailRepository.save(le);
                    addedFromGmail++;
                }
            }
        }
        labeledEmailRepository.flush();
        if (!nowTagged.isEmpty()) {
            labeledEmailRepository.setGmailTagged(labelId, nowTagged, true);
        }
        if (!stillPending.isEmpty()) {
            tagInGmailAsync(label, stillPending);
        }

        if (needsRetrain && getPositiveCount(labelId) > 0) {
            try {
                retrainLabel(labelId);
            } catch (Exception e) {
                log.warn("Retrain after reconcile failed for '{}': {}", label.getName(), e.getMessage());
            }
        }

        long finalDbTotal = labeledEmailRepository.countBySmartLabelId(labelId);
        return new ReconcileResult(gmailIds.size(), (int) finalDbTotal, addedFromGmail, removedFromDb, unlabelsDetected, deletedIgnored, notChecked);
    }

    @Transactional
    public int clearEmails(Long labelId) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));

        List<LabeledEmail> emails = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(labelId);
        Set<String> allIdsToStrip = new LinkedHashSet<>();
        emails.forEach(e -> allIdsToStrip.add(e.getId()));

        // Also query Gmail directly so orphaned emails labeled in Gmail (even if DB was out of sync) get stripped!
        String gLabel = label.getGmailLabelName();
        try {
            String gmailLabelId = gmailClient.fetchLabelId(gLabel);
            if (gmailLabelId != null) {
                allIdsToStrip.addAll(gmailClient.listMessageIdsWithLabel(gmailLabelId));
            }
        } catch (Exception e) {
            log.warn("Could not list Gmail messages for '{}', clearing only the ones stored here: {}", gLabel, e.getMessage());
        }

        // 1. Batch remove label from ALL matching messages in Gmail
        if (!allIdsToStrip.isEmpty()) {
            gmailClient.batchRemoveLabel(new ArrayList<>(allIdsToStrip), gLabel);
        }

        // 2. Delete all records. The version keeps counting up so ml-service accepts the next training.
        labeledEmailRepository.deleteAll(emails);
        label.setLastTrainedAt(null);
        smartLabelRepository.save(label);

        log.info("Cleared {} DB rows and stripped Gmail label '{}' from {} messages", emails.size(), gLabel, allIdsToStrip.size());
        return allIdsToStrip.size();
    }

    public static final Set<String> DEFAULT_SLUGS = Set.of("jobs", "orders", "appointments", "school");

    public record PresetDefinition(String slug, String name, String gmailLabelName, String icon, String prompt, String gmailQuery) {}

    public static final List<PresetDefinition> ORIGINAL_PRESETS = List.of(
            new PresetDefinition(
                    "jobs",
                    "Job Applications",
                    "Job Applications",
                    "briefcase",
                    "Job application confirmation, interview invitation, coding assessment, offer letter, or hiring rejection",
                    "subject:(application OR interview OR assessment OR \"thank you for applying\" OR careers OR offer)"
            ),
            new PresetDefinition(
                    "orders",
                    "Orders & Tracking",
                    "Orders & Tracking",
                    "package",
                    "Online purchase confirmation, shipment notification, package tracking, delivery update, or digital receipt",
                    "subject:(order OR confirmation OR shipped OR tracking OR delivery OR receipt)"
            ),
            new PresetDefinition(
                    "appointments",
                    "Appointments",
                    "Appointments",
                    "calendar",
                    "Doctor, dentist, service visit, calendar reservation, or appointment scheduling and confirmation",
                    "subject:(appointment OR reservation OR booking OR doctor OR dentist OR scheduled)"
            ),
            new PresetDefinition(
                    "school",
                    "School & Courses",
                    "School & Courses",
                    "school",
                    "School assignment, course announcement, exam, syllabus, homework, grades, Canvas or Blackboard notification",
                    "subject:(assignment OR exam OR syllabus OR grade OR canvas OR blackboard OR professor OR homework)"
            )
    );

    @Transactional
    public List<SmartLabel> hardResetTracking(boolean clearEmails) {
        log.info("Executing comprehensive hard reset (clearEmails={}, wiping cache, DB, and deleting tracked labels from Gmail)...", clearEmails);

        // 1. Wipe the global email cache database table
        try {
            long cachedCount = cachedEmailRepository.count();
            cachedEmailRepository.deleteAll();
            log.info("Wiped global email cache (cleared {} cached emails)", cachedCount);
        } catch (Exception e) {
            log.warn("Failed to clear email cache DB: {}", e.getMessage());
        }

        // 2. Wipe negative feedback exclusions
        try {
            ignoredEmailRepository.deleteAll();
        } catch (Exception ignored) {}

        // 3. Clear all labeled emails from database if requested
        if (clearEmails) {
            try {
                long labeledCount = labeledEmailRepository.count();
                labeledEmailRepository.deleteAll();
                log.info("Wiped labeled emails table (cleared {} associations)", labeledCount);
            } catch (Exception e) {
                log.warn("Failed to clear labeled emails DB: {}", e.getMessage());
            }
        }

        // 4. Collect tracked label names and delete only those tracked from Gmail
        Set<String> labelsToDeleteFromGmail = new HashSet<>();
        List<SmartLabel> allLabels = smartLabelRepository.findAll();
        for (SmartLabel label : allLabels) {
            if (label.getGmailLabelName() != null && !label.getGmailLabelName().isBlank()) {
                labelsToDeleteFromGmail.add(label.getGmailLabelName().trim());
            }
            if (label.getName() != null && !label.getName().isBlank()) {
                labelsToDeleteFromGmail.add(label.getName().trim());
            }
        }

        try {
            gmailClient.deleteAllMatchingLabels(labelsToDeleteFromGmail);
            gmailClient.clearCache();
            log.info("Deleted tracked labels from Gmail itself: {}", labelsToDeleteFromGmail);
        } catch (Exception e) {
            log.warn("Failed to delete labels from Gmail during hard reset: {}", e.getMessage());
        }

        gmailMemberRepository.deleteAll();
        allLabels.forEach(label -> label.setGmailMembersKnown(false));
        mlClient.clearSavedEmbeddings();

        // 5. Remove all custom labels (slug not in DEFAULT_SLUGS) from database
        for (SmartLabel label : allLabels) {
            if (!DEFAULT_SLUGS.contains(label.getSlug())) {
                log.info("Hard reset: removing custom label '{}' (id={}) from DB", label.getName(), label.getId());
                smartLabelRepository.delete(label);
            }
        }
        smartLabelRepository.flush();

        // 6. Ensure each of the 4 original presets is restored cleanly in DB
        List<SmartLabel> restored = new ArrayList<>();
        for (PresetDefinition preset : ORIGINAL_PRESETS) {
            var existingOpt = smartLabelRepository.findBySlug(preset.slug());
            SmartLabel existing;
            if (existingOpt.isPresent()) {
                existing = existingOpt.get();
                existing.setName(preset.name());
                existing.setGmailLabelName(preset.gmailLabelName());
                existing.setIcon(preset.icon());
                existing.setPrompt(preset.prompt());
                existing.setGmailQuery(preset.gmailQuery());
            } else {
                existing = new SmartLabel(
                        preset.slug(),
                        preset.name(),
                        preset.gmailLabelName(),
                        preset.icon(),
                        preset.prompt(),
                        preset.gmailQuery()
                );
            }
            restored.add(smartLabelRepository.save(existing));
        }
        smartLabelRepository.flush();

        log.info("Hard reset complete: DB reset, negative feedback reset, Gmail labels cleaned, presets restored cleanly.");
        return restored;
    }

    private Instant parseDate(String raw) {
        if (raw == null || raw.isBlank()) return Instant.now();
        String cleaned = raw.replaceAll("\\s*\\([^)]*\\)", "").trim();
        try {
            return ZonedDateTime.parse(cleaned, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (Exception ignored) {}
        try {
            return Instant.parse(cleaned);
        } catch (Exception ignored) {}
        return Instant.now();
    }
}
