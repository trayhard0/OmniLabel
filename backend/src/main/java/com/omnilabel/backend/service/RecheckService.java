package com.omnilabel.backend.service;

import com.omnilabel.backend.model.CachedEmail;
import com.omnilabel.backend.model.IgnoredEmail;
import com.omnilabel.backend.model.LabeledEmail;
import com.omnilabel.backend.model.SmartLabel;
import com.omnilabel.backend.repository.CachedEmailRepository;
import com.omnilabel.backend.repository.GmailMemberRepository;
import com.omnilabel.backend.repository.IgnoredEmailRepository;
import com.omnilabel.backend.repository.LabeledEmailRepository;
import com.omnilabel.backend.repository.SmartLabelRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Scores emails again with what the label has learned since, and suggests changes. Nothing changes until the
 * user applies the list. Only what they clicked teaches the model: additions they turned down and removals
 * they picked. Emails that were an example, confirmed, rejected or labeled in Gmail are never suggested.
 */
@Service
public class RecheckService {

    private static final Logger log = LoggerFactory.getLogger(RecheckService.class);

    /** Well below the 0.45 cutoff, so emails do not go back and forth. Chosen with benchmark/measure_recheck.py. */
    static final double REMOVAL_BAR = 0.30;
    /** More than anyone would read. The rest are suggested by the next re-check. */
    static final int MAX_ADDITIONS = 100;
    private static final Set<String> LABELED_BY_MODEL = Set.of("label-lr", "auto-sync");

    public record Suggestion(String id, String sender, String subject, String snippet, Instant emailDate, double score) {}

    public record Preview(List<Suggestion> add, List<Suggestion> remove, int checked) {}

    /** add: label these. reject: suggested, but the user says they do not belong. remove: take the label off. */
    public record Choices(List<String> add, List<String> reject, List<String> remove) {}

    /** notRemoved: Gmail did not accept the removal, so these keep their label here too. */
    public record Applied(int added, int removed, int rejected, int notRemoved) {}

    private record RemovedEmail(String id, String sender, String subject, String snippet, Instant emailDate,
                                float confidence, String source) {}

    private record Undo(List<String> added, List<String> rejected, List<RemovedEmail> removed) {}

    private final LabelSyncService labelSyncService;
    private final GmailClient gmailClient;
    private final MlClient mlClient;
    private final SmartLabelRepository smartLabels;
    private final LabeledEmailRepository labeledEmails;
    private final CachedEmailRepository cachedEmails;
    private final IgnoredEmailRepository ignoredEmails;
    private final GmailMemberRepository gmailMembers;
    private final TransactionTemplate transaction;

    private final Map<Long, Map<String, Double>> suggested = new ConcurrentHashMap<>();
    private final Map<Long, Undo> lastApplied = new ConcurrentHashMap<>();

    public RecheckService(LabelSyncService labelSyncService, GmailClient gmailClient, MlClient mlClient,
                          SmartLabelRepository smartLabels, LabeledEmailRepository labeledEmails,
                          CachedEmailRepository cachedEmails, IgnoredEmailRepository ignoredEmails,
                          GmailMemberRepository gmailMembers, TransactionTemplate transaction) {
        this.labelSyncService = labelSyncService;
        this.gmailClient = gmailClient;
        this.mlClient = mlClient;
        this.smartLabels = smartLabels;
        this.labeledEmails = labeledEmails;
        this.cachedEmails = cachedEmails;
        this.ignoredEmails = ignoredEmails;
        this.gmailMembers = gmailMembers;
        this.transaction = transaction;
    }

