package com.omnilabel.backend;

import com.omnilabel.backend.controller.AutoSyncController;
import com.omnilabel.backend.model.*;
import com.omnilabel.backend.repository.*;
import com.omnilabel.backend.service.AutoSyncService;
import com.omnilabel.backend.service.GmailClient;
import com.omnilabel.backend.service.MlClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Automatic sync runs with nobody watching, so it must never skip mail, undo choices or ask to sign in. */
@SpringBootTest
class AutoSyncTest {

    @Autowired private AutoSyncService autoSync;
    @Autowired private AutoSyncController controller;
    @Autowired private GmailClient gmailClient;
    @Autowired private AutoSyncStateRepository stateRepo;
    @Autowired private SmartLabelRepository labelRepo;
    @Autowired private LabeledEmailRepository labeledRepo;
    @Autowired private CachedEmailRepository cachedRepo;
    @Autowired private IgnoredEmailRepository ignoredRepo;
    @MockitoBean private MlClient ml;

    private FakeGmail gmail;
    private SmartLabel jobs;
    private SmartLabel school;
    private Instant start;
    /** Label keys the pretend ML service has a model for. */
    private final Set<String> trained = new HashSet<>();
    private boolean mlDown = false;

    @BeforeEach
    void setUp() {
        autoSync.setEnabled(false);
        autoSync.setSchedule(10, null);
        labeledRepo.deleteAll();
        ignoredRepo.deleteAll();
        cachedRepo.deleteAll();
        labelRepo.deleteAll();
        gmail = new FakeGmail();
        gmailClient.clearCache();
        ReflectionTestUtils.setField(gmailClient, "gmail", gmail.client());
        jobs = trainedLabel("Jobs");
        school = trainedLabel("School");

        trained.clear();
        trained.addAll(List.of(key(jobs), key(school)));
        when(ml.trainLabel(anyString(), anyList(), anyList(), anyList(), anyList(), anyInt())).thenAnswer(c -> {
            trained.add(c.getArgument(0));
            return new MlClient.TrainLabelResponse(c.getArgument(0), c.getArgument(5), true, 1, 1, 1.0);
        });
        // An email matches a label when its ID contains the label's name
        doAnswer(c -> {
            if (mlDown) throw new IllegalStateException("connection refused");
            List<String> keys = c.getArgument(0);
            List<MlClient.EmailBatchItem> items = c.getArgument(1);
            Map<String, List<MlClient.TrainedItemResult>> out = new HashMap<>();
            for (SmartLabel l : List.of(jobs, school)) {
                if (keys.contains(key(l)) && trained.contains(key(l))) {
                    out.put(key(l), items.stream().map(i -> new MlClient.TrainedItemResult(i.id(),
                            i.id().contains(l.getName().toLowerCase()), 0.9)).toList());
                }
            }
            return new MlClient.MultiLabelClassifyResponse(out,
                    keys.stream().filter(k -> !trained.contains(k)).toList(), items.size(), 0.45, 1.0);
        }).when(ml).classifyTrainedBatch(anyList(), anyList());
        start = Instant.now();
    }

    private static String key(SmartLabel label) {
        return "label-" + label.getId();
    }

    private SmartLabel trainedLabel(String name) {
        SmartLabel label = labelRepo.save(new SmartLabel(name.toLowerCase(), name, name, "tag", name, ""));
        String id = "seed-" + name;
        cachedRepo.save(new CachedEmail(id, "a@example.com", "s", "b", Instant.EPOCH));
        LabeledEmail seed = new LabeledEmail(id, label, "a@example.com", "s", "b", Instant.EPOCH, 1f, "test");
        seed.setExample(true);
        seed.setGmailTagged(true);
        labeledRepo.save(seed);
        gmail.labels.put(name, "L-" + name);
        gmail.addMessage(id, "INBOX", "L-" + name);
        return label;
    }

    private void arrive(String id, Instant when, String... labels) {
        gmail.addMessage(id, labels.length == 0 ? new String[]{"INBOX"} : labels);
        gmail.received.put(id, when);
    }

    private void runAt(Instant now) {
        ReflectionTestUtils.invokeMethod(autoSync, "runIfDue", now);
    }

    private boolean stored(String id, SmartLabel label) {
        return labeledRepo.existsByIdAndSmartLabelId(id, label.getId());
    }

    private Instant syncedThrough() {
        return stateRepo.findById(AutoSyncState.ID).orElseThrow().getSyncedThrough();
    }

    private Instant minutes(long n) {
        return start.plus(Duration.ofMinutes(n));
    }

    @Test
    void doesNothingUntilTurnedOn() {
        arrive("jobs-1", start);

        runAt(minutes(1));

        assertFalse(stored("jobs-1", jobs));
        assertEquals("off", autoSync.snapshot().status());
    }

