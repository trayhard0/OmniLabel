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
import com.omnilabel.backend.service.RecheckService;
import com.omnilabel.backend.service.RecheckService.Applied;
import com.omnilabel.backend.service.RecheckService.Choices;
import com.omnilabel.backend.service.RecheckService.Suggestion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
class RecheckTest {

    private static final Instant WHEN = Instant.parse("2026-12-27T12:00:00Z");

    @Autowired private RecheckService recheck;
    @Autowired private LabelSyncService sync;
    @Autowired private WebApplicationContext context;
    @Autowired private GmailClient gmailClient;
    @Autowired private SmartLabelRepository labelRepo;
    @Autowired private LabeledEmailRepository labeledRepo;
    @Autowired private CachedEmailRepository cachedRepo;
    @Autowired private IgnoredEmailRepository ignoredRepo;
    @MockitoBean private MlClient ml;

    private final Map<String, Double> scores = new HashMap<>();
    private FakeGmail gmail;
    private SmartLabel jobs;

    @BeforeEach
    void setUp() {
        labeledRepo.deleteAll();
        ignoredRepo.deleteAll();
        cachedRepo.deleteAll();
        labelRepo.deleteAll();
        scores.clear();
        gmail = new FakeGmail();
        gmail.labels.put("Jobs", "L-Jobs");
        gmailClient.clearCache();
        ReflectionTestUtils.setField(gmailClient, "gmail", gmail.client());
        jobs = labelRepo.save(new SmartLabel("jobs", "Jobs", "Jobs", "briefcase", "Jobs", ""));
        when(ml.trainLabel(anyString(), anyList(), anyList(), anyList(), anyList(), anyInt()))
                .thenAnswer(c -> new MlClient.TrainLabelResponse(c.getArgument(0), c.getArgument(5), true, 1, 1, 1.0));
        when(ml.classifyTrained(anyString(), anyList())).thenAnswer(c -> {
            List<MlClient.EmailBatchItem> items = c.getArgument(1);
            return new MlClient.TrainedClassifyResponse(c.getArgument(0), 1, items.stream()
                    .map(i -> new MlClient.TrainedItemResult(i.id(), scores.get(i.id()) >= 0.45, scores.get(i.id()))).toList(),
                    items.size(), 0.45, 1.0);
        });
        labeled("seed", 0.99, "user-example", e -> { e.setExample(true); e.setUserCorrected(true); });
    }

    private void downloaded(String id, double score) {
        cachedRepo.save(new CachedEmail(id, "hr@example.com", "Subject " + id, "Body", WHEN));
        scores.put(id, score);
        gmail.addMessage(id, "INBOX");
    }

    private void labeled(String id, double scoreNow, String source, java.util.function.Consumer<LabeledEmail> change) {
        downloaded(id, scoreNow);
        gmail.messages.get(id).add("L-Jobs");
        LabeledEmail e = new LabeledEmail(id, jobs, "hr@example.com", "Subject " + id, "Body", WHEN, 0.7f, source);
        e.setGmailTagged(true);
        change.accept(e);
        labeledRepo.save(e);
    }

    private void labeledByModel(String id, double scoreNow) {
        labeled(id, scoreNow, "label-lr", e -> {});
    }

    private static List<String> ids(List<Suggestion> list) {
        return list.stream().map(Suggestion::id).toList();
    }

    private Applied apply(List<String> add, List<String> reject, List<String> remove) {
        recheck.preview(jobs.getId());
        clearInvocations(ml);
        return recheck.apply(jobs.getId(), new Choices(add, reject, remove));
    }

    private Set<String> labeledIds() {
        return labeledRepo.findBySmartLabelIdOrderByEmailDateDesc(jobs.getId()).stream().map(LabeledEmail::getId).collect(Collectors.toSet());
    }

    private Set<String> rejectedIds() {
        return ignoredRepo.findBySmartLabelId(jobs.getId()).stream().map(IgnoredEmail::getEmailId).collect(Collectors.toSet());
    }

    private void verifyTrained(int times) {
        verify(ml, times(times)).trainLabel(anyString(), anyList(), anyList(), anyList(), anyList(), anyInt());
    }