    /** Both lists put the least certain emails first, because that is where the mistakes are. */
    public Preview preview(Long labelId) {
        label(labelId);
        if (!labelSyncService.usesTrainedModel(labelId)) return new Preview(List.of(), List.of(), 0);

        Map<String, LabeledEmail> labeled = labeledEmails.findBySmartLabelIdOrderByEmailDateDesc(labelId).stream()
                .collect(Collectors.toMap(LabeledEmail::getId, e -> e));
        Set<String> rejected = rejectedIds(labelId);
        List<CachedEmail> emails = cachedEmails.findAll().stream()
                .filter(e -> !rejected.contains(e.getId()))
                .filter(e -> !labeled.containsKey(e.getId()) || canRemove(labeled.get(e.getId())))
                .toList();
        if (emails.isEmpty()) return new Preview(List.of(), List.of(), 0);

        Map<String, CachedEmail> byId = emails.stream().collect(Collectors.toMap(CachedEmail::getId, e -> e));
        List<Suggestion> add = new ArrayList<>();
        List<Suggestion> remove = new ArrayList<>();
        for (MlClient.TrainedItemResult r : score(labelId, emails).results()) {
            CachedEmail e = byId.get(r.id());
            if (e == null) continue;
            boolean has = labeled.containsKey(r.id());
            if (has ? r.score() < REMOVAL_BAR : r.is_match()) {
                (has ? remove : add).add(new Suggestion(e.getId(), text(e.getSender()), text(e.getSubject()),
                        text(e.getSnippet()), e.getEmailDate(), r.score()));
            }
        }
        Comparator<Suggestion> lowestFirst = Comparator.comparingDouble(Suggestion::score);
        add = add.stream().sorted(lowestFirst.reversed()).limit(MAX_ADDITIONS).sorted(lowestFirst).toList();
        remove = remove.stream().sorted(lowestFirst.reversed()).toList();

        Map<String, Double> scores = new HashMap<>();
        add.forEach(s -> scores.put(s.id(), s.score()));
        remove.forEach(s -> scores.put(s.id(), s.score()));
        suggested.put(labelId, scores);
        return new Preview(add, remove, emails.size());
    }

    public Applied apply(Long labelId, Choices choices) {
        List<String> toAdd = distinct(choices.add());
        List<String> toReject = distinct(choices.reject());
        List<String> toRemove = distinct(choices.remove());
        Map<String, Double> scores = suggested.getOrDefault(labelId, Map.of());
        if (!scores.keySet().containsAll(toAdd) || !scores.keySet().containsAll(toReject)
                || !scores.keySet().containsAll(toRemove) || toAdd.stream().anyMatch(toReject::contains)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "These suggestions are out of date. Re-check again.");
        }