    @Test
    void labelsNewMailForEveryLabelButNotOldOrSentMail() {
        arrive("jobs-old", start.minus(Duration.ofDays(2)));
        autoSync.setEnabled(true);
        arrive("jobs-and-school", minutes(1));
        arrive("other", minutes(1));
        arrive("jobs-sent", minutes(1), "SENT");

        runAt(minutes(2));

        assertTrue(gmail.hasLabel("jobs-and-school", "Jobs"));
        assertTrue(gmail.hasLabel("jobs-and-school", "School"));
        for (String id : List.of("jobs-old", "other", "jobs-sent")) {
            assertFalse(gmail.hasLabel(id, "Jobs"), id);
        }
        assertEquals("ok", autoSync.snapshot().status());
    }

    @Test
    void catchesUpOnEverythingAfterTheComputerWasOff() {
        autoSync.setEnabled(true);
        runAt(minutes(1));
        gmail.pageSize = 7;
        for (int i = 0; i < 60; i++) arrive("jobs-" + i, minutes(60 + i * 60));

        runAt(minutes(60 * 24 * 7));

        for (int i = 0; i < 60; i++) assertTrue(gmail.hasLabel("jobs-" + i, "Jobs"), "jobs-" + i);
        assertEquals(minutes(60 * 24 * 7).truncatedTo(java.time.temporal.ChronoUnit.MILLIS),
                syncedThrough().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
    }

    @Test
    void waitsTenMinutesBetweenChecks() {
        autoSync.setEnabled(true);
        runAt(minutes(1));
        arrive("jobs-1", minutes(2));

        runAt(minutes(5));
        assertFalse(stored("jobs-1", jobs));
        runAt(minutes(11));
        assertTrue(stored("jobs-1", jobs));
    }

    @Test
    void usesTheIntervalTheUserChose() {
        autoSync.setSchedule(240, null);
        autoSync.setEnabled(true);
        runAt(minutes(1));
        arrive("jobs-1", minutes(2));

        runAt(minutes(239));
        assertFalse(stored("jobs-1", jobs));
        runAt(minutes(241));
        assertTrue(stored("jobs-1", jobs));
    }

    /** A local time on a day after the test started, away from any midnight or clock change. */
    private Instant onDay(int day, String time) {
        return LocalDate.now().plusDays(day).atTime(LocalTime.parse(time)).atZone(ZoneId.systemDefault()).toInstant();
    }

    @Test
    void checksOnceADayAtTheChosenTime() {
        autoSync.setSchedule(10, LocalTime.of(8, 50));
        autoSync.setEnabled(true);
        runAt(onDay(1, "12:00")); // the first check, right after turning it on
        assertEquals(onDay(2, "08:50"), autoSync.snapshot().nextCheckAt());
        arrive("jobs-1", onDay(1, "13:00"));

        runAt(onDay(2, "08:49"));
        assertFalse(stored("jobs-1", jobs));
        runAt(onDay(2, "08:50"));
        assertTrue(stored("jobs-1", jobs));

        arrive("jobs-2", onDay(2, "08:55"));
        runAt(onDay(2, "20:00"));
        assertFalse(stored("jobs-2", jobs), "only once a day");
        runAt(onDay(3, "08:50"));
        assertTrue(stored("jobs-2", jobs));
    }

    @Test
    void aDailyCheckMissedWhileOffRunsAsSoonAsTheComputerIsBack() {
        autoSync.setSchedule(10, LocalTime.of(8, 50));
        autoSync.setEnabled(true);
        runAt(onDay(1, "08:50"));
        arrive("jobs-1", onDay(1, "15:00"));

        runAt(onDay(4, "07:00"));
        assertTrue(stored("jobs-1", jobs), "days 2 and 3 were missed");
        assertEquals(onDay(4, "08:50"), autoSync.snapshot().nextCheckAt());
    }

    @Test
    void aFailedDailyCheckIsRetriedTheSameMorning() {
        autoSync.setSchedule(10, LocalTime.of(8, 50));
        autoSync.setEnabled(true);
        runAt(onDay(1, "08:50"));
        arrive("jobs-1", onDay(1, "15:00"));
        gmail.offline = true;
        runAt(onDay(2, "08:50"));
        gmail.offline = false;

        runAt(onDay(2, "08:51"));

        assertTrue(stored("jobs-1", jobs));
        assertEquals(onDay(3, "08:50"), autoSync.snapshot().nextCheckAt());
    }

    @Test
    void changingTheScheduleSkipsNoMail() {
        autoSync.setEnabled(true);
        runAt(onDay(1, "12:00"));
        arrive("jobs-1", onDay(1, "12:05"));

        autoSync.setSchedule(10, LocalTime.of(8, 50));
        runAt(onDay(1, "12:30"));
        assertFalse(stored("jobs-1", jobs));
        runAt(onDay(2, "08:50"));

        assertTrue(stored("jobs-1", jobs));
    }

    @Test
    void theScheduleIsKeptWhenOnlyTurningItOffAndOn() {
        controller.set(new AutoSyncController.Update(false, 240, null));
        assertEquals(240, controller.set(new AutoSyncController.Update(false, null, null)).intervalMinutes());
        assertEquals("08:50", controller.set(new AutoSyncController.Update(false, null, LocalTime.of(8, 50))).dailyAt());
        assertNull(controller.set(new AutoSyncController.Update(false, 60, null)).dailyAt());
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> controller.set(new AutoSyncController.Update(false, 1, null)));
    }

