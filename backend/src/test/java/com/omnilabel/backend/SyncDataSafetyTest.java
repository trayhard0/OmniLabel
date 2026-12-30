package com.omnilabel.backend;

import com.omnilabel.backend.dto.SyncProgressEvent;
import com.omnilabel.backend.model.CachedEmail;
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
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Failures in Gmail or the ML service must never delete saved emails or invent user feedback. */
@SpringBootTest
class SyncDataSafetyTest {

    @Autowired private LabelSyncService service;
    @Autowired private GmailClient gmailClient;
    @Autowired private SmartLabelRepository labelRepo;
    @Autowired private LabeledEmailRepository labeledRepo;
    @Autowired private CachedEmailRepository cachedRepo;
    @Autowired private IgnoredEmailRepository ignoredRepo;
    @MockitoBean private MlClient ml;

    private FakeGmail gmail;
    private SmartLabel jobs;

    @BeforeEach
    void setUp() {
        labeledRepo.deleteAll();
        ignoredRepo.deleteAll();
        cachedRepo.deleteAll();
        labelRepo.deleteAll();
        gmail = new FakeGmail();
        gmailClient.clearCache();
        ReflectionTestUtils.setField(gmailClient, "gmail", gmail.client());
        jobs = labelRepo.save(new SmartLabel("jobs", "Jobs", "Jobs", "briefcase", "Jobs", ""));

        when(ml.trainLabel(anyString(), anyList(), anyList(), anyList(), anyList(), anyInt()))
                .thenAnswer(c -> new MlClient.TrainLabelResponse(c.getArgument(0), c.getArgument(5), true, 1, 1, 1.0));
        when(ml.classifyTrained(anyString(), anyList())).thenAnswer(c -> {
            List<MlClient.EmailBatchItem> items = c.getArgument(1);
            return new MlClient.TrainedClassifyResponse(c.getArgument(0), 1, items.stream()
                    .map(i -> new MlClient.TrainedItemResult(i.id(), i.id().startsWith("match"), 0.9)).toList(),
                    items.size(), 0.45, 1.0);
        });
    }

    private LabeledEmail stored(String id, boolean example) {
        Instant now = Instant.parse("2026-12-27T12:00:00Z");
        cachedRepo.save(new CachedEmail(id, "hr@example.com", "Subject " + id, "Body", now));
        LabeledEmail e = new LabeledEmail(id, jobs, "hr@example.com", "Subject " + id, "Body", now, 1f, "test");
        e.setExample(example);
        e.setUserCorrected(example);
        return e;
    }

    /** A row whose Gmail label was confirmed earlier: the state left by a normal sync. */
    private void storedAndTagged(String id, boolean example) {
        LabeledEmail e = stored(id, example);
        if (org.springframework.beans.BeanUtils.getPropertyDescriptor(LabeledEmail.class, "gmailTagged") != null) {
            ReflectionTestUtils.setField(e, "gmailTagged", true);
        }
        labeledRepo.save(e);
        gmail.labels.put("Jobs", "L-Jobs");
        gmail.addMessage(id, "INBOX", "L-Jobs");
    }

    private SyncProgressEvent syncAndGetFinalEvent() {
        List<SyncProgressEvent> events = new ArrayList<>();
        service.syncLabelWithProgress(jobs.getId(), 100, 25, events::add);
        return events.get(events.size() - 1);
    }

    @Test
    void reconcileWhileOfflineKeepsEverySavedEmail() {
        storedAndTagged("match-1", true);
        storedAndTagged("match-2", false);
        gmail.offline = true;
        gmailClient.clearCache();

        try {
            service.reconcileLabelFromGmail(jobs.getId());
        } catch (Exception expected) {
            // Reporting the outage is fine. Losing data is not.
        }

        assertEquals(2, labeledRepo.countBySmartLabelId(jobs.getId()));
        assertEquals(0, ignoredRepo.count());
    }

    @Test
    void reconcileKeepsAnEmailWhoseStatusCannotBeRead() {
        storedAndTagged("match-1", true);
        gmail.messages.get("match-1").remove("L-Jobs");
        gmail.unreadable.add("match-1");

        service.reconcileLabelFromGmail(jobs.getId());

        assertEquals(1, labeledRepo.countBySmartLabelId(jobs.getId()));
        assertEquals(0, ignoredRepo.count());
    }