        return whileNothingSyncs(() -> {
            SmartLabel label = label(labelId);
            // Gmail first: an email it still labels must not disappear from here
            List<String> removable = toRemove.stream()
                    .filter(id -> labeledEmails.findByIdAndSmartLabelId(id, labelId).filter(RecheckService::canRemove).isPresent())
                    .toList();
            Set<String> gone = removeInGmail(label, removable);

            Undo done = transaction.execute(status -> {
                Set<String> rejectedBefore = rejectedIds(labelId);
                List<String> added = new ArrayList<>();
                for (String id : toAdd) {
                    if (rejectedBefore.contains(id) || labeledEmails.existsByIdAndSmartLabelId(id, labelId)) continue;
                    cachedEmails.findById(id).ifPresent(e -> {
                        labeledEmails.save(new LabeledEmail(id, label, e.getSender(), e.getSubject(), e.getSnippet(),
                                e.getEmailDate(), scores.get(id).floatValue(), "label-lr"));
                        added.add(id);
                    });
                }
                List<RemovedEmail> removed = new ArrayList<>();
                for (String id : removable) {
                    if (!gone.contains(id)) continue;
                    labeledEmails.findByIdAndSmartLabelId(id, labelId).ifPresent(e -> {
                        removed.add(new RemovedEmail(id, e.getSender(), e.getSubject(), e.getSnippet(), e.getEmailDate(),
                                e.getConfidence(), e.getClassificationSource()));
                        labeledEmails.delete(e);
                        if (!rejectedBefore.contains(id)) ignoredEmails.save(new IgnoredEmail(id, labelId));
                    });
                }
                List<String> rejected = toReject.stream()
                        .filter(id -> !rejectedBefore.contains(id) && !labeledEmails.existsByIdAndSmartLabelId(id, labelId))
                        .toList();
                rejected.forEach(id -> ignoredEmails.save(new IgnoredEmail(id, labelId)));
                return new Undo(added, rejected, removed);
            });
            suggested.remove(labelId);
            lastApplied.put(labelId, done);
            // Anything Gmail does not accept stays pending, and the next sync tries again
            labelSyncService.tagInGmail(labelId, label.getGmailLabelName(), done.added());
            if (!done.rejected().isEmpty() || !done.removed().isEmpty()) retrain(label);
            log.info("Re-check of '{}': added {}, removed {}, turned down {}", label.getName(),
                    done.added().size(), done.removed().size(), done.rejected().size());
            return new Applied(done.added().size(), done.removed().size(), done.rejected().size(), removable.size() - gone.size());
        });
    }

    /** Puts back what the last re-check changed, including what it taught, except emails the user has answered since. */
    public void undo(Long labelId) {
        whileNothingSyncs(() -> {
            SmartLabel label = label(labelId);
            Undo last = lastApplied.get(labelId);
            if (last == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "There is nothing to undo.");

            List<String> added = last.added().stream()
                    .filter(id -> labeledEmails.findByIdAndSmartLabelId(id, labelId).filter(RecheckService::canRemove).isPresent())
                    .toList();
            if (!removeInGmail(label, added).containsAll(added)) {
                // Some labels may be off in Gmail already. Put them back so it still matches what is stored here.
                labeledEmails.setGmailTagged(labelId, added, false);
                labelSyncService.tagInGmail(labelId, label.getGmailLabelName(), added);
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not reach Gmail, so nothing was undone.");
            }
            List<String> restored = transaction.execute(status -> {
                added.forEach(id -> labeledEmails.deleteByIdAndSmartLabelId(id, labelId));
                if (!added.isEmpty()) gmailMembers.deleteMembers(labelId, added);

                Set<String> forget = new HashSet<>(last.rejected());
                last.removed().forEach(e -> forget.add(e.id()));
                ignoredEmails.findBySmartLabelId(labelId).stream()
                        .filter(i -> forget.contains(i.getEmailId())).forEach(ignoredEmails::delete);
                List<String> back = new ArrayList<>();
                for (RemovedEmail e : last.removed()) {
                    if (labeledEmails.existsByIdAndSmartLabelId(e.id(), labelId)) continue;
                    labeledEmails.save(new LabeledEmail(e.id(), label, e.sender(), e.subject(), e.snippet(), e.emailDate(),
                            e.confidence(), e.source()));
                    back.add(e.id());
                }
                return back;
            });
            lastApplied.remove(labelId);
            labelSyncService.tagInGmail(labelId, label.getGmailLabelName(), restored);
            if (!last.rejected().isEmpty() || !last.removed().isEmpty()) retrain(label);
            log.info("Undid the last re-check of '{}'", label.getName());
            return null;
        });
    }

    /** A sync that ran in the middle could mistake our change in Gmail for the user's own. */
    private <T> T whileNothingSyncs(Supplier<T> work) {
        Lock lock = labelSyncService.automaticSyncLock();
        boolean locked = false;
        try {
            locked = lock.tryLock(10, TimeUnit.SECONDS);
            if (!locked) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "OmniLabel is busy labeling emails. Try again in a moment.");
            }
            return work.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Interrupted");
        } finally {
            if (locked) lock.unlock();
        }
    }

    private MlClient.TrainedClassifyResponse score(Long labelId, List<CachedEmail> emails) {
        List<MlClient.EmailBatchItem> items = emails.stream().map(LabelSyncService::toBatchItem).toList();
        String key = LabelSyncService.modelKey(label(labelId));
        try {
            return mlClient.classifyTrained(key, items);
        } catch (MlClient.LabelNotTrainedException e) {
            // ml-service restarted and lost its models
            labelSyncService.retrainLabel(labelId);
            return mlClient.classifyTrained(key, items);
        }
    }

    private void retrain(SmartLabel label) {
        try {
            labelSyncService.retrainLabel(label.getId());
        } catch (Exception e) {
            log.warn("Retrain after re-check failed for '{}': {}", label.getName(), e.getMessage());
        }
    }

    private Set<String> removeInGmail(SmartLabel label, List<String> ids) {
        return ids.isEmpty() ? Set.of() : gmailClient.batchRemoveLabel(ids, label.getGmailLabelName());
    }

    private static boolean canRemove(LabeledEmail e) {
        return !e.isExample() && !e.isUserCorrected() && LABELED_BY_MODEL.contains(e.getClassificationSource());
    }

    private Set<String> rejectedIds(Long labelId) {
        return ignoredEmails.findBySmartLabelId(labelId).stream().map(IgnoredEmail::getEmailId).collect(Collectors.toSet());
    }

    private SmartLabel label(Long labelId) {
        return smartLabels.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));
    }

    private static List<String> distinct(List<String> ids) {
        return ids == null ? List.of() : ids.stream().filter(Objects::nonNull).distinct().toList();
    }

    private static String text(String s) {
        return s != null ? s : "";
    }
}