    @Test
    void anOfflineRunIsRetriedAndLosesNothing() {
        autoSync.setEnabled(true);
        Instant before = syncedThrough();
        arrive("jobs-1", minutes(1));
        gmail.offline = true;

        runAt(minutes(60 * 5));
        assertEquals(before, syncedThrough());
        assertEquals("retrying", autoSync.snapshot().status());
        assertTrue(autoSync.snapshot().message().contains("Could not reach Gmail"));

        gmail.offline = false;
        runAt(minutes(60 * 5 + 1));
        assertTrue(gmail.hasLabel("jobs-1", "Jobs"));
        assertEquals(0, ignoredRepo.count());
    }

    @Test
    void anMlOutageIsRetriedAndLosesNothing() {
        autoSync.setEnabled(true);
        Instant before = syncedThrough();
        arrive("jobs-1", minutes(1));
        mlDown = true;

        runAt(minutes(2));
        assertEquals(before, syncedThrough());
        assertTrue(autoSync.snapshot().message().contains("ML service"));

        mlDown = false;
        runAt(minutes(3));
        assertTrue(gmail.hasLabel("jobs-1", "Jobs"));
    }

    @Test
    void retrainsLabelsTheMlServiceForgotAfterARestart() {
        autoSync.setEnabled(true);
        cachedRepo.save(new CachedEmail("unrelated", "b@example.com", "s", "b", Instant.EPOCH));
        trained.clear();
        arrive("school-1", minutes(1));

        runAt(minutes(2));

        assertTrue(gmail.hasLabel("school-1", "School"));
    }

    @Test
    void anUnreadableEmailHoldsTheCheckpointButNotForever() {
        autoSync.setEnabled(true);
        Instant before = syncedThrough();
        arrive("jobs-broken", minutes(1));
        arrive("jobs-1", minutes(1));
        gmail.unreadable.add("jobs-broken");

        for (int run = 1; run <= 4; run++) runAt(minutes(run * 20));
        assertTrue(stored("jobs-1", jobs), "one bad email must not block the others");
        assertEquals(before, syncedThrough());

        runAt(minutes(100));
        assertTrue(syncedThrough().isAfter(before));
        assertTrue(autoSync.snapshot().message().contains("1 email could not be read"));
    }

    @Test
    void neverRelabelsAnEmailTheUserRejected() {
        autoSync.setEnabled(true);
        arrive("jobs-1", minutes(1));
        runAt(minutes(2));
        gmail.messages.get("jobs-1").remove("L-Jobs"); // unlabeled by hand in Gmail

        runAt(minutes(12));
        runAt(minutes(22));

        assertFalse(stored("jobs-1", jobs));
        assertFalse(gmail.hasLabel("jobs-1", "Jobs"));
        assertTrue(ignoredRepo.existsByEmailIdAndSmartLabelId("jobs-1", jobs.getId()));
    }

    @Test
    void doesNotRecreateALabelDeletedInGmail() {
        autoSync.setEnabled(true);
        gmail.labels.remove("Jobs");
        gmail.messages.values().forEach(l -> l.remove("L-Jobs"));
        arrive("jobs-and-school", minutes(1));

        runAt(minutes(2));

        assertFalse(gmail.labels.containsKey("Jobs"));
        assertTrue(gmail.hasLabel("jobs-and-school", "School"));
        assertEquals(1, labeledRepo.countBySmartLabelId(jobs.getId()), "saved emails are kept");
        assertTrue(autoSync.snapshot().message().contains("Jobs"));
    }

    @Test
    void asksForSignInInsteadOfOpeningABrowser() throws Exception {
        Path home = Path.of("target/test-home");
        Files.createDirectories(home);
        Files.writeString(home.resolve("client_secret.json"),
                "{\"installed\":{\"client_id\":\"test\",\"client_secret\":\"test\"}}");
        ReflectionTestUtils.setField(gmailClient, "gmail", null);
        autoSync.setEnabled(true);
        Instant before = syncedThrough();

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> runAt(minutes(1)));

        assertEquals("sign-in-needed", autoSync.snapshot().status());
        assertEquals(before, syncedThrough());
    }

    @Test
    void saysSoWhenThereIsNothingTrained() {
        labeledRepo.deleteAll();
        autoSync.setEnabled(true);

        runAt(minutes(1));

        assertTrue(autoSync.snapshot().message().contains("No trained labels"));
    }

    @Test
    void turningItOffKeepsLabelsAndStopsChecking() {
        autoSync.setEnabled(true);
        arrive("jobs-1", minutes(1));
        runAt(minutes(2));
        autoSync.setEnabled(false);
        arrive("jobs-2", minutes(3));

        runAt(minutes(30));

        assertTrue(gmail.hasLabel("jobs-1", "Jobs"));
        assertFalse(stored("jobs-2", jobs));
    }
}