    @Test
    void reconcileStillRecordsRealUnlabelsAndDropsDeletedEmails() {
        storedAndTagged("match-unlabeled", false);
        storedAndTagged("match-archived", false);
        storedAndTagged("match-deleted", false);
        storedAndTagged("match-kept", false);
        gmail.messages.get("match-unlabeled").remove("L-Jobs");
        gmail.messages.get("match-archived").clear(); // archived, read, unlabeled: no labels at all
        gmail.messages.remove("match-deleted");

        service.reconcileLabelFromGmail(jobs.getId());

        assertTrue(ignoredRepo.existsByEmailIdAndSmartLabelId("match-unlabeled", jobs.getId()));
        assertTrue(ignoredRepo.existsByEmailIdAndSmartLabelId("match-archived", jobs.getId()));
        assertFalse(ignoredRepo.existsByEmailIdAndSmartLabelId("match-deleted", jobs.getId()));
        assertEquals(List.of("match-kept"), labeledRepo.findBySmartLabelIdOrderByEmailDateDesc(jobs.getId())
                .stream().map(LabeledEmail::getId).toList());
    }

    @Test
    void failedGmailTagIsRetriedAndNeverBecomesARejection() {
        storedAndTagged("match-seed", true);
        gmail.addMessage("match-new", "INBOX");
        gmail.rejectTagging = true;
        syncAndGetFinalEvent();
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
                .until(() -> labeledRepo.existsByIdAndSmartLabelId("match-new", jobs.getId()));

        gmail.rejectTagging = false;
        syncAndGetFinalEvent();

        assertEquals(0, ignoredRepo.count(), "a failed tag is not user feedback");
        await().atMost(Duration.ofSeconds(5)).until(() -> gmail.hasLabel("match-new", "Jobs"));
        assertTrue(labeledRepo.existsByIdAndSmartLabelId("match-new", jobs.getId()));
    }

    @Test
    void unlabelInGmailAfterASuccessfulSyncIsStillLearned() {
        storedAndTagged("match-seed", true);
        gmail.addMessage("match-new", "INBOX");
        syncAndGetFinalEvent();
        await().atMost(Duration.ofSeconds(5)).until(() -> gmail.hasLabel("match-new", "Jobs"));
        await().pollDelay(Duration.ofMillis(300)).until(() -> true);

        gmail.messages.get("match-new").remove("L-Jobs");
        syncAndGetFinalEvent();

        assertTrue(ignoredRepo.existsByEmailIdAndSmartLabelId("match-new", jobs.getId()));
        assertFalse(labeledRepo.existsByIdAndSmartLabelId("match-new", jobs.getId()));
    }

    @Test
    void deletingTheWholeLabelInGmailDoesNotRejectItsEmails() {
        storedAndTagged("match-1", true);
        storedAndTagged("match-2", false);
        gmail.labels.clear();
        gmail.messages.values().forEach(set -> set.remove("L-Jobs"));
        gmailClient.clearCache();

        service.reconcileLabelFromGmail(jobs.getId());
        syncAndGetFinalEvent();

        assertEquals(0, ignoredRepo.count());
        assertEquals(2, labeledRepo.countBySmartLabelId(jobs.getId()));
    }

    @Test
    void failedRetagAfterLabelDeletionDoesNotRejectItsEmails() {
        storedAndTagged("match-1", true);
        storedAndTagged("match-2", false);
        gmail.labels.clear();
        gmail.messages.values().forEach(set -> set.remove("L-Jobs"));
        gmail.rejectTagging = true;

        syncAndGetFinalEvent();
        syncAndGetFinalEvent();

        assertEquals(0, ignoredRepo.count());
        assertEquals(2, labeledRepo.countBySmartLabelId(jobs.getId()));
    }

