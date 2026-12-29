package com.omnilabel.backend;

import com.omnilabel.backend.dto.EmailDto;
import com.omnilabel.backend.model.CachedEmail;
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

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
class PickerEmailsTest {

    @Autowired
    private LabelSyncService labelSyncService;

    @Autowired
    private CachedEmailRepository cachedEmailRepository;

    @Autowired
    private SmartLabelRepository smartLabelRepository;

    @Autowired
    private LabeledEmailRepository labeledEmailRepository;

    @Autowired
    private IgnoredEmailRepository ignoredEmailRepository;

    @MockitoBean
    private GmailClient gmailClient;

    @MockitoBean
    private MlClient mlClient;

    @BeforeEach
    void cleanDb() {
        labeledEmailRepository.deleteAll();
        ignoredEmailRepository.deleteAll();
        cachedEmailRepository.deleteAll();
    }

    @Test
    void fetchPickerEmailsReturnsLiveSortedNewestFirstAndCachesThem() throws Exception {
        // Seed an old cached school email that must NOT crowd out live results
        cachedEmailRepository.save(new CachedEmail(
                "old-school-1", "prof@njit.edu", "Syllabus", "Old school mail", Instant.parse("2025-01-01T00:00:00Z")
        ));

        long olderMs = Instant.parse("2026-12-20T10:00:00Z").toEpochMilli();
        long newerMs = Instant.parse("2026-12-27T14:00:00Z").toEpochMilli();
        when(gmailClient.fetchPickerEmails(eq(50), eq("from:workday job applications"), any()))
                .thenReturn(List.of(
                        new EmailDto("live-older", "jobs@workday.com", "Application received", "Thanks", "", olderMs, false),
                        new EmailDto("live-newer", "talent@workday.com", "Interview invite", "Let's chat", "", newerMs, false)
                ));

        LabelSyncService.PickerEmailsResponse resp = labelSyncService.fetchPickerEmails("  from:workday job applications  ", 50);

        verify(gmailClient).fetchPickerEmails(eq(50), eq("from:workday job applications"), any());
        assertEquals("gmail-live", resp.source());
        assertNull(resp.warning());
        assertEquals(2, resp.count());
        assertEquals("live-newer", resp.emails().get(0).getId());
        assertEquals("live-older", resp.emails().get(1).getId());
        assertEquals(Instant.ofEpochMilli(newerMs), resp.emails().get(0).getEmailDate());
        assertTrue(cachedEmailRepository.existsById("live-newer"));
        assertTrue(cachedEmailRepository.existsById("live-older"));
    }

    @Test
    void fetchPickerEmailsFallsBackToSortedCacheWhenGmailFails() throws Exception {
        cachedEmailRepository.save(new CachedEmail(
                "cached-old", "hr@acme.com", "Job Application Update", "Old update", Instant.parse("2026-01-01T00:00:00Z")
        ));
        cachedEmailRepository.save(new CachedEmail(
                "cached-new", "recruiter@acme.com", "Job Application Confirmation", "New confirmation", Instant.parse("2026-12-26T00:00:00Z")
        ));
        cachedEmailRepository.save(new CachedEmail(
                "cached-school", "prof@njit.edu", "Homework 1", "School", Instant.parse("2026-12-27T00:00:00Z")
        ));

        when(gmailClient.fetchPickerEmails(anyInt(), anyString(), any()))
                .thenThrow(new RuntimeException("Gmail rate limit"));

        LabelSyncService.PickerEmailsResponse resp = labelSyncService.fetchPickerEmails("subject:application", 20);

        assertEquals("cache-fallback", resp.source());
        assertNotNull(resp.warning());
        assertTrue(resp.warning().toLowerCase().contains("fallback"));
        assertEquals(2, resp.count());
        assertEquals("cached-new", resp.emails().get(0).getId());
        assertEquals("cached-old", resp.emails().get(1).getId());
    }
}
