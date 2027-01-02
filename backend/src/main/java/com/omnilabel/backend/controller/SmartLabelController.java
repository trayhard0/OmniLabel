package com.omnilabel.backend.controller;

import com.omnilabel.backend.dto.CreateLabelRequest;
import com.omnilabel.backend.dto.LabeledEmailDto;
import com.omnilabel.backend.dto.SmartLabelDto;
import com.omnilabel.backend.dto.SyncResultDto;
import com.omnilabel.backend.model.LabeledEmail;
import com.omnilabel.backend.model.SmartLabel;
import com.omnilabel.backend.repository.LabeledEmailRepository;
import com.omnilabel.backend.repository.SmartLabelRepository;
import com.omnilabel.backend.service.GmailClient;
import com.omnilabel.backend.service.LabelSyncService;
import com.omnilabel.backend.service.RecheckService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@RestController
@RequestMapping("/api/labels")
public class SmartLabelController {

    private static final Logger log = LoggerFactory.getLogger(SmartLabelController.class);
    private final SmartLabelRepository smartLabelRepository;
    private final LabeledEmailRepository labeledEmailRepository;
    private final com.omnilabel.backend.repository.CachedEmailRepository cachedEmailRepository;
    private final LabelSyncService labelSyncService;
    private final GmailClient gmailClient;
    private final com.omnilabel.backend.service.MlClient mlClient;
    private final RecheckService recheckService;

    public SmartLabelController(SmartLabelRepository smartLabelRepository,
                                LabeledEmailRepository labeledEmailRepository,
                                com.omnilabel.backend.repository.CachedEmailRepository cachedEmailRepository,
                                LabelSyncService labelSyncService,
                                GmailClient gmailClient,
                                com.omnilabel.backend.service.MlClient mlClient,
                                RecheckService recheckService) {
        this.smartLabelRepository = smartLabelRepository;
        this.labeledEmailRepository = labeledEmailRepository;
        this.cachedEmailRepository = cachedEmailRepository;
        this.labelSyncService = labelSyncService;
        this.gmailClient = gmailClient;
        this.mlClient = mlClient;
        this.recheckService = recheckService;
    }

    @PostMapping("/refresh-cache")
    public List<com.omnilabel.backend.model.CachedEmail> refreshEmailCache(@RequestParam(defaultValue = "100") int max) {
        return labelSyncService.refreshEmailCache(max);
    }

