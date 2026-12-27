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
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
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

    public static final int DESIGN_K = 10;
    public static final int CLIFF_TARGET = 40;
    private static final int SAMPLED_NEG_TARGET = 200;
    private static final int SYNC_DIFF_MAX_CHECK = 30;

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
                label.getSlug(),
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

    /**
     * Detect user unlabels performed directly inside Gmail by inspecting existing labeled
     * messages. Deleted (404) or trashed messages yield NO signal and are never added to
     * IgnoredEmail. Returns true if any unlabel was recorded (caller should retrain).
     */
    private boolean reconcileGmailUnlabels(SmartLabel label) {
        String gmailLabelId = gmailClient.findLabelId(label.getGmailLabelName());
        if (gmailLabelId == null) {
            return false;
        }
        List<LabeledEmail> existing = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(label.getId());
        int checked = 0;
        boolean changed = false;
        for (LabeledEmail le : existing) {
            if (checked >= SYNC_DIFF_MAX_CHECK) break;
            if (le.isExample()) continue;
            checked++;
            Optional<List<String>> currentLabelsOpt = gmailClient.getMessageLabelIds(le.getId());
            if (currentLabelsOpt.isEmpty()) {
                // Deleted (404) or trashed -> NO negative signal
                continue;
            }
            if (!currentLabelsOpt.get().contains(gmailLabelId)) {
                if (!ignoredEmailRepository.existsByEmailIdAndSmartLabelId(le.getId(), label.getId())) {
                    ignoredEmailRepository.save(new IgnoredEmail(le.getId(), label.getId()));
                }
                labeledEmailRepository.delete(le);
                changed = true;
                log.info("Sync-diff detected Gmail unlabel for {} under '{}'", le.getId(), label.getName());
            }
        }
        return changed;
    }

    private static MlClient.EmailBatchItem toBatchItem(CachedEmail ce) {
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
                    msgId -> cachedEmailRepository.findById(msgId)
                            .filter(ce -> ce.getEmailDate() != null)
                            .map(ce -> new EmailDto(
                                    ce.getId(),
                                    ce.getSender(),
                                    ce.getSubject(),
                                    ce.getSnippet(),
                                    "",
                                    ce.getEmailDate().toEpochMilli(),
                                    Boolean.TRUE.equals(ce.getIsPromotional())
                            ))
                            .orElse(null)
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

        // Ensure the label is created in Gmail now that the user has triggered a sync
        String gmailLabelName = label.getGmailLabelName();
        try {
            gmailClient.ensureLabelExists(gmailLabelName);
            // Detect any manual unlabels done directly inside Gmail (delete/trash = no signal)
            if (reconcileGmailUnlabels(label)) {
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
                    usesTrainedModel(label.getId()) ? "label-lr" : "zero-shot",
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

                boolean useTrained = usesTrainedModel(label.getId());
                Map<String, Boolean> matchMap = new HashMap<>();
                Map<String, Double> scoreMap = new HashMap<>();
                Map<String, String> detailMap = new HashMap<>();
                double batchLatencyMs = 0.0;
                String auditSource = useTrained ? "label-lr" : "zero-shot";

                if (useTrained) {
                    MlClient.TrainedClassifyResponse tResp;
                    try {
                        tResp = mlClient.classifyTrained(label.getSlug(), items);
                    } catch (MlClient.LabelNotTrainedException nte) {
                        // HTTP 404 recovery: retrain from DB and retry once
                        log.info("404 from ml-service for '{}'; retraining from DB...", label.getSlug());
                        boolean trained = retrainLabel(label.getId());
                        tResp = trained ? mlClient.classifyTrained(label.getSlug(), items) : null;
                    }
                    if (tResp != null && tResp.results() != null) {
                        batchLatencyMs = tResp.embed_and_score_ms();
                        for (MlClient.TrainedItemResult r : tResp.results()) {
                            matchMap.put(r.id(), r.is_match());
                            scoreMap.put(r.id(), r.score());
                            detailMap.put(r.id(), String.format("Score: %.3f (thr %.2f)", r.score(), tResp.threshold_used()));
                        }
                    } else {
                        useTrained = false;
                        auditSource = "zero-shot";
                    }
                }

                if (!useTrained) {
                    MlClient.BatchClassifyResponse zResp = mlClient.classifyBatchWithTiming(
                            label.getSlug(),
                            label.getPrompt(),
                            items
                    );
                    batchLatencyMs = zResp.embed_and_score_ms();
                    for (MlClient.BatchItemResult r : zResp.results()) {
                        matchMap.put(r.id(), r.is_match());
                        scoreMap.put(r.id(), r.effective_score());
                        detailMap.put(r.id(), r.is_noise()
                                ? "Filtered (negative anchor)"
                                : String.format("Sim: %.3f", r.effective_score()));
                    }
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

                    auditList.add(new com.hackathon.backend.dto.EmailAuditDto(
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
                                auditList.add(new com.hackathon.backend.dto.EmailAuditDto(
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
                                    "Downloading candidate batch from Gmail...",
                                    "Gmail Sync",
                                    false,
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
                    0.0,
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
            final String gLabel = label.getGmailLabelName();
            final List<String> toTag = new ArrayList<>(addedIds);
            GMAIL_TAGGING_POOL.submit(() -> {
                try {
                    gmailClient.ensureLabelExists(gLabel);
                    gmailClient.batchAddLabel(toTag, gLabel);
                } catch (Exception e) {
                    log.warn("Failed to tag seed examples in Gmail for '{}': {}", gLabel, e.getMessage());
                }
            });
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
            resp = mlClient.classifyTrained(label.getSlug(), items);
        } catch (MlClient.LabelNotTrainedException nte) {
            boolean trained = retrainLabel(labelId);
            if (!trained) {
                return new ReviewQueueResponse(Collections.emptyList(), 0.45, 0);
            }
            resp = mlClient.classifyTrained(label.getSlug(), items);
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
            final String gLabel = label.getGmailLabelName();
            GMAIL_TAGGING_POOL.submit(() -> {
                try {
                    gmailClient.ensureLabelExists(gLabel);
                    gmailClient.batchAddLabel(List.of(messageId), gLabel);
                } catch (Exception e) {
                    log.warn("Failed to apply Gmail label '{}' for reviewed email {}: {}", gLabel, messageId, e.getMessage());
                }
            });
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
            int deletedIgnored
    ) {}

    /**
     * Two-way reconciliation: Gmail is the source of truth for label membership.
     * - Emails present in Gmail label but missing from DB -> added to DB (from cache if present).
     * - Emails in DB but missing from Gmail label:
     *     * Deleted (404) or TRASH -> removed from DB display only (NO negative signal).
     *     * Still alive without label -> recorded as IgnoredEmail (user unlabel) and removed from DB.
     */
    @Transactional
    public ReconcileResult reconcileLabelFromGmail(Long labelId) {
        SmartLabel label = smartLabelRepository.findById(labelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + labelId));
        String gLabel = label.getGmailLabelName();
        List<String> gmailIdsList = gmailClient.listMessageIdsForLabel(gLabel);
        Set<String> gmailIds = new HashSet<>(gmailIdsList);

        List<LabeledEmail> dbEmails = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(labelId);
        Set<String> dbIds = dbEmails.stream().map(LabeledEmail::getId).collect(Collectors.toSet());

        int removedFromDb = 0;
        int unlabelsDetected = 0;
        int deletedIgnored = 0;
        boolean needsRetrain = false;

        for (LabeledEmail le : dbEmails) {
            if (!gmailIds.contains(le.getId())) {
                Optional<List<String>> msgLabels = gmailClient.getMessageLabelIds(le.getId());
                if (msgLabels.isEmpty()) {
                    deletedIgnored++;
                } else {
                    if (!ignoredEmailRepository.existsByEmailIdAndSmartLabelId(le.getId(), labelId)) {
                        ignoredEmailRepository.save(new IgnoredEmail(le.getId(), labelId));
                    }
                    unlabelsDetected++;
                    needsRetrain = true;
                }
                labeledEmailRepository.delete(le);
                removedFromDb++;
            }
        }

        int addedFromGmail = 0;
        for (String gid : gmailIds) {
            if (!dbIds.contains(gid)) {
                var ceOpt = cachedEmailRepository.findById(gid);
                if (ceOpt.isPresent()) {
                    CachedEmail ce = ceOpt.get();
                    LabeledEmail le = new LabeledEmail(
                            ce.getId(), label, ce.getSender(), ce.getSubject(), ce.getSnippet(),
                            ce.getEmailDate(), 0.0f, "gmail-sync"
                    );
                    labeledEmailRepository.save(le);
                    addedFromGmail++;
                }
            }
        }
        labeledEmailRepository.flush();

        if (needsRetrain && getPositiveCount(labelId) > 0) {
            try {
                retrainLabel(labelId);
            } catch (Exception e) {
                log.warn("Retrain after reconcile failed for '{}': {}", label.getName(), e.getMessage());
            }
        }

        long finalDbTotal = labeledEmailRepository.countBySmartLabelId(labelId);
        return new ReconcileResult(gmailIds.size(), (int) finalDbTotal, addedFromGmail, removedFromDb, unlabelsDetected, deletedIgnored);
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
        allIdsToStrip.addAll(gmailClient.listMessageIdsForLabel(gLabel));

        // 1. Batch remove label from ALL matching messages in Gmail
        if (!allIdsToStrip.isEmpty()) {
            gmailClient.batchRemoveLabel(new ArrayList<>(allIdsToStrip), gLabel);
        }

        // 2. Delete all records from database and reset model version
        labeledEmailRepository.deleteAll(emails);
        label.setModelVersion(0);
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
