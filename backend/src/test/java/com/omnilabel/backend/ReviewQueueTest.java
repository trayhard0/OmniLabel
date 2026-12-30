package com.omnilabel.backend;

import com.omnilabel.backend.model.CachedEmail;
import com.omnilabel.backend.model.IgnoredEmail;
import com.omnilabel.backend.model.LabeledEmail;
import com.omnilabel.backend.model.SmartLabel;
import com.omnilabel.backend.repository.CachedEmailRepository;
import com.omnilabel.backend.repository.IgnoredEmailRepository;
import com.omnilabel.backend.repository.LabeledEmailRepository;
import com.omnilabel.backend.repository.SmartLabelRepository;
import com.omnilabel.backend.service.GmailClient;
import com.omnilabel.backend.service.LabelSyncService;
import com.omnilabel.backend.service.MlClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
class ReviewQueueTest {

    @Autowired private LabelSyncService labelSyncService;
    @Autowired private SmartLabelRepository smartLabelRepository;
    @Autowired private LabeledEmailRepository labeledEmailRepository;
    @Autowired private CachedEmailRepository cachedEmailRepository;
    @Autowired private IgnoredEmailRepository ignoredEmailRepository;

    @MockitoBean private GmailClient gmailClient;
    @MockitoBean private MlClient mlClient;

    @BeforeEach
    void cleanDb() {
        labeledEmailRepository.deleteAll();
        ignoredEmailRepository.deleteAll();
        cachedEmailRepository.deleteAll();
        smartLabelRepository.deleteAll();
    }

    private SmartLabel jobs;
    private final java.util.Map<String, Double> scores = new java.util.HashMap<>();

    private void labelWithScores() {
        jobs = smartLabelRepository.save(new SmartLabel("jobs", "Jobs", "Jobs", "briefcase", "Jobs", ""));
        labeled("seed", "seed@ex.com", "Seed", true);
        scores.clear();
        when(mlClient.classifyTrained(eq("label-" + jobs.getId()), anyList())).thenAnswer(c -> {
            List<MlClient.EmailBatchItem> items = c.getArgument(1);
            return new MlClient.TrainedClassifyResponse("jobs", 1, items.stream()
                    .map(e -> new MlClient.TrainedItemResult(e.id(), scores.get(e.id()) >= 0.45, scores.get(e.id()))).toList(),
                    items.size(), 0.45, 1.0);
        });
    }

    private void downloaded(String id, String sender, String subject, double score) {
        cachedEmailRepository.save(new CachedEmail(id, sender, subject, "Body", Instant.parse("2026-12-27T12:00:00Z")));
        scores.put(id, score);
    }

    private void labeled(String id, String sender, String subject, boolean confirmed) {
        Instant now = Instant.parse("2026-12-27T12:00:00Z");
        cachedEmailRepository.save(new CachedEmail(id, sender, subject, "Body", now));
        LabeledEmail e = new LabeledEmail(id, jobs, sender, subject, "Body", now, 1.0f, "test");
        e.setUserCorrected(confirmed);
        labeledEmailRepository.save(e);
    }

    private List<String> asked(String... skipped) {
        return labelSyncService.getReviewQueue(jobs.getId(), 5, Set.of(skipped)).items().stream()
                .map(LabelSyncService.ReviewQueueItem::id).toList();
    }

    @Test
    void asksOnlyAboutUnlabeledNearMissesClosestToTheCutoffFirst() {
        labelWithScores();
        labeled("already", "x@ex.com", "Labeled", false);
        downloaded("sure-yes", "a@ex.com", "A", 0.90);
        downloaded("near-1", "b@ex.com", "B", 0.30);
        downloaded("near-2", "c@ex.com", "C", 0.44);
        downloaded("sure-no", "d@ex.com", "D", 0.05);
        downloaded("rejected", "e@ex.com", "E", 0.40);
        downloaded("skipped", "f@ex.com", "F", 0.40);
        ignoredEmailRepository.save(new IgnoredEmail("rejected", jobs.getId()));

        assertEquals(List.of("near-2", "near-1"), asked("skipped"));
    }