    @Test
    void syncReportsEmailsTheMlServiceCouldNotCheck() {
        storedAndTagged("match-seed", true);
        for (int i = 0; i < 20; i++) gmail.addMessage("match-" + i, "INBOX");
        doThrow(new IllegalStateException("connection refused")).when(ml).classifyTrained(anyString(), anyList());

        SyncProgressEvent last = syncAndGetFinalEvent();

        assertEquals("complete", last.type());
        assertTrue(last.message().contains("20 emails could not be checked"), last.message());
        assertEquals(1, labeledRepo.countBySmartLabelId(jobs.getId()));
    }

    @Test
    void syncReportsEmailsGmailFailedToReturn() {
        storedAndTagged("match-seed", true);
        gmail.addMessage("match-broken", "INBOX");
        gmail.unreadable.add("match-broken");

        assertTrue(syncAndGetFinalEvent().message().contains("1 email could not be checked"));
    }

    @Test
    void untrainableLabelNeverFallsBackToGuessing() {
        storedAndTagged("match-seed", true);
        gmail.addMessage("match-new", "INBOX");
        doThrow(new MlClient.LabelNotTrainedException("jobs")).when(ml).classifyTrained(anyString(), anyList());
        doReturn(new MlClient.TrainLabelResponse("jobs", 9, false, 1, 1, 1.0))
                .when(ml).trainLabel(anyString(), anyList(), anyList(), anyList(), anyList(), anyInt());

        syncAndGetFinalEvent();

        verify(ml, never()).classifyBatchWithTiming(any(), any(), any());
    }

    @Test
    void retrainingAfterClearUsesANewerVersion() {
        storedAndTagged("match-1", true);
        cachedRepo.save(new CachedEmail("other", "x@example.com", "Other", "Body", Instant.now()));
        service.retrainLabel(jobs.getId());
        service.retrainLabel(jobs.getId());

        service.clearEmails(jobs.getId());
        service.addSeedExamples(jobs.getId(), List.of("match-1"));

        assertEquals(List.of(1, 2, 3), trainedVersions());
    }

    @Test
    void recreatedLabelDoesNotShareAModelWithTheDeletedOne() {
        storedAndTagged("match-1", true);
        cachedRepo.save(new CachedEmail("other", "x@example.com", "Other", "Body", Instant.now()));
        service.retrainLabel(jobs.getId());
        labeledRepo.deleteAll();
        labelRepo.deleteAll();

        jobs = labelRepo.save(new SmartLabel("jobs", "Jobs", "Jobs", "briefcase", "Jobs", ""));
        service.addSeedExamples(jobs.getId(), List.of("match-1"));

        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(ml, times(2)).trainLabel(keys.capture(), anyList(), anyList(), anyList(), anyList(), anyInt());
        assertNotEquals(keys.getAllValues().get(0), keys.getAllValues().get(1));
    }

    private List<Integer> trainedVersions() {
        ArgumentCaptor<Integer> versions = ArgumentCaptor.forClass(Integer.class);
        verify(ml, atLeastOnce()).trainLabel(anyString(), anyList(), anyList(), anyList(), anyList(), versions.capture());
        return versions.getAllValues();
    }

    @Test
    void aRateLimitedSyncSlowsDownAndMissesNothing() {
        storedAndTagged("match-seed", true);
        for (int i = 0; i < 12; i++) gmail.addMessage("match-" + i, "INBOX");
        gmail.rateLimitedReads.set(4);

        SyncProgressEvent done = syncAndGetFinalEvent();

        assertEquals(0, done.failedCount());
        assertEquals(13, labeledRepo.countBySmartLabelId(jobs.getId()));
    }

    @Test
    void cancellingASyncStopsDownloading() {
        storedAndTagged("match-seed", true);
        for (int i = 0; i < 90; i++) gmail.addMessage("match-" + i, "INBOX");
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();

        service.syncLabelWithProgress(jobs.getId(), 100, 25, e -> {
            if ("progress".equals(e.type())) cancelled.set(true);
        }, cancelled::get);

        assertTrue(gmail.reads.get() < 80, "read " + gmail.reads.get());
    }

