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

    @Test
    void getReviewQueueReturnsThreeBorderlinePlusTwoTopExcludingVerifiedIgnoredAndSkipped() {
        SmartLabel jobs = smartLabelRepository.save(new SmartLabel("jobs", "Jobs", "Jobs", "briefcase", "Jobs", ""));
        Instant now = Instant.parse("2026-12-27T12:00:00Z");

        for (String id : List.of("v1", "ig1", "sk1", "b1", "b2", "b3", "t1", "t2", "low1")) {
            cachedEmailRepository.save(new CachedEmail(id, id + "@ex.com", "Sub " + id, "Body " + id, now));
        }

        LabeledEmail verified = new LabeledEmail("v1", jobs, "v1@ex.com", "Seed", "Body", now, 1.0f, "user-example");
        verified.setExample(true);
        verified.setUserCorrected(true);
        labeledEmailRepository.save(verified);
        ignoredEmailRepository.save(new IgnoredEmail("ig1", jobs.getId()));

        when(mlClient.classifyTrained(eq("label-" + jobs.getId()), anyList())).thenReturn(new MlClient.TrainedClassifyResponse(
                "jobs", 1,
                List.of(
                        new MlClient.TrainedItemResult("b1", true, 0.46),
                        new MlClient.TrainedItemResult("b2", false, 0.44),
                        new MlClient.TrainedItemResult("b3", true, 0.48),
                        new MlClient.TrainedItemResult("t1", true, 0.96),
                        new MlClient.TrainedItemResult("t2", true, 0.91),
                        new MlClient.TrainedItemResult("low1", false, 0.12)
                ),
                6, 0.45, 5.0
        ));

        LabelSyncService.ReviewQueueResponse resp = labelSyncService.getReviewQueue(jobs.getId(), 5, Set.of("sk1"));
        assertEquals(5, resp.items().size());
        assertEquals(0.45, resp.threshold(), 1e-6);

        List<String> ids = resp.items().stream().map(LabelSyncService.ReviewQueueItem::id).toList();
        assertEquals(List.of("b1", "b2", "b3", "t1", "t2"), ids);
        assertEquals(3, resp.items().stream().filter(i -> "borderline".equals(i.bucket())).count());
        assertEquals(2, resp.items().stream().filter(i -> "top".equals(i.bucket())).count());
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