    @Test
    void asksNothingWhenTheModelIsSure() {
        labelWithScores();
        downloaded("yes", "a@ex.com", "A", 0.90);
        downloaded("no", "b@ex.com", "B", 0.05);

        assertEquals(List.of(), asked());
    }

    @Test
    void asksAtMostFiveAndOncePerSender() {
        labelWithScores();
        for (int i = 0; i < 7; i++) downloaded("m" + i, "Name " + i + " <s" + i + "@ex.com>", "Subject", 0.40 - i * 0.01);
        downloaded("same-sender", "Other Name <S0@ex.com>", "Different subject", 0.44);

        assertEquals(List.of("same-sender", "m1", "m2", "m3", "m4"), asked());
    }

    @Test
    void doesNotAskAgainAboutAnotherCopyOfAnAnsweredEmail() {
        labelWithScores();
        labeled("receipt-1", "Shop <s@ex.com>", "Order #123 received", true);
        downloaded("receipt-2", "Shop <s@ex.com>", "Order #98765 received", 0.40);
        downloaded("notice-1", "News <n@ex.com>", "Week 1", 0.40);
        downloaded("notice-2", "News <n@ex.com>", "Week 2", 0.40);
        ignoredEmailRepository.save(new IgnoredEmail("notice-1", jobs.getId()));
        downloaded("shipped", "Shop <s@ex.com>", "Order #123 shipped", 0.35);

        assertEquals(List.of("shipped"), asked());
    }

    @Test
    void looksAtEveryDownloadedEmailNotJustRecentOnes() {
        labelWithScores();
        for (int i = 0; i < 150; i++) downloaded("new-" + i, "n@ex.com", "New " + (char) (i + 1000), 0.01);
        cachedEmailRepository.save(new CachedEmail("old", "o@ex.com", "Old", "Body", Instant.parse("2020-01-01T00:00:00Z")));
        scores.put("old", 0.40);

        assertEquals(List.of("old"), asked());
    }

    @Test
    void answerReviewItemHandlesYesNoAndRejectsInvalidDecision() {
        SmartLabel jobs = smartLabelRepository.save(new SmartLabel("jobs", "Jobs", "Jobs", "briefcase", "Jobs", ""));
        Instant now = Instant.parse("2026-12-27T12:00:00Z");
        cachedEmailRepository.save(new CachedEmail("m-yes", "hr@acme.com", "Interview", "Body", now));
        cachedEmailRepository.save(new CachedEmail("m-no", "promo@shop.com", "Sale", "Body", now));
        cachedEmailRepository.save(new CachedEmail("m-seed", "seed@acme.com", "Offer", "Body", now));
        LabeledEmail seed = new LabeledEmail("m-seed", jobs, "seed@acme.com", "Offer", "Body", now, 1.0f, "user-example");
        seed.setExample(true);
        seed.setUserCorrected(true);
        labeledEmailRepository.save(seed);

        // Pre-tag m-no so "no" verifies DB + Gmail removal
        labeledEmailRepository.save(new LabeledEmail("m-no", jobs, "promo@shop.com", "Sale", "Body", now, 0.50f, "label-lr"));

        when(mlClient.trainLabel(eq("label-" + jobs.getId()), anyList(), anyList(), anyList(), anyList(), anyInt()))
                .thenReturn(new MlClient.TrainLabelResponse("jobs", 2, true, 2, 1, 10.0));

        assertThrows(ResponseStatusException.class, () -> labelSyncService.answerReviewItem(jobs.getId(), "m-yes", "maybe"));

        labelSyncService.answerReviewItem(jobs.getId(), "m-yes", "yes");
        assertTrue(labeledEmailRepository.findByIdAndSmartLabelId("m-yes", jobs.getId()).map(LabeledEmail::isUserCorrected).orElse(false));

        labelSyncService.answerReviewItem(jobs.getId(), "m-no", "no");
        assertTrue(ignoredEmailRepository.existsByEmailIdAndSmartLabelId("m-no", jobs.getId()));
        assertTrue(labeledEmailRepository.findByIdAndSmartLabelId("m-no", jobs.getId()).isEmpty());
        verify(gmailClient).removeLabel("m-no", "Jobs");
    }
}