    @PostMapping("/{id}/examples")
    public SmartLabelDto addExamples(@PathVariable Long id, @RequestBody java.util.Map<String, List<String>> body) {
        List<String> ids = body != null ? body.get("exampleEmailIds") : null;
        if (ids == null || ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select at least 1 example email (5-10 recommended)");
        }
        labelSyncService.addSeedExamples(id, ids);
        SmartLabel updated = smartLabelRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + id));
        return toDto(updated);
    }

    @GetMapping("/picker-emails")
    public LabelSyncService.PickerEmailsResponse getPickerEmails(
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "50") int max) {
        return labelSyncService.fetchPickerEmails(q, max);
    }

    @GetMapping("/cached-emails")
    public List<com.omnilabel.backend.model.CachedEmail> getCachedEmails() {
        return cachedEmailRepository.findAll(
                org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC, "emailDate")
        );
    }

    @GetMapping
    @Transactional(readOnly = true)
    public List<SmartLabelDto> listLabels() {
        return smartLabelRepository.findAll().stream()
                .map(this::toDto)
                .collect(Collectors.toList());
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    public SmartLabelDto getLabel(@PathVariable Long id) {
        return smartLabelRepository.findById(id)
                .map(this::toDto)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + id));
    }

    @PostMapping
    @Transactional
    public SmartLabelDto createLabel(@RequestBody CreateLabelRequest req) {
        if (req.name() == null || req.name().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Label name is required");
        }
        String trimmedName = req.name().trim();
        if (smartLabelRepository.existsByNameIgnoreCase(trimmedName)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A category with the name '" + trimmedName + "' already exists");
        }

        String slug = slugify(trimmedName);
        if (smartLabelRepository.existsBySlug(slug)) {
            slug = slug + "-" + System.currentTimeMillis() % 10000;
        }

        String icon = req.icon() != null && !req.icon().isBlank() ? req.icon() : "tag";
        String prompt = req.prompt() != null && !req.prompt().isBlank() ? req.prompt() : trimmedName;
        String query = req.gmailQuery() != null && !req.gmailQuery().isBlank() ? req.gmailQuery() : "";

        // Note: Gmail label is created lazily on the first sync, not during category creation
        SmartLabel label = new SmartLabel(slug, trimmedName, trimmedName, icon, prompt, query);
        SmartLabel saved = smartLabelRepository.save(label);
        if (req.exampleEmailIds() != null && !req.exampleEmailIds().isEmpty()) {
            labelSyncService.addSeedExamples(saved.getId(), req.exampleEmailIds());
            saved = smartLabelRepository.findById(saved.getId()).orElse(saved);
        }
        return toDto(saved);
    }

    @PutMapping("/{id}")
    @Transactional
    public SmartLabelDto updateLabel(@PathVariable Long id, @RequestBody com.omnilabel.backend.dto.UpdateLabelRequest req) {
        SmartLabel label = smartLabelRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + id));

        String oldPrompt = label.getPrompt() != null ? label.getPrompt().trim() : "";
        String newPrompt = req.prompt() != null ? req.prompt().trim() : "";
        String oldQuery = label.getGmailQuery() != null ? label.getGmailQuery().trim() : "";
        String newQuery = req.gmailQuery() != null ? req.gmailQuery().trim() : "";

        boolean promptChanged = !oldPrompt.equalsIgnoreCase(newPrompt);
        boolean queryChanged = !oldQuery.equalsIgnoreCase(newQuery);
        boolean needsRetraining = promptChanged || queryChanged || req.isResetModel();

        if (req.name() != null && !req.name().isBlank()) {
            String trimmedName = req.name().trim();
            if (!trimmedName.equalsIgnoreCase(label.getName())) {
                if (smartLabelRepository.existsByNameIgnoreCaseAndIdNot(trimmedName, id)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "A category with the name '" + trimmedName + "' already exists");
                }
                String currentGmailName = label.getGmailLabelName() != null ? label.getGmailLabelName() : label.getName();
                try {
                    gmailClient.renameLabel(currentGmailName, trimmedName);
                    log.info("Renamed Gmail label from '{}' to '{}'", currentGmailName, trimmedName);
                } catch (Exception e) {
                    log.warn("Failed to rename label in Gmail from '{}' to '{}': {}", currentGmailName, trimmedName, e.getMessage());
                }
                label.setName(trimmedName);
                label.setGmailLabelName(trimmedName);
            }
        }
        if (req.icon() != null && !req.icon().isBlank()) {
            label.setIcon(req.icon().trim());
        }
        if (req.prompt() != null && !req.prompt().isBlank()) {
            label.setPrompt(newPrompt);
        }
        if (req.gmailQuery() != null) {
            label.setGmailQuery(newQuery);
        }

        if (req.isClearExistingEmails()) {
            try {
                labelSyncService.clearEmails(id);
            } catch (Exception e) {
                log.warn("Failed to clear previous emails during label update for {}: {}", id, e.getMessage());
            }
        }
        if (req.isResetModel()) {
            try {
                labelSyncService.resetFeedback(id);
            } catch (Exception e) {
                log.warn("Failed to reset negative feedback for label {}: {}", id, e.getMessage());
            }
        }

        SmartLabel saved = smartLabelRepository.save(label);
        return toDto(saved);
    }

    @DeleteMapping("/{id}")
    @Transactional
    public void deleteLabel(@PathVariable Long id) {
        SmartLabel label = smartLabelRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + id));

        // 1. Untag all emails and reset ML models/data for this label
        try {
            labelSyncService.clearEmails(id);
        } catch (Exception e) {
            log.warn("Failed to clear emails before deleting label {}: {}", id, e.getMessage());
        }

        // 2. Delete label completely from Gmail
        try {
            if (label.getGmailLabelName() != null && !label.getGmailLabelName().isBlank()) {
                gmailClient.deleteLabel(label.getGmailLabelName());
            }
            if (label.getName() != null && !label.getName().equalsIgnoreCase(label.getGmailLabelName())) {
                gmailClient.deleteLabel(label.getName());
            }
        } catch (Exception e) {
            log.warn("Failed to delete Gmail label '{}': {}", label.getGmailLabelName(), e.getMessage());
        }

        // 3. Delete from database
        labelSyncService.forgetGmailMembers(id, false);
        smartLabelRepository.delete(label);
    }

    @GetMapping("/{id}/gmail-stats")
    public GmailClient.GmailLabelStats getGmailStats(@PathVariable Long id) {
        SmartLabel label = smartLabelRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + id));
        return gmailClient.getLabelStats(label.getGmailLabelName());
    }

    @PostMapping("/hard-reset")
    public List<SmartLabelDto> hardReset(@RequestParam(defaultValue = "false") boolean clearEmails) {
        labelSyncService.hardResetTracking(clearEmails);
        return listLabels();
    }

    @GetMapping("/{id}/emails")
    @Transactional(readOnly = true)
    public List<LabeledEmailDto> listEmails(@PathVariable Long id) {
        if (!smartLabelRepository.existsById(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + id);
        }
        return labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(id).stream()
                .map(e -> new LabeledEmailDto(
                        e.getId(),
                        id,
                        e.getSender(),
                        e.getSubject(),
                        e.getSnippet(),
                        e.getEmailDate(),
                        e.getConfidence(),
                        e.getClassificationSource(),
                        e.isUserCorrected(),
                        e.isExample(),
                        e.getLabeledAt()
                ))
                .collect(Collectors.toList());
    }

    @PostMapping("/{id}/emails/{messageId}/confirm")
    public LabeledEmailDto confirmEmail(@PathVariable Long id, @PathVariable String messageId) {
        LabeledEmail e = labelSyncService.confirmEmail(id, messageId);
        return new LabeledEmailDto(
                e.getId(),
                id,
                e.getSender(),
                e.getSubject(),
                e.getSnippet(),
                e.getEmailDate(),
                e.getConfidence(),
                e.getClassificationSource(),
                e.isUserCorrected(),
                e.isExample(),
                e.getLabeledAt()
        );
    }

    @GetMapping("/{id}/training-stats")
    @Transactional(readOnly = true)
    public com.omnilabel.backend.dto.TrainingStatsDto getTrainingStats(@PathVariable Long id) {
        SmartLabel label = smartLabelRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + id));
        long ex = labelSyncService.getExampleCount(id);
        long conf = labelSyncService.getConfirmedCount(id);
        long totalPos = ex + conf;
        long unl = labelSyncService.getUnlabelCount(id);
        return new com.omnilabel.backend.dto.TrainingStatsDto(
                id,
                label.getModelVersion(),
                label.getLastTrainedAt(),
                ex,
                conf,
                totalPos,
                unl,
                totalPos > 0
        );
    }

    @PostMapping("/{id}/retrain")
    public boolean retrainLabel(@PathVariable Long id) {
        return labelSyncService.retrainLabel(id);
    }

    @GetMapping("/{id}/review-queue")
    public LabelSyncService.ReviewQueueResponse getReviewQueue(
            @PathVariable Long id,
            @RequestParam(defaultValue = "5") int limit,
            @RequestParam(defaultValue = "") String excludeIds) {
        java.util.Set<String> skips = new java.util.HashSet<>();
        if (excludeIds != null && !excludeIds.isBlank()) {
            for (String s : excludeIds.split(",")) {
                String t = s.trim();
                if (!t.isEmpty()) skips.add(t);
            }
        }
        return labelSyncService.getReviewQueue(id, limit, skips);
    }

    @PostMapping("/{id}/review-queue/{messageId}")
    public SmartLabelDto answerReviewItem(
            @PathVariable Long id,
            @PathVariable String messageId,
            @RequestBody java.util.Map<String, String> body) {
        String decision = body != null ? body.get("decision") : null;
        labelSyncService.answerReviewItem(id, messageId, decision);
        SmartLabel updated = smartLabelRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + id));
        return toDto(updated);
    }

    /** What a re-check would change. Changes nothing. */
    @GetMapping("/{id}/recheck")
    public RecheckService.Preview previewRecheck(@PathVariable Long id) {
        return recheckService.preview(id);
    }

    @PostMapping("/{id}/recheck")
    public RecheckService.Applied applyRecheck(@PathVariable Long id, @RequestBody RecheckService.Choices choices) {
        return recheckService.apply(id, choices);
    }

    @PostMapping("/{id}/recheck/undo")
    public void undoRecheck(@PathVariable Long id) {
        recheckService.undo(id);
    }

    @PostMapping("/{id}/sync")
    public SyncResultDto sync(@PathVariable Long id, @RequestParam(defaultValue = "100") int max) {
        return labelSyncService.syncLabelWithProgress(id, max, 25, null);
    }

    @GetMapping(value = "/{id}/sync-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter syncStream(@PathVariable Long id,
                                 @RequestParam(defaultValue = "100") int maxCandidates,
                                 @RequestParam(defaultValue = "25") int targetMatches) {
        SseEmitter emitter = new SseEmitter(1_800_000L); // 30 minutes, because Gmail limits how fast a first sync can go
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        emitter.onCompletion(() -> cancelled.set(true));
        emitter.onTimeout(() -> cancelled.set(true));
        emitter.onError(e -> cancelled.set(true));

        new Thread(() -> {
            try {
                labelSyncService.syncLabelWithProgress(id, maxCandidates, targetMatches, event -> {
                    if (cancelled.get()) return;
                    try {
                        emitter.send(SseEmitter.event().data(event));
                    } catch (Exception e) {
                        cancelled.set(true);
                    }
                }, cancelled::get);
                if (!cancelled.get()) {
                    emitter.complete();
                }
            } catch (Exception e) {
                if (!cancelled.get()) {
                    try {
                        emitter.send(SseEmitter.event().name("error").data(e.getMessage() != null ? e.getMessage() : "Sync failed"));
                        emitter.completeWithError(e);
                    } catch (Exception ignored) {}
                }
            }
        }, "sync-worker-" + id).start();
        return emitter;
    }

    @PostMapping("/{id}/reconcile")
    public LabelSyncService.ReconcileResult reconcileLabel(@PathVariable Long id) {
        return labelSyncService.reconcileLabelFromGmail(id);
    }

    @PostMapping("/{id}/clear")
    public int clearEmails(@PathVariable Long id) {
        return labelSyncService.clearEmails(id);
    }

    @DeleteMapping("/{id}/emails/{messageId}")
    public void untagEmail(@PathVariable Long id, @PathVariable String messageId) {
        labelSyncService.untagEmail(id, messageId);
    }

    @PostMapping("/{id}/apply-gmail")
    @Transactional(readOnly = true)
    public int applyToGmail(@PathVariable Long id) {
        SmartLabel label = smartLabelRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Label not found: " + id));
        List<String> ids = labeledEmailRepository.findBySmartLabelIdOrderByEmailDateDesc(id).stream()
                .map(e -> e.getId())
                .collect(Collectors.toList());
        gmailClient.batchAddLabel(ids, label.getGmailLabelName());
        return ids.size();
    }

    private SmartLabelDto toDto(SmartLabel l) {
        long count = labeledEmailRepository.countBySmartLabelId(l.getId());
        long ex = labelSyncService.getExampleCount(l.getId());
        long conf = labelSyncService.getConfirmedCount(l.getId());
        long totalPos = ex + conf;
        long unl = labelSyncService.getUnlabelCount(l.getId());
        return new SmartLabelDto(
                l.getId(),
                l.getSlug(),
                l.getName(),
                l.getGmailLabelName(),
                l.getIcon(),
                l.getPrompt(),
                l.getGmailQuery(),
                count,
                l.getModelVersion(),
                totalPos,
                ex,
                conf,
                unl,
                totalPos > 0,
                l.getCreatedAt()
        );
    }

    private String slugify(String input) {
        return Normalizer.normalize(input, Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .toLowerCase(Locale.ENGLISH)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
    }
}

