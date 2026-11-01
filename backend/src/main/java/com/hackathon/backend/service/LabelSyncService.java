package com.hackathon.backend.service;

import com.hackathon.backend.dto.EmailDto;
import com.hackathon.backend.dto.SyncResultDto;
import com.hackathon.backend.model.LabeledEmail;
import com.hackathon.backend.model.SmartLabel;
import com.hackathon.backend.repository.LabeledEmailRepository;
import com.hackathon.backend.repository.SmartLabelRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import com.hackathon.backend.model.CachedEmail;
import com.hackathon.backend.repository.CachedEmailRepository;
import jakarta.annotation.PostConstruct;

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

    public LabelSyncService(GmailClient gmailClient,
                            MlClient mlClient,
                            SmartLabelRepository smartLabelRepository,
                            LabeledEmailRepository labeledEmailRepository,
                            CachedEmailRepository cachedEmailRepository) {
        this.gmailClient = gmailClient;
        this.mlClient = mlClient;
        this.smartLabelRepository = smartLabelRepository;
        this.labeledEmailRepository = labeledEmailRepository;
        this.cachedEmailRepository = cachedEmailRepository;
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

    public SyncResultDto syncLabel(Long labelId, int max) {
        return syncLabelWithProgress(labelId, max, 25, false, null);
    }

    public SyncResultDto syncLabelWithProgress(Long labelId, int maxCandidates, int targetMatches,
                                               java.util.function.Consumer<com.hackathon.backend.dto.SyncProgressEvent> progressListener) {
        return syncLabelWithProgress(labelId, maxCandidates, targetMatches, false, progressListener);
    }

    public SyncResultDto syncLabelWithProgress(Long labelId, int maxCandidates, int targetMatches,
                                               boolean useLinearClassifier,
                                               java.util.function.Consumer<com.hackathon.backend.dto.SyncProgressEvent> progressListener) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));

        boolean isTrained = label.isTrained();
        int modelVersion = label.getModelVersion();
        int totalSamples = label.getSampleCount();

        // Existing stored count for this label
        long existingCount = labeledEmailRepository.countBySmartLabelId(label.getId());
        int currentTotalMatched = (int) existingCount;

        // Ensure the label is created in Gmail now that the user has triggered a sync
        String gmailLabelName = label.getGmailLabelName();
        try {
            gmailClient.ensureLabelExists(gmailLabelName);
        } catch (Exception e) {
            log.warn("Failed to ensure Gmail label '{}' on sync: {}", gmailLabelName, e.getMessage());
        }

        // Emit instant "init" event so the drawer appears on the frontend with 0 delay!
        if (progressListener != null) {
            progressListener.accept(new com.hackathon.backend.dto.SyncProgressEvent(
                    "init",
                    0,
                    currentTotalMatched,
                    maxCandidates,
                    "Connecting to Gmail and downloading candidate messages...",
                    null,
                    false,
                    0,
                    null,
                    isTrained,
                    modelVersion,
                    currentTotalMatched,
                    "Searching Gmail candidates..."
            ));
        }

        int[] scanTarget = new int[]{maxCandidates};
        int[] evaluated = new int[]{0};
        int[] matched = new int[]{0};
        int[] alreadyStored = new int[]{0};
        int[] currentTotalMatchedArr = new int[]{currentTotalMatched};
        boolean[] isTrainedArr = new boolean[]{isTrained};
        boolean[] previouslyTrainedArr = new boolean[]{isTrained};
        int[] modelVersionArr = new int[]{modelVersion};
        int[] totalSamplesArr = new int[]{totalSamples};
        int[] queryCountArr = new int[]{0};
        int[] fallbackCountArr = new int[]{0};
        String[] queryWarningArr = new String[]{null};

        List<com.hackathon.backend.dto.EmailAuditDto> auditList = new java.util.ArrayList<>();
        List<String> newlyMatchedIds = new java.util.ArrayList<>();

        try {
            gmailClient.streamRecentEmails(
                    maxCandidates,
                    label.getGmailQuery(),
                    msgId -> {
                        // 1. Check global email cache (stores ALL seen emails across all labels!)
                        var cached = cachedEmailRepository.findById(msgId);
                        if (cached.isPresent()) {
                            var ce = cached.get();
                            return new EmailDto(ce.getId(), ce.getSender(), ce.getSubject(), ce.getSnippet(), "",
                                    ce.getEmailDate() != null ? ce.getEmailDate().toEpochMilli() : 0L);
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
                        try {
                            long iterationStart = System.nanoTime();
                            boolean isAlreadyStored = labeledEmailRepository.existsByIdAndSmartLabelId(dto.id(), label.getId());
                            double rawCacheMs = (System.nanoTime() - iterationStart) / 1_000_000.0;
                            double cacheCheckMs = Math.round(rawCacheMs * 10.0) / 10.0;
                            if (cacheCheckMs <= 0.0) cacheCheckMs = 0.1;

                            if (isAlreadyStored) {
                                alreadyStored[0]++;
                                auditList.add(new com.hackathon.backend.dto.EmailAuditDto(
                                        dto.id(),
                                        dto.from(),
                                        dto.subject(),
                                        true,
                                        cacheCheckMs,
                                        1.0,
                                        "cached",
                                        "Already labeled in database"
                                ));

                                if (progressListener != null) {
                                    progressListener.accept(new com.hackathon.backend.dto.SyncProgressEvent(
                                            "progress",
                                            alreadyStored[0] + evaluated[0],
                                            alreadyStored[0] + matched[0],
                                            scanTarget[0],
                                            dto.subject(),
                                            dto.from(),
                                            true,
                                            cacheCheckMs,
                                            1.0,
                                            "cached",
                                            isTrainedArr[0],
                                            modelVersionArr[0],
                                            currentTotalMatchedArr[0],
                                            null
                                    ));
                                }
                                return;
                            }

                            evaluated[0]++;
                            MlClient.ClassifyResponse res = mlClient.classify(
                                    label.getSlug(),
                                    label.getPrompt(),
                                    dto.from(),
                                    dto.subject(),
                                    dto.snippet(),
                                    useLinearClassifier
                            );

                            isTrainedArr[0] = res.is_trained();
                            totalSamplesArr[0] = res.positive_samples();
                            modelVersionArr[0] = res.model_version();
                            double conf = res.confidence() > 0 ? res.confidence() : (res.is_match() ? 0.95 : 0.10);

                            String auditSource = (res.source() != null && !res.source().isBlank())
                                    ? res.source()
                                    : "sentence-transformer";

                            Instant emailTimestamp = dto.internalDate() > 0
                                    ? Instant.ofEpochMilli(dto.internalDate())
                                    : parseDate(dto.date());

                            // Save to global cache so future syncs across any label never need to re-download from Gmail
                            try {
                                if (!cachedEmailRepository.existsById(dto.id())) {
                                    cachedEmailRepository.save(new CachedEmail(dto.id(), dto.from(), dto.subject(), dto.snippet(), emailTimestamp));
                                }
                            } catch (Exception ignored) {}

                            if (res.is_match()) {
                                LabeledEmail record = new LabeledEmail(
                                        dto.id(),
                                        label,
                                        dto.from(),
                                        dto.subject(),
                                        dto.snippet(),
                                        emailTimestamp,
                                        (float) conf,
                                        auditSource
                                );
                                labeledEmailRepository.save(record);
                                matched[0]++;
                                currentTotalMatchedArr[0]++;
                                newlyMatchedIds.add(dto.id());
                            }

                            double trueIterationMs = Math.round(((System.nanoTime() - iterationStart) / 1_000_000.0) * 10.0) / 10.0;
                            if (trueIterationMs <= 0.0) trueIterationMs = 1.0;

                            auditList.add(new com.hackathon.backend.dto.EmailAuditDto(
                                    dto.id(),
                                    dto.from(),
                                    dto.subject(),
                                    res.is_match(),
                                    trueIterationMs,
                                    conf,
                                    auditSource,
                                    "Confidence: " + Math.round(conf * 100) + "%"
                            ));

                            if (!previouslyTrainedArr[0] && isTrainedArr[0]) {
                                previouslyTrainedArr[0] = true;
                                if (progressListener != null) {
                                    progressListener.accept(new com.hackathon.backend.dto.SyncProgressEvent(
                                            "trained",
                                            alreadyStored[0] + evaluated[0],
                                            alreadyStored[0] + matched[0],
                                            scanTarget[0],
                                            dto.subject(),
                                            dto.from(),
                                            res.is_match(),
                                            trueIterationMs,
                                            conf,
                                            auditSource,
                                            true,
                                            modelVersionArr[0],
                                            currentTotalMatchedArr[0],
                                            "Target of " + targetMatches + " matching emails reached! 50/50 balanced model trained."
                                    ));
                                }
                            }

                            if (progressListener != null) {
                                progressListener.accept(new com.hackathon.backend.dto.SyncProgressEvent(
                                        "progress",
                                        alreadyStored[0] + evaluated[0],
                                        alreadyStored[0] + matched[0],
                                        scanTarget[0],
                                        dto.subject(),
                                        dto.from(),
                                        res.is_match(),
                                        trueIterationMs,
                                        conf,
                                        auditSource,
                                        isTrainedArr[0],
                                        modelVersionArr[0],
                                        currentTotalMatchedArr[0],
                                        null
                                ));
                            }

                        } catch (Exception e) {
                            log.warn("Error processing email {} for label {}: {}", dto.id(), label.getName(), e.getMessage());
                        }
                    },
                    () -> {
                        // Heartbeat callback: emitted if consumer is waiting on network I/O from Gmail API
                        if (progressListener != null) {
                            progressListener.accept(new com.hackathon.backend.dto.SyncProgressEvent(
                                    "progress",
                                    alreadyStored[0] + evaluated[0],
                                    alreadyStored[0] + matched[0],
                                    scanTarget[0],
                                    "Downloading candidate batch from Gmail...",
                                    "Gmail Sync",
                                    false,
                                    0,
                                    0.0,
                                    "network",
                                    isTrainedArr[0],
                                    modelVersionArr[0],
                                    currentTotalMatchedArr[0],
                                    null
                            ));
                        }
                    }
            );
        } catch (Exception e) {
            log.error("Failed to fetch Gmail messages for label {}: {}", label.getName(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Gmail fetch failed: " + e.getMessage(), e);
        }

        // Flush database changes
        labeledEmailRepository.flush();

        // Update label state with true positive match count
        int finalMatchedCount = (int) labeledEmailRepository.countBySmartLabelId(label.getId());
        label.setSampleCount(finalMatchedCount);
        boolean trainedAndReady = isTrainedArr[0] && finalMatchedCount >= 25;
        label.setTrained(trainedAndReady);
        label.setModelVersion(modelVersionArr[0]);
        if (trainedAndReady && label.getLastTrainedAt() == null) {
            label.setLastTrainedAt(Instant.now());
        }
        smartLabelRepository.saveAndFlush(label);

        // 1. Emit "complete" event IMMEDIATELY so the audit report appears with 0ms delay!
        if (progressListener != null) {
            progressListener.accept(new com.hackathon.backend.dto.SyncProgressEvent(
                    "complete",
                    alreadyStored[0] + evaluated[0],
                    alreadyStored[0] + matched[0],
                    scanTarget[0],
                    null,
                    null,
                    false,
                    0,
                    0.5,
                    null,
                    isTrainedArr[0],
                    modelVersionArr[0],
                    currentTotalMatchedArr[0],
                    "Sync complete. " + matched[0] + " new emails labeled.",
                    auditList,
                    queryCountArr[0],
                    fallbackCountArr[0],
                    queryWarningArr[0]
            ));
        }

        // 2. Perform Gmail API batch labeling asynchronously in background pool so user is never blocked
        List<String> allMatchingIds = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(label.getId())
                .stream().map(LabeledEmail::getId).collect(java.util.stream.Collectors.toList());
        if (!allMatchingIds.isEmpty()) {
            final String gLabel = label.getGmailLabelName();
            GMAIL_TAGGING_POOL.submit(() -> {
                log.info("Async batch syncing all {} matching emails to Gmail under '{}'...", allMatchingIds.size(), gLabel);
                try {
                    gmailClient.batchAddLabel(allMatchingIds, gLabel);
                } catch (Exception e) {
                    log.warn("Async Gmail batch labeling error: {}", e.getMessage());
                }
            });
        }

        // 3. Trigger asynchronous ML retraining so all newly evaluated samples are immediately incorporated into the model
        if (evaluated[0] > 0) {
            final String slug = label.getSlug();
            GMAIL_TAGGING_POOL.submit(() -> {
                try {
                    mlClient.triggerTraining(slug);
                } catch (Exception e) {
                    log.warn("Post-sync retraining trigger failed for {}: {}", slug, e.getMessage());
                }
            });
        }

        return new SyncResultDto(
                scanTarget[0],
                evaluated[0],
                matched[0],
                alreadyStored[0],
                isTrainedArr[0],
                currentTotalMatchedArr[0],
                modelVersionArr[0]
        );
    }

    @Transactional
    public void untagEmail(Long labelId, String messageId) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));

        LabeledEmail email = labeledEmailRepository.findByIdAndSmartLabelId(messageId, labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Email not found under label: " + messageId));

        // 1. Remove label from Gmail
        gmailClient.removeLabel(messageId, label.getGmailLabelName());

        // 2. Send negative feedback to ML service with 3.0x weight
        mlClient.sendFeedback(
                label.getSlug(),
                email.getSender(),
                email.getSubject(),
                email.getSnippet(),
                false, // NOT a match
                true   // User correction
        );

        // 3. Remove from database
        labeledEmailRepository.delete(email);

        // 4. Update sampleCount and check if it dropped below 25
        int newCount = (int) labeledEmailRepository.countBySmartLabelId(labelId);
        label.setSampleCount(newCount);
        if (newCount < 25) {
            label.setTrained(false);
        }
        smartLabelRepository.saveAndFlush(label);

        log.info("Untagged email {} from label {} and logged negative training feedback", messageId, label.getName());
    }

    @Transactional
    public int clearEmails(Long labelId) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));

        List<LabeledEmail> emails = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(labelId);
        List<String> ids = emails.stream().map(LabeledEmail::getId).collect(java.util.stream.Collectors.toList());

        // 1. Batch remove label from Gmail
        if (!ids.isEmpty()) {
            gmailClient.batchRemoveLabel(ids, label.getGmailLabelName());
        }

        // 2. Delete all records from database
        labeledEmailRepository.deleteAll(emails);

        // 3. Reset sample count & training status for clean testing
        label.setSampleCount(0);
        label.setTrained(false);
        label.setModelVersion(1);
        label.setLastTrainedAt(null);
        smartLabelRepository.saveAndFlush(label);

        // 4. Reset ML dataset & cached model
        mlClient.resetLabelData(label.getSlug());

        log.info("Cleared {} emails for label '{}' and stripped Gmail label '{}'", ids.size(), label.getName(), label.getGmailLabelName());
        return ids.size();
    }

    public static final java.util.Set<String> DEFAULT_SLUGS = java.util.Set.of("jobs", "orders", "appointments", "school");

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
        log.info("Executing comprehensive hard reset (clearEmails={}, wiping cache, DB, all ML models, and deleting all tracked labels from Gmail)...", clearEmails);

        // 1. Wipe all models and training datasets across ML service
        try {
            mlClient.resetAllData();
        } catch (Exception e) {
            log.warn("Failed to reset all ML models: {}", e.getMessage());
        }

        // 2. Wipe the global email cache database table
        try {
            long cachedCount = cachedEmailRepository.count();
            cachedEmailRepository.deleteAll();
            log.info("Wiped global email cache (cleared {} cached emails)", cachedCount);
        } catch (Exception e) {
            log.warn("Failed to clear email cache DB: {}", e.getMessage());
        }

        // 3. Clear all labeled emails from database
        try {
            long labeledCount = labeledEmailRepository.count();
            labeledEmailRepository.deleteAll();
            log.info("Wiped labeled emails table (cleared {} associations)", labeledCount);
        } catch (Exception e) {
            log.warn("Failed to clear labeled emails DB: {}", e.getMessage());
        }

        // 4. Collect all tracked label names and completely delete them from Gmail itself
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
        for (PresetDefinition preset : ORIGINAL_PRESETS) {
            labelsToDeleteFromGmail.add(preset.name());
            labelsToDeleteFromGmail.add(preset.gmailLabelName());
        }
        labelsToDeleteFromGmail.addAll(List.of(
                "Job Applications", "Job Application", "Jobs",
                "Orders & Tracking", "Orders",
                "Appointments", "Appointment",
                "School & Courses", "School"
        ));

        try {
            gmailClient.deleteAllMatchingLabels(labelsToDeleteFromGmail);
            gmailClient.clearCache();
            log.info("Deleted tracked labels from Gmail itself: {}", labelsToDeleteFromGmail);
        } catch (Exception e) {
            log.warn("Failed to delete labels from Gmail during hard reset: {}", e.getMessage());
        }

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
                existing.setTrained(false);
                existing.setSampleCount(0);
                existing.setModelVersion(1);
                existing.setLastTrainedAt(null);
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

        log.info("Hard reset complete: DB reset, ML reset, Gmail labels deleted, presets restored cleanly.");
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

