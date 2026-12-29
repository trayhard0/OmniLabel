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
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
class CleanerNegativesTest {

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
    @SuppressWarnings("unchecked")
    void retrainLabelSendsStructuredExplicitSampledAndOtherLabelExamples() {
        SmartLabel jobs = smartLabelRepository.save(new SmartLabel("jobs", "Jobs", "Jobs", "briefcase", "Jobs", ""));
        SmartLabel school = smartLabelRepository.save(new SmartLabel("school", "School", "School", "school", "School", ""));

        Instant now = Instant.parse("2026-12-27T12:00:00Z");
        // Seed 230 cached emails
        for (int i = 0; i < 230; i++) {
            cachedEmailRepository.save(new CachedEmail("c-" + i, "s" + i + "@ex.com", "Sub " + i, "Body " + i, now));
        }

        // Positive for jobs
        LabeledEmail posJob = new LabeledEmail("c-0", jobs, "hr@acme.com", "Interview", "Body", now, 1.0f, "user-example");
        posJob.setExample(true);
        posJob.setUserCorrected(true);
        labeledEmailRepository.save(posJob);

        // Explicit rejection for jobs (must go ONLY in explicitNegatives)
        ignoredEmailRepository.save(new IgnoredEmail("c-1", jobs.getId()));

        // Seed example for school (must go in otherLabelExamples)
        LabeledEmail exSchool = new LabeledEmail("c-2", school, "prof@njit.edu", "Syllabus", "Course", now, 1.0f, "user-example");
        exSchool.setExample(true);
        exSchool.setUserCorrected(true);
        labeledEmailRepository.save(exSchool);

        // Unverified auto-tagged email for school (must NOT go in otherLabelExamples)
        LabeledEmail unvSchool = new LabeledEmail("c-3", school, "auto@njit.edu", "Auto", "Auto", now, 0.6f, "label-lr");
        labeledEmailRepository.save(unvSchool);

        when(mlClient.trainLabel(eq("label-" + jobs.getId()), anyList(), anyList(), anyList(), anyList(), eq(1)))
                .thenReturn(new MlClient.TrainLabelResponse("jobs", 1, true, 1, 180, 12.0, 1, 178, 22, 1, 0));

        assertTrue(labelSyncService.retrainLabel(jobs.getId()));

        ArgumentCaptor<List<MlClient.EmailBatchItem>> posCap = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<MlClient.EmailBatchItem>> expCap = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<MlClient.EmailBatchItem>> smpCap = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<MlClient.EmailBatchItem>> othCap = ArgumentCaptor.forClass(List.class);

        verify(mlClient).trainLabel(
                eq("label-" + jobs.getId()),
                posCap.capture(),
                expCap.capture(),
                smpCap.capture(),
                othCap.capture(),
                eq(1)
        );

        assertEquals(List.of("c-0"), posCap.getValue().stream().map(MlClient.EmailBatchItem::id).toList());
        assertEquals(List.of("c-1"), expCap.getValue().stream().map(MlClient.EmailBatchItem::id).toList());
        assertEquals(200, smpCap.getValue().size());
        Set<String> smpIds = smpCap.getValue().stream().map(MlClient.EmailBatchItem::id).collect(Collectors.toSet());
        assertFalse(smpIds.contains("c-0"));
        assertFalse(smpIds.contains("c-1"));
        assertEquals(List.of("c-2"), othCap.getValue().stream().map(MlClient.EmailBatchItem::id).toList());
    }
}
