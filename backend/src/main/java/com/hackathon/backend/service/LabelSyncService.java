package com.hackathon.backend.service;

import com.hackathon.backend.dto.EmailDto;
import com.hackathon.backend.dto.SyncProgressEvent;
import com.hackathon.backend.dto.SyncResultDto;
import com.hackathon.backend.model.CachedEmail;
import com.hackathon.backend.model.IgnoredEmail;
import com.hackathon.backend.model.LabeledEmail;
import com.hackathon.backend.model.SmartLabel;
import com.hackathon.backend.repository.CachedEmailRepository;
import com.hackathon.backend.repository.IgnoredEmailRepository;
import com.hackathon.backend.repository.LabeledEmailRepository;
import com.hackathon.backend.repository.SmartLabelRepository;
import jakarta.annotation.PostConstruct;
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

    public LabelSyncService(GmailClient gmailClient,
                            MlClient mlClient,
                            SmartLabelRepository smartLabelRepository,
                            LabeledEmailRepository labeledEmailRepository,
                            CachedEmailRepository cachedEmailRepository,
                            IgnoredEmailRepository ignoredEmailRepository) {
        this.gmailClient = gmailClient;
        this.mlClient = mlClient;
        this.smartLabelRepository = smartLabelRepository;
        this.labeledEmailRepository = labeledEmailRepository;
        this.cachedEmailRepository = cachedEmailRepository;
        this.ignoredEmailRepository = ignoredEmailRepository;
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
        return syncLabelWithProgress(labelId, max, 25, null, () -> false);
    }

    public SyncResultDto syncLabelWithProgress(Long labelId, int maxCandidates, int targetMatches,
                                               Consumer<SyncProgressEvent> progressListener) {
        return syncLabelWithProgress(labelId, maxCandidates, targetMatches, progressListener, () -> false);
    }

    public SyncResultDto syncLabelWithProgress(Long labelId, int maxCandidates, int targetMatches,
                                               Consumer<SyncProgressEvent> progressListener,
                                               BooleanSupplier isCancelled) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));

        // Existing stored count for this label
        long existingCount = labeledEmailRepository.countBySmartLabelId(label.getId());
        int currentTotalMatched = (int) existingCount;

        // Collect all IDs untagged by user for this label so they are NEVER re-added
        Set<String> ignoredIds = ignoredEmailRepository.findBySmartLabelId(label.getId()).stream()
                .map(IgnoredEmail::getEmailId)
                .collect(Collectors.toSet());

        // Ensure the label is created in Gmail now that the user has triggered a sync
        String gmailLabelName = label.getGmailLabelName();
        try {
            gmailClient.ensureLabelExists(gmailLabelName);
        } catch (Exception e) {
            log.warn("Failed to ensure Gmail label '{}' on sync: {}", gmailLabelName, e.getMessage());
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
                    0,
                    0.0,
                    "sentence-transformer",
                    "Searching Gmail candidates..."
            ));
        }

        int[] scanTarget = new int[]{maxCandidates};
        int[] evaluated = new int[]{0};
        int[] matched = new int[]{0};
        int[] alreadyStored = new int[]{0};
        int[] currentTotalMatchedArr = new int[]{currentTotalMatched};
        int[] queryCountArr = new int[]{0};
        int[] fallbackCountArr = new int[]{0};
        String[] queryWarningArr = new String[]{null};

        List<com.hackathon.backend.dto.EmailAuditDto> auditList = new ArrayList<>();
        List<String> newlyMatchedIds = new ArrayList<>();

        final int BATCH_SIZE = 6;
        List<EmailDto> pendingBatch = new ArrayList<>(BATCH_SIZE);

        Consumer<List<EmailDto>> flushBatch = (batchToProcess) -> {
            if (batchToProcess.isEmpty() || isCancelled.getAsBoolean()) return;
            try {
                List<MlClient.EmailBatchItem> items = batchToProcess.stream()
                        .map(d -> new MlClient.EmailBatchItem(d.id(), d.from(), d.subject(), d.snippet(), d.isPromotional()))
                        .toList();

                List<MlClient.BatchItemResult> results = mlClient.classifyBatch(
                        label.getSlug(),
                        label.getPrompt(),
                        items
                );

                Map<String, MlClient.BatchItemResult> resultMap = results.stream()
                        .collect(Collectors.toMap(
                                MlClient.BatchItemResult::id,
                                r -> r,
                                (existing, replacement) -> existing
                        ));

                for (EmailDto dto : batchToProcess) {
                    if (isCancelled.getAsBoolean()) break;
                    evaluated[0]++;
                    MlClient.BatchItemResult res = resultMap.get(dto.id());
                    boolean isMatch = res != null && res.is_match();
                    double conf = res != null && res.confidence() > 0 ? res.confidence() : (isMatch ? 0.95 : 0.10);
                    double itemLatency = res != null && res.latency_ms() > 0 ? res.latency_ms() : 1.0;
                    String auditSource = (res != null && res.source() != null && !res.source().isBlank())
                            ? res.source()
                            : "sentence-transformer";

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
                                (float) conf,
                                auditSource
                        );
                        labeledEmailRepository.save(record);
                        matched[0]++;
                        currentTotalMatchedArr[0]++;
                        newlyMatchedIds.add(dto.id());
                    }

                    String detailText = (res != null && res.is_noise())
                            ? "Filtered (Promotional/Marketing Noise)"
                            : "Confidence: " + Math.round(conf * 100) + "%";

                    auditList.add(new com.hackathon.backend.dto.EmailAuditDto(
                            dto.id(),
                            dto.from(),
                            dto.subject(),
                            isMatch,
                            itemLatency,
                            conf,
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
                                itemLatency,
                                conf,
                                auditSource,
                                null
                        ));
                    }
                }
            } catch (Exception e) {
                log.warn("Error processing batch of {} emails for label {}: {}", batchToProcess.size(), label.getName(), e.getMessage());
            } finally {
                batchToProcess.clear();
            }
        };

        try {
            gmailClient.streamRecentEmails(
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
                                auditList.add(new com.hackathon.backend.dto.EmailAuditDto(
                                        dto.id(),
                                        dto.from(),
                                        dto.subject(),
                                        false,
                                        0.1,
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
                                            0.1,
                                            0.0,
                                            "ignored",
                                            null
                                    ));
                                }
                                return;
                            }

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
                                    progressListener.accept(new SyncProgressEvent(
                                            "progress",
                                            alreadyStored[0] + evaluated[0],
                                            currentTotalMatchedArr[0],
                                            scanTarget[0],
                                            dto.subject(),
                                            dto.from(),
                                            true,
                                            cacheCheckMs,
                                            1.0,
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
                                    "Downloading candidate batch from Gmail...",
                                    "Gmail Sync",
                                    false,
                                    0,
                                    0.0,
                                    "network",
                                    null
                            ));
                        }
                    }
            );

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
            return new SyncResultDto(scanTarget[0], evaluated[0], matched[0], alreadyStored[0]);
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
                    0,
                    0.95,
                    null,
                    "Sync complete. " + matched[0] + " new emails labeled.",
                    auditList,
                    queryCountArr[0],
                    fallbackCountArr[0],
                    queryWarningArr[0]
            ));
        }

        // 2. Perform Gmail API batch labeling ONLY for newly matched emails asynchronously
        if (!newlyMatchedIds.isEmpty()) {
            final String gLabel = label.getGmailLabelName();
            final List<String> toTag = new ArrayList<>(newlyMatchedIds);
            GMAIL_TAGGING_POOL.submit(() -> {
                log.info("Async batch syncing {} newly matched emails to Gmail under '{}'...", toTag.size(), gLabel);
                try {
                    gmailClient.batchAddLabel(toTag, gLabel);
                } catch (Exception e) {
                    log.warn("Async Gmail batch labeling error: {}", e.getMessage());
                }
            });
        }

        return new SyncResultDto(
                scanTarget[0],
                evaluated[0],
                matched[0],
                alreadyStored[0]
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

        log.info("Untagged email {} from label {} and recorded negative feedback", messageId, label.getName());
    }

    @Transactional
    public void resetFeedback(Long labelId) {
        ignoredEmailRepository.deleteBySmartLabelId(labelId);
        log.info("Cleared negative feedback exclusions for label id {}", labelId);
    }

    @Transactional
    public int clearEmails(Long labelId) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));

        List<LabeledEmail> emails = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(labelId);
        List<String> ids = emails.stream().map(LabeledEmail::getId).collect(Collectors.toList());

        // 1. Batch remove label from Gmail
        if (!ids.isEmpty()) {
            gmailClient.batchRemoveLabel(ids, label.getGmailLabelName());
        }

        // 2. Delete all records from database
        labeledEmailRepository.deleteAll(emails);

        log.info("Cleared {} emails for label '{}' and stripped Gmail label '{}'", ids.size(), label.getName(), label.getGmailLabelName());
        return ids.size();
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