    @Test
    void suggestsTheLeastCertainFirstAndChangesNothing() {
        downloaded("sure", 0.90);
        downloaded("barely", 0.45);
        downloaded("just-under", 0.44);
        labeledByModel("dropped-far", 0.05);
        labeledByModel("dropped", 0.29);
        labeledByModel("at-the-bar", 0.30);
        labeled("dropped-auto", 0.10, "auto-sync", e -> {});

        RecheckService.Preview p = recheck.preview(jobs.getId());

        assertEquals(List.of("barely", "sure"), ids(p.add()));
        assertEquals(List.of("dropped", "dropped-auto", "dropped-far"), ids(p.remove()));
        assertEquals(7, p.checked());
        assertEquals(5, labeledIds().size());
        verifyTrained(0);
    }

    @Test
    void neverSuggestsWhatTheUserDecided() {
        scores.put("seed", 0.01);
        labeled("confirmed", 0.01, "label-lr", e -> e.setUserCorrected(true));
        labeled("from-gmail", 0.01, "gmail-sync", e -> {});
        downloaded("rejected", 0.99);
        ignoredRepo.save(new IgnoredEmail("rejected", jobs.getId()));

        RecheckService.Preview p = recheck.preview(jobs.getId());

        assertTrue(p.add().isEmpty() && p.remove().isEmpty());
    }

    @Test
    void acceptedAdditionsAreNotTreatedAsConfirmed() {
        downloaded("new", 0.60);

        assertEquals(new Applied(1, 0, 0, 0), apply(List.of("new"), List.of(), List.of()));

        LabeledEmail e = labeledRepo.findByIdAndSmartLabelId("new", jobs.getId()).orElseThrow();
        assertFalse(e.isUserCorrected() || e.isExample());
        assertEquals(0.60f, e.getConfidence());
        assertTrue(e.isGmailTagged() && gmail.hasLabel("new", "Jobs"));
        verifyTrained(0);
    }

    @Test
    void learnsOnceFromEverythingTheUserTurnedDownOrRemoved() {
        downloaded("yes", 0.60);
        downloaded("no-1", 0.50);
        downloaded("no-2", 0.55);
        labeledByModel("wrong", 0.10);
        labeledByModel("left-alone", 0.20);

        assertEquals(new Applied(1, 1, 2, 0), apply(List.of("yes"), List.of("no-1", "no-2"), List.of("wrong")));

        assertEquals(Set.of("seed", "yes", "left-alone"), labeledIds());
        assertEquals(Set.of("no-1", "no-2", "wrong"), rejectedIds());
        assertFalse(gmail.hasLabel("wrong", "Jobs"));
        assertTrue(gmail.hasLabel("left-alone", "Jobs"));
        assertFalse(labeledRepo.findByIdAndSmartLabelId("left-alone", jobs.getId()).orElseThrow().isUserCorrected());
        verifyTrained(1);
    }

    @Test
    void undoPutsEverythingBackAndForgetsWhatItTaught() throws Exception {
        downloaded("yes", 0.60);
        downloaded("no", 0.50);
        labeledByModel("wrong", 0.10);
        apply(List.of("yes"), List.of("no"), List.of("wrong"));

        recheck.undo(jobs.getId());

        assertEquals(Set.of("seed", "wrong"), labeledIds());
        assertEquals(Set.of(), rejectedIds());
        LabeledEmail back = labeledRepo.findByIdAndSmartLabelId("wrong", jobs.getId()).orElseThrow();
        assertEquals(0.7f, back.getConfidence());
        assertFalse(back.isUserCorrected());
        assertTrue(gmail.hasLabel("wrong", "Jobs"));
        assertFalse(gmail.hasLabel("yes", "Jobs"));
        verifyTrained(2);
        assertThrows(ResponseStatusException.class, () -> recheck.undo(jobs.getId()));
        // The next sync must not read any of this as the user's own change in Gmail
        sync.learnFromGmail(jobs);
        sync.learnFromGmail(jobs);
        assertEquals(Set.of("seed", "wrong"), labeledIds());
        assertEquals(Set.of(), rejectedIds());
    }