    /** The user labels a message inside Gmail. */
    private void labelInGmail(String id) {
        gmail.messages.computeIfAbsent(id, k -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add("L-Jobs");
    }

    private boolean isConfirmed(String id) {
        return labeledRepo.findByIdAndSmartLabelId(id, jobs.getId()).map(LabeledEmail::isUserCorrected).orElse(false);
    }

    @Test
    void anEmailTheUserLabelsInGmailBecomesAnExample() throws Exception {
        storedAndTagged("seed", true);
        assertFalse(service.learnFromGmail(jobs));

        labelInGmail("by-hand");

        assertTrue(service.learnFromGmail(jobs), "the caller has to retrain");
        assertTrue(isConfirmed("by-hand"));
        assertTrue(cachedRepo.existsById("by-hand"));
        assertFalse(service.learnFromGmail(jobs), "learned once, not on every check");
    }

    @Test
    void labelsAlreadyInGmailAtTheFirstCheckAreNotTakenAsFeedback() throws Exception {
        storedAndTagged("seed", true);
        labelInGmail("left-over");

        assertFalse(service.learnFromGmail(jobs));
        assertFalse(service.learnFromGmail(jobs));

        assertEquals(1, labeledRepo.countBySmartLabelId(jobs.getId()));
    }

    @Test
    void aRemovalGmailRefusedIsNotReadAsTheUserAddingTheLabel() throws Exception {
        storedAndTagged("match-seed", true);
        service.learnFromGmail(jobs);
        gmail.addMessage("match-new", "INBOX");
        syncAndGetFinalEvent();
        await().atMost(Duration.ofSeconds(5)).until(() -> gmail.hasLabel("match-new", "Jobs"));
        await().pollDelay(Duration.ofMillis(300)).until(() -> true);

        gmail.rejectTagging = true;
        service.untagEmail(jobs.getId(), "match-new");
        assertTrue(gmail.hasLabel("match-new", "Jobs"), "Gmail still has it");

        assertFalse(service.learnFromGmail(jobs));
        assertTrue(ignoredRepo.existsByEmailIdAndSmartLabelId("match-new", jobs.getId()));
    }

    @Test
    void relabelingInGmailTakesBackAnEarlierRemoval() throws Exception {
        storedAndTagged("seed", true);
        storedAndTagged("email", false);
        service.learnFromGmail(jobs);
        gmail.messages.get("email").remove("L-Jobs");
        service.learnFromGmail(jobs);
        assertTrue(ignoredRepo.existsByEmailIdAndSmartLabelId("email", jobs.getId()));

        labelInGmail("email");
        service.learnFromGmail(jobs);

        assertTrue(isConfirmed("email"));
        assertEquals(0, ignoredRepo.count());
    }

    @Test
    void anUnreadableEmailLabeledInGmailIsTriedAgain() throws Exception {
        storedAndTagged("seed", true);
        service.learnFromGmail(jobs);
        labelInGmail("by-hand");
        gmail.unreadable.add("by-hand");
        assertFalse(service.learnFromGmail(jobs));

        gmail.unreadable.clear();
        assertTrue(service.learnFromGmail(jobs));
        assertTrue(isConfirmed("by-hand"));
    }

    @Test
    void importingFromGmailLearnsAndRetrainsAndKeepsLearningAfterwards() throws Exception {
        storedAndTagged("seed", true);
        cachedRepo.save(new CachedEmail("other", "x@example.com", "Other", "Body", Instant.now()));
        service.reconcileLabelFromGmail(jobs.getId());
        labelInGmail("first");

        assertEquals(1, service.reconcileLabelFromGmail(jobs.getId()).addedFromGmail());
        assertTrue(isConfirmed("first"));
        verify(ml).trainLabel(anyString(), anyList(), anyList(), anyList(), anyList(), anyInt());

        labelInGmail("second");
        assertTrue(service.learnFromGmail(jobs), "saving the label must not forget what Gmail held");
        assertTrue(isConfirmed("second"));
    }

    @Test
    void aRecreatedGmailLabelIsNotReadAsTheUserAddingEveryEmail() throws Exception {
        storedAndTagged("seed", true);
        storedAndTagged("guess", false);
        service.learnFromGmail(jobs);
        gmail.labels.clear();
        gmail.messages.values().forEach(set -> set.remove("L-Jobs"));
        gmailClient.clearCache();

        service.learnFromGmail(jobs);
        service.learnFromGmail(jobs);

        assertFalse(isConfirmed("guess"));
        assertEquals(0, ignoredRepo.count());
    }
}