    @Test
    void undoKeepsAnEmailConfirmedInTheMeantime() {
        downloaded("yes", 0.60);
        apply(List.of("yes"), List.of(), List.of());
        sync.confirmEmail(jobs.getId(), "yes");

        recheck.undo(jobs.getId());

        assertEquals(Set.of("seed", "yes"), labeledIds());
        assertTrue(gmail.hasLabel("yes", "Jobs"));
    }

    @Test
    void whenGmailRefusesNothingIsRemovedAndAdditionsWait() {
        downloaded("yes", 0.60);
        labeledByModel("wrong", 0.10);
        gmail.rejectTagging = true;

        assertEquals(new Applied(1, 0, 0, 1), apply(List.of("yes"), List.of(), List.of("wrong")));

        assertEquals(Set.of("seed", "yes", "wrong"), labeledIds());
        assertEquals(Set.of(), rejectedIds());
        assertFalse(labeledRepo.findByIdAndSmartLabelId("yes", jobs.getId()).orElseThrow().isGmailTagged());
    }

    @Test
    void undoWhileOfflineChangesNothing() {
        downloaded("yes", 0.60);
        downloaded("no", 0.50);
        apply(List.of("yes"), List.of("no"), List.of());
        gmail.offline = true;

        assertThrows(ResponseStatusException.class, () -> recheck.undo(jobs.getId()));
        assertEquals(Set.of("seed", "yes"), labeledIds());
        assertEquals(Set.of("no"), rejectedIds());

        gmail.offline = false;
        recheck.undo(jobs.getId());
        assertEquals(Set.of("seed"), labeledIds());
        assertEquals(Set.of(), rejectedIds());
    }

    @Test
    void refusesAnythingItDidNotSuggest() {
        downloaded("yes", 0.60);
        downloaded("other", 0.10);
        labeledByModel("fine", 0.80);

        assertThrows(ResponseStatusException.class, () -> apply(List.of("other"), List.of(), List.of()));
        assertThrows(ResponseStatusException.class, () -> apply(List.of(), List.of(), List.of("fine")));
        assertThrows(ResponseStatusException.class, () -> apply(List.of("yes"), List.of("yes"), List.of()));
        assertEquals(Set.of("seed", "fine"), labeledIds());
    }

    @Test
    void worksOverHttp() throws Exception {
        downloaded("yes", 0.60);
        downloaded("no", 0.50);
        labeledByModel("wrong", 0.10);
        MockMvc http = MockMvcBuilders.webAppContextSetup(context).build();
        String url = "/api/labels/" + jobs.getId() + "/recheck";

        http.perform(get(url)).andExpect(status().isOk())
                .andExpect(jsonPath("$.add[0].id").value("no")).andExpect(jsonPath("$.add[0].emailDate").value("2026-12-27T12:00:00Z"))
                .andExpect(jsonPath("$.remove[0].score").value(0.10)).andExpect(jsonPath("$.checked").value(3));
        http.perform(post(url).contentType("application/json")
                        .content("{\"add\":[\"yes\"],\"reject\":[\"no\"],\"remove\":[\"wrong\"]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(1)).andExpect(jsonPath("$.notRemoved").value(0));
        http.perform(post(url + "/undo")).andExpect(status().isOk());
        http.perform(post(url + "/undo")).andExpect(status().isConflict());
        assertEquals(Set.of("seed", "wrong"), labeledIds());
    }

    @Test
    void waitsForARunningScanAndGivesUpPolitely() throws Exception {
        downloaded("yes", 0.60);
        recheck.preview(jobs.getId());
        var lock = sync.automaticSyncLock();
        var held = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        Thread scan = new Thread(() -> {
            lock.lock();
            held.countDown();
            try { release.await(); } catch (InterruptedException ignored) { } finally { lock.unlock(); }
        });
        scan.start();
        held.await();

        var e = assertThrows(ResponseStatusException.class,
                () -> recheck.apply(jobs.getId(), new Choices(List.of("yes"), List.of(), List.of())));
        assertEquals(503, e.getStatusCode().value());
        release.countDown();
        scan.join();
        assertEquals(1, recheck.apply(jobs.getId(), new Choices(List.of("yes"), List.of(), List.of())).added());
    }
}
