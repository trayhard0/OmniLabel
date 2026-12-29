package com.omnilabel.backend.service;

import com.google.api.client.auth.oauth2.Credential;
import com.google.api.client.extensions.java6.auth.oauth2.AuthorizationCodeInstalledApp;
import com.google.api.client.extensions.jetty.auth.oauth2.LocalServerReceiver;
import com.google.api.client.auth.oauth2.TokenResponseException;
import com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeFlow;
import com.google.api.client.googleapis.auth.oauth2.GoogleClientSecrets;
import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.JsonFactory;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.util.store.FileDataStoreFactory;
import com.google.api.services.gmail.Gmail;
import com.google.api.services.gmail.GmailScopes;
import com.google.api.services.gmail.model.*;
import com.omnilabel.backend.dto.EmailDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class GmailClient {

    private static final Logger log = LoggerFactory.getLogger(GmailClient.class);

    private static final String APPLICATION_NAME = "OmniLabel Gmail Organizer";
    private static final JsonFactory JSON_FACTORY = GsonFactory.getDefaultInstance();
    private static final List<String> SCOPES = Collections.singletonList(GmailScopes.GMAIL_MODIFY);

    /** Holds client_secret.json and the saved sign-in. */
    @Value("${omnilabel.home:${user.home}/.omnilabel}")
    private String homeDir;

    private Gmail gmail;
    /** Set on threads that run without a user present, where opening a sign-in window is wrong. */
    private final ThreadLocal<Boolean> unattended = ThreadLocal.withInitial(() -> false);
    /** True while a sign-in window is open. That thread holds this object's lock until it closes. */
    private volatile boolean signInOpen = false;
    private final Map<String, String> labelNameToIdCache = new ConcurrentHashMap<>();

    private Credential authorize() throws Exception {
        NetHttpTransport httpTransport = GoogleNetHttpTransport.newTrustedTransport();
        File credFile = new File(homeDir, "client_secret.json");
        if (!credFile.exists()) {
            if (unattended.get()) throw new SignInRequiredException();
            throw new IllegalStateException("Credentials file not found at " + credFile);
        }
        GoogleClientSecrets clientSecrets = GoogleClientSecrets.load(JSON_FACTORY,
                new InputStreamReader(new FileInputStream(credFile)));
        GoogleAuthorizationCodeFlow flow = new GoogleAuthorizationCodeFlow.Builder(
                httpTransport, JSON_FACTORY, clientSecrets, SCOPES)
                .setDataStoreFactory(new FileDataStoreFactory(tokensDir()))
                .setAccessType("offline")
                .build();
        if (unattended.get()) {
            Credential saved = flow.loadCredential("user");
            if (saved == null || saved.getRefreshToken() == null) {
                throw new SignInRequiredException();
            }
            return saved;
        }
        LocalServerReceiver receiver = new LocalServerReceiver.Builder().setPort(8888).build();
        AuthorizationCodeInstalledApp app = new AuthorizationCodeInstalledApp(flow, receiver) {
            @Override
            protected void onAuthorization(com.google.api.client.auth.oauth2.AuthorizationCodeRequestUrl authorizationUrl) throws java.io.IOException {
                String url = authorizationUrl.build();
                log.info("Google OAuth URL: {}", url);
                try {
                    if (java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)) {
                        java.awt.Desktop.getDesktop().browse(java.net.URI.create(url));
                    } else if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                        new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start();
                    } else if (System.getProperty("os.name", "").toLowerCase().contains("mac")) {
                        new ProcessBuilder("open", url).start();
                    } else {
                        new ProcessBuilder("xdg-open", url).start();
                    }
                } catch (Exception e) {
                    log.warn("Could not auto-launch browser: {}", e.getMessage());
                }
            }
        };
        signInOpen = true;
        try {
            return app.authorize("user");
        } finally {
            signInOpen = false;
        }
    }

    private File tokensDir() {
        return new File(homeDir, "tokens");
    }

    /** Google access is missing or was revoked, and only the user can restore it. */
    public static class SignInRequiredException extends IllegalStateException {
        public SignInRequiredException() {
            super("Google sign-in needed");
        }
    }

    /**
     * Runs background work that must never open a sign-in window. Throws SignInRequiredException
     * instead, including when Google rejects the saved sign-in partway through.
     */
    public <T> T runUnattended(Callable<T> work) throws Exception {
        if (signInOpen) {
            throw new SignInRequiredException();
        }
        unattended.set(true);
        try {
            return work.call();
        } catch (Exception e) {
            if (isRevoked(e)) {
                invalidateSession();
                throw new SignInRequiredException();
            }
            throw e;
        } finally {
            unattended.remove();
        }
    }

    private static boolean isRevoked(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof TokenResponseException tre && tre.getDetails() != null
                    && "invalid_grant".equals(tre.getDetails().getError())) {
                return true;
            }
        }
        return false;
    }

    public synchronized Gmail getGmail() throws Exception {
        if (gmail == null) {
            NetHttpTransport httpTransport = GoogleNetHttpTransport.newTrustedTransport();
            gmail = new Gmail.Builder(httpTransport, JSON_FACTORY, authorize())
                    .setApplicationName(APPLICATION_NAME)
                    .build();
        }
        return gmail;
    }

    public synchronized void invalidateSession() {
        this.gmail = null;
        try {
            File tokenFile = new File(tokensDir(), "StoredCredential");
            if (tokenFile.exists()) {
                tokenFile.delete();
                log.info("Deleted expired StoredCredential token.");
            }
        } catch (Exception e) {
            log.warn("Failed to delete stale credential file: {}", e.getMessage());
        }
    }

    /**
     * Managed thread pool and concurrency throttle tuned strictly to avoid Google's per-user rate limit (429/403).
     * Google enforces a strict per-user concurrency limit; keeping at most 3 in-flight requests prevents bursts.
     */
    private static final java.util.concurrent.ExecutorService FETCH_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(4);

    private static final java.util.concurrent.Semaphore CONCURRENT_GMAIL_REQUESTS =
            new java.util.concurrent.Semaphore(3);

    /**
     * Fetches recent emails. If query is provided, uses Gmail search to pre-filter candidates.
     */
    public List<EmailDto> fetchRecentEmails(int max, String query) throws Exception {
        return fetchRecentEmails(max, query, null);
    }

    /**
     * Fetches recent emails with optional local cache lookup to avoid redundant Google API calls.
     */
    public List<EmailDto> fetchRecentEmails(int max, String query, java.util.function.Function<String, EmailDto> cacheLookup) throws Exception {
        try {
            return doFetchRecentEmails(max, query, cacheLookup);
        } catch (TokenResponseException e) {
            log.error("Google OAuth token expired or invalid: {}", e.getMessage());
            invalidateSession();
            throw new IllegalStateException("Gmail authorization expired. Please restart the backend and re-authorize in your browser.", e);
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().contains("invalid_grant")) {
                invalidateSession();
                throw new IllegalStateException("Gmail authorization expired. Please restart the backend and re-authorize in your browser.", e);
            }
            throw e;
        }
    }

    private final java.util.concurrent.atomic.AtomicLong lastRequestTime = new java.util.concurrent.atomic.AtomicLong(0);

    /**
     * Enforces minimum 40ms spacing across all threads to strictly respect
     * Google's 250 quota units/sec ceiling (~25 requests/sec = ~125 quota units/sec max).
     */
    private void paceRequest() {
        long minIntervalNanos = 40_000_000L;
        while (true) {
            long now = System.nanoTime();
            long last = lastRequestTime.get();
            long next = Math.max(now, last + minIntervalNanos);
            if (lastRequestTime.compareAndSet(last, next)) {
                long sleepNanos = next - now;
                if (sleepNanos > 0) {
                    try {
                        java.lang.Thread.sleep(sleepNanos / 1_000_000L, (int) (sleepNanos % 1_000_000L));
                    } catch (InterruptedException ie) {
                        java.lang.Thread.currentThread().interrupt();
                    }
                }
                break;
            }
        }
    }

    /**
     * Fetches a single email's metadata with concurrency control, pacing, and fast-jitter backoff.
     */
    private EmailDto fetchSingleEmail(Gmail client, Message msg, java.util.function.Function<String, EmailDto> cacheLookup,
                                      java.util.concurrent.atomic.AtomicInteger failures) {
        if (cacheLookup != null) {
            try {
                EmailDto cached = cacheLookup.apply(msg.getId());
                if (cached != null) {
                    return cached;
                }
            } catch (Exception ignored) {}
        }

        int attempts = 0;
        while (attempts < 3) {
            attempts++;
            boolean acquired = false;
            try {
                CONCURRENT_GMAIL_REQUESTS.acquire();
                acquired = true;
                paceRequest();
                Message full = client.users().messages().get("me", msg.getId())
                        .setFormat("metadata")
                        .setMetadataHeaders(List.of("Subject", "From", "Date"))
                        .execute();
                String subject = "(no subject)", from = "(unknown)", date = "";
                if (full.getPayload() != null && full.getPayload().getHeaders() != null) {
                    for (var header : full.getPayload().getHeaders()) {
                        if (header.getName().equalsIgnoreCase("Subject")) subject = header.getValue();
                        else if (header.getName().equalsIgnoreCase("From")) from = header.getValue();
                        else if (header.getName().equalsIgnoreCase("Date")) date = header.getValue();
                    }
                }
                boolean isPromotional = full.getLabelIds() != null && full.getLabelIds().contains("CATEGORY_PROMOTIONS");
                long internalDate = full.getInternalDate() != null ? full.getInternalDate() : 0L;
                return new EmailDto(msg.getId(), from, subject, full.getSnippet(), date, internalDate, isPromotional);
            } catch (com.google.api.client.googleapis.json.GoogleJsonResponseException ge) {
                int code = ge.getStatusCode();
                if (code == 404) {
                    log.debug("Email {} no longer exists in Gmail", msg.getId());
                    return null;
                }
                if (code == 429 || (code == 403 && ge.getMessage() != null && ge.getMessage().contains("rateLimitExceeded"))) {
                    long backoff = (350L * attempts) + (long) (Math.random() * 350);
                    log.warn("Gmail rate limit for email {}, backing off for {}ms (attempt {}/3)", msg.getId(), backoff, attempts);
                    try {
                        java.lang.Thread.sleep(backoff);
                    } catch (InterruptedException ie) {
                        java.lang.Thread.currentThread().interrupt();
                        return null;
                    }
                    continue;
                }
                log.warn("Failed to fetch metadata for email {}: {}", msg.getId(), ge.getMessage());
                failures.incrementAndGet();
                return null;
            } catch (Exception e) {
                log.warn("Failed to fetch metadata for email {}: {}", msg.getId(), e.getMessage());
                failures.incrementAndGet();
                return null;
            } finally {
                if (acquired) {
                    CONCURRENT_GMAIL_REQUESTS.release();
                }
            }
        }
        failures.incrementAndGet(); // still rate limited after every retry
        return null;
    }

    public record CandidateStats(int totalTarget, int queryCount, int fallbackCount) {}

    /**
     * Streams emails directly to the caller via a producer-consumer pipeline.
     * Evaluates messages immediately as they arrive, eliminating any up-front wait!
     * Returns how many messages could not be fetched (messages deleted from Gmail are not counted).
     */
    public int streamRecentEmails(
            int max,
            String query,
            java.util.function.Function<String, EmailDto> cacheLookup,
            java.util.function.Consumer<CandidateStats> onTargetDetermined,
            java.util.function.Consumer<EmailDto> onEmailReceived
    ) throws Exception {
        return streamRecentEmails(max, query, cacheLookup, onTargetDetermined, onEmailReceived, null);
    }

    public int streamRecentEmails(
            int max,
            String query,
            java.util.function.Function<String, EmailDto> cacheLookup,
            java.util.function.Consumer<CandidateStats> onTargetDetermined,
            java.util.function.Consumer<EmailDto> onEmailReceived,
            Runnable onHeartbeat
    ) throws Exception {
        try {
            return doStreamRecentEmails(max, query, cacheLookup, onTargetDetermined, onEmailReceived, onHeartbeat);
        } catch (TokenResponseException e) {
            log.error("Google OAuth token expired or invalid: {}", e.getMessage());
            invalidateSession();
            throw new IllegalStateException("Gmail authorization expired. Please restart the backend and re-authorize in your browser.", e);
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().contains("invalid_grant")) {
                invalidateSession();
                throw new IllegalStateException("Gmail authorization expired. Please restart the backend and re-authorize in your browser.", e);
            }
            throw e;
        }
    }

    private int doStreamRecentEmails(
            int max,
            String query,
            java.util.function.Function<String, EmailDto> cacheLookup,
            java.util.function.Consumer<CandidateStats> onTargetDetermined,
            java.util.function.Consumer<EmailDto> onEmailReceived,
            Runnable onHeartbeat
    ) throws Exception {
        List<Message> allMessages = new java.util.ArrayList<>();
        java.util.Set<String> seenIds = new java.util.HashSet<>();
        int queryCount = 0;
        int fallbackCount = 0;

        // 1. If query is provided, query Gmail with pre-filter first
        if (query != null && !query.isBlank()) {
            String pageToken = null;
            do {
                long pageSize = Math.min((long) max - allMessages.size(), 500L);
                paceRequest();
                var req = getGmail().users().messages().list("me").setMaxResults(pageSize);
                req.setQ(query);
                if (pageToken != null) {
                    req.setPageToken(pageToken);
                }

                ListMessagesResponse response = req.execute();
                if (response.getMessages() != null && !response.getMessages().isEmpty()) {
                    for (Message m : response.getMessages()) {
                        if (seenIds.add(m.getId())) {
                            allMessages.add(m);
                        }
                    }
                }
                pageToken = response.getNextPageToken();
            } while (allMessages.size() < max && pageToken != null);

            queryCount = allMessages.size();
        }

        // 2. Fallback: If query returned fewer than max (or if query was empty),
        // fetch the most recent inbox emails not already seen to ensure we reach the requested candidate count!
        if (allMessages.size() < max) {
            int needed = max - allMessages.size();
            log.info("Query returned {} candidates (< requested {}). Fetching up to {} recent inbox fallback candidates...",
                    queryCount, max, needed);
            String pageToken = null;
            int addedFallback = 0;

            do {
                long pageSize = Math.min((long) (needed - addedFallback) + 20L, 500L);
                paceRequest();
                var req = getGmail().users().messages().list("me").setMaxResults(pageSize);
                if (pageToken != null) {
                    req.setPageToken(pageToken);
                }

                ListMessagesResponse response = req.execute();
                if (response.getMessages() != null && !response.getMessages().isEmpty()) {
                    for (Message m : response.getMessages()) {
                        if (seenIds.add(m.getId())) {
                            allMessages.add(m);
                            addedFallback++;
                            if (addedFallback >= needed) break;
                        }
                    }
                }
                pageToken = response.getNextPageToken();
            } while (addedFallback < needed && pageToken != null);

            fallbackCount = addedFallback;
        }

        if (allMessages.isEmpty()) {
            if (onTargetDetermined != null) onTargetDetermined.accept(new CandidateStats(0, 0, 0));
            return 0;
        }

        List<Message> messages = allMessages.size() > max ? allMessages.subList(0, max) : allMessages;
        int totalTarget = messages.size();
        if (onTargetDetermined != null) {
            onTargetDetermined.accept(new CandidateStats(totalTarget, queryCount, fallbackCount));
        }

        Gmail client = getGmail();
        java.util.concurrent.BlockingQueue<EmailDto> queue = new java.util.concurrent.LinkedBlockingQueue<>(100);
        java.util.concurrent.atomic.AtomicInteger failures = new java.util.concurrent.atomic.AtomicInteger();

        // Producer: fetch candidate details in parallel background threads with strict pacing
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                List<java.util.concurrent.CompletableFuture<Void>> futures = messages.stream()
                        .map(msg -> java.util.concurrent.CompletableFuture.runAsync(() -> {
                            EmailDto dto = fetchSingleEmail(client, msg, cacheLookup, failures);
                            if (dto != null) {
                                try {
                                    queue.put(dto);
                                } catch (InterruptedException ie) {
                                    java.lang.Thread.currentThread().interrupt();
                                }
                            }
                        }, FETCH_POOL))
                        .toList();

                for (var f : futures) {
                    try { f.join(); } catch (Exception ignored) {}
                }
            } finally {
                try {
                    queue.put(EmailDto.EOF);
                } catch (InterruptedException ie) {
                    java.lang.Thread.currentThread().interrupt();
                }
            }
        });

        // Consumer on the calling thread: processes each email as soon as it arrives!
        while (true) {
            EmailDto dto = queue.poll(1200, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (dto == null) {
                if (onHeartbeat != null) {
                    onHeartbeat.run();
                }
                continue;
            }
            if (dto.equals(EmailDto.EOF)) {
                break;
            }
            onEmailReceived.accept(dto);
        }
        return failures.get();
    }

    private List<EmailDto> doFetchRecentEmails(int max, String query, java.util.function.Function<String, EmailDto> cacheLookup) throws Exception {
        List<EmailDto> results = new java.util.ArrayList<>();
        doStreamRecentEmails(max, query, cacheLookup, null, results::add, null);
        return results;
    }

    /**
     * Lists every message received since a moment, however many there are, leaving out mail the
     * user wrote. Throws rather than returning a partial list, so callers never skip mail.
     */
    public List<String> listMessageIdsSince(Instant since) throws Exception {
        String query = "after:" + since.getEpochSecond() + " -in:sent -in:drafts";
        Set<String> ids = new LinkedHashSet<>();
        String pageToken = null;
        do {
            paceRequest();
            ListMessagesResponse resp = getGmail().users().messages().list("me")
                    .setQ(query).setMaxResults(500L).setPageToken(pageToken).execute();
            if (resp.getMessages() != null) {
                resp.getMessages().forEach(m -> ids.add(m.getId()));
            }
            pageToken = resp.getNextPageToken();
        } while (pageToken != null);
        return new ArrayList<>(ids);
    }

    /** Emails that were read, and how many could not be. Deleted messages count as neither. */
    public record FetchResult(List<EmailDto> emails, int failures) {}

    public FetchResult fetchEmails(List<String> ids, java.util.function.Function<String, EmailDto> cacheLookup) throws Exception {
        Gmail client = getGmail();
        AtomicInteger failures = new AtomicInteger();
        List<CompletableFuture<EmailDto>> jobs = ids.stream()
                .map(id -> CompletableFuture.supplyAsync(
                        () -> fetchSingleEmail(client, new Message().setId(id), cacheLookup, failures), FETCH_POOL))
                .toList();
        List<EmailDto> emails = jobs.stream().map(CompletableFuture::join).filter(Objects::nonNull).toList();
        return new FetchResult(emails, failures.get());
    }

    /**
     * Fetches emails LIVE from Gmail specifically for the example picker and search box.
     * - Always queries Gmail messages.list live (never returns stale cache IDs on its own).
     * - When query is non-blank, passes q directly to Gmail list WITHOUT mixing in fallback inbox mail.
     * - Returns emails sorted newest first by internalDate descending.
     */
    public List<EmailDto> fetchPickerEmails(int max, String query, java.util.function.Function<String, EmailDto> cacheLookup) throws Exception {
        try {
            return doFetchPickerEmails(max, query, cacheLookup);
        } catch (TokenResponseException e) {
            log.error("Google OAuth token expired or invalid: {}", e.getMessage());
            invalidateSession();
            throw new IllegalStateException("Gmail authorization expired. Please restart the backend and re-authorize in your browser.", e);
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().contains("invalid_grant")) {
                invalidateSession();
                throw new IllegalStateException("Gmail authorization expired. Please restart the backend and re-authorize in your browser.", e);
            }
            throw e;
        }
    }

    private List<EmailDto> doFetchPickerEmails(int max, String query, java.util.function.Function<String, EmailDto> cacheLookup) throws Exception {
        int limit = Math.max(1, Math.min(max, 100));
        String trimmedQuery = query != null ? query.trim() : "";

        List<Message> messages = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        String pageToken = null;
        Gmail client = getGmail();

        do {
            long pageSize = Math.min((long) limit - messages.size(), 100L);
            paceRequest();
            var req = client.users().messages().list("me").setMaxResults(pageSize);
            if (!trimmedQuery.isEmpty()) {
                req.setQ(trimmedQuery);
            }
            if (pageToken != null) {
                req.setPageToken(pageToken);
            }
            ListMessagesResponse response = req.execute();
            if (response.getMessages() != null) {
                for (Message m : response.getMessages()) {
                    if (m.getId() != null && seenIds.add(m.getId())) {
                        messages.add(m);
                        if (messages.size() >= limit) break;
                    }
                }
            }
            pageToken = response.getNextPageToken();
        } while (messages.size() < limit && pageToken != null);

        if (messages.isEmpty()) {
            return Collections.emptyList();
        }

        List<EmailDto> results = Collections.synchronizedList(new ArrayList<>(messages.size()));
        List<java.util.concurrent.CompletableFuture<Void>> futures = messages.stream()
                .map(msg -> java.util.concurrent.CompletableFuture.runAsync(() -> {
                    EmailDto dto = fetchSingleEmail(client, msg, cacheLookup, new java.util.concurrent.atomic.AtomicInteger());
                    if (dto != null) {
                        results.add(dto);
                    }
                }, FETCH_POOL))
                .toList();
        for (var f : futures) {
            try {
                f.join();
            } catch (Exception ignored) {}
        }

        List<EmailDto> sorted = new ArrayList<>(results);
        sorted.sort((a, b) -> Long.compare(b.internalDate(), a.internalDate()));
        return sorted;
    }

    /**
     * Ensures a label exists in Gmail, creating it if needed. Returns its Gmail Label ID.
     */
    public String ensureLabelExists(String labelName) throws Exception {
        return ensureLabelExists(labelName, false);
    }

    public synchronized String ensureLabelExists(String labelName, boolean forceRefresh) throws Exception {
        if (labelName == null || labelName.isBlank()) return null;
        String cleanName = labelName.trim();
        String lookupKey = cleanName.toLowerCase();

        if (!forceRefresh && labelNameToIdCache.containsKey(lookupKey)) {
            return labelNameToIdCache.get(lookupKey);
        }

        Gmail client = getGmail();
        ListLabelsResponse listResp = client.users().labels().list("me").execute();
        String matchedId = null;
        if (listResp.getLabels() != null) {
            for (Label l : listResp.getLabels()) {
                String k = l.getName().toLowerCase();
                labelNameToIdCache.put(k, l.getId());
                if (k.equals(lookupKey)) {
                    matchedId = l.getId();
                }
            }
        }
        if (matchedId != null) {
            return matchedId;
        }

        // Create new label in Gmail
        try {
            Label created = client.users().labels().create("me",
                    new Label().setName(cleanName)
                            .setLabelListVisibility("labelShow")
                            .setMessageListVisibility("show")).execute();
            labelNameToIdCache.put(lookupKey, created.getId());
            return created.getId();
        } catch (com.google.api.client.googleapis.json.GoogleJsonResponseException e) {
            if (e.getStatusCode() == 409) {
                // Conflict: Label already exists in Gmail, re-scan labels
                ListLabelsResponse reload = client.users().labels().list("me").execute();
                if (reload.getLabels() != null) {
                    for (Label l : reload.getLabels()) {
                        String k = l.getName().toLowerCase();
                        labelNameToIdCache.put(k, l.getId());
                        if (k.equals(lookupKey)) {
                            return l.getId();
                        }
                    }
                }
            }
            throw e;
        }
    }

    /**
     * Adds a label to a specific Gmail message.
     */
    public void addLabel(String messageId, String labelName) {
        try {
            String labelId = ensureLabelExists(labelName);
            getGmail().users().messages().modify("me", messageId,
                    new ModifyMessageRequest().setAddLabelIds(List.of(labelId))).execute();
        } catch (Exception e) {
            log.warn("Failed to add label '{}' to message {}: {}", labelName, messageId, e.getMessage());
        }
    }

    /**
     * Removes a label from a specific Gmail message.
     */
    public void removeLabel(String messageId, String labelName) {
        try {
            String labelId = ensureLabelExists(labelName);
            getGmail().users().messages().modify("me", messageId,
                    new ModifyMessageRequest().setRemoveLabelIds(List.of(labelId))).execute();
        } catch (Exception e) {
            log.warn("Failed to remove label '{}' from message {}: {}", labelName, messageId, e.getMessage());
        }
    }

    /**
     * What Gmail says about a message. UNKNOWN means the check itself failed, so callers must
     * not draw any conclusion from it. GONE covers deleted and trashed messages.
     */
    public record MessageState(Status status, List<String> labelIds) {
        public enum Status { PRESENT, GONE, UNKNOWN }

        static final MessageState GONE = new MessageState(Status.GONE, List.of());
        static final MessageState UNKNOWN = new MessageState(Status.UNKNOWN, List.of());
    }

    public MessageState getMessageState(String messageId) {
        try {
            paceRequest();
            Message msg = getGmail().users().messages().get("me", messageId)
                    .setFormat("minimal")
                    .execute();
            // Gmail omits labelIds for a message with no labels (archived, read and unlabeled)
            List<String> ids = msg.getLabelIds() != null ? msg.getLabelIds() : List.of();
            return ids.contains("TRASH") ? MessageState.GONE : new MessageState(MessageState.Status.PRESENT, ids);
        } catch (com.google.api.client.googleapis.json.GoogleJsonResponseException ge) {
            if (ge.getStatusCode() == 404) {
                return MessageState.GONE;
            }
            log.warn("Could not check message {}: {}", messageId, ge.getMessage());
            return MessageState.UNKNOWN;
        } catch (Exception e) {
            log.warn("Could not check message {}: {}", messageId, e.getMessage());
            return MessageState.UNKNOWN;
        }
    }

    /**
     * Asks Gmail for a label's current ID, bypassing the cache. Returns null only when Gmail
     * confirms the label does not exist, and throws when Gmail cannot be reached.
     */
    public synchronized String fetchLabelId(String labelName) throws Exception {
        ListLabelsResponse resp = getGmail().users().labels().list("me").execute();
        labelNameToIdCache.clear();
        if (resp.getLabels() != null) {
            for (Label l : resp.getLabels()) {
                labelNameToIdCache.put(l.getName().toLowerCase(), l.getId());
            }
        }
        return labelNameToIdCache.get(labelName.trim().toLowerCase());
    }

    /**
     * Batch adds a label to multiple messages with chunking and resilient labelId recovery.
     * Returns the IDs Gmail accepted, so callers can retry the rest.
     */
    public Set<String> batchAddLabel(List<String> messageIds, String labelName) {
        Set<String> tagged = new HashSet<>();
        if (messageIds == null || messageIds.isEmpty() || labelName == null || labelName.isBlank()) return tagged;
        List<String> cleanIds = messageIds.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .collect(java.util.stream.Collectors.toList());
        if (cleanIds.isEmpty()) return tagged;

        try {
            String labelId = ensureLabelExists(labelName, false);
            int batchSize = 100;
            for (int i = 0; i < cleanIds.size(); i += batchSize) {
                List<String> subList = cleanIds.subList(i, Math.min(i + batchSize, cleanIds.size()));
                try {
                    getGmail().users().messages().batchModify("me",
                            new BatchModifyMessagesRequest()
                                    .setIds(subList)
                                    .setAddLabelIds(List.of(labelId))).execute();
                    tagged.addAll(subList);
                } catch (Exception chunkEx) {
                    String errMsg = chunkEx.getMessage() != null ? chunkEx.getMessage() : "";
                    if (errMsg.contains("labelId not found") || errMsg.contains("INVALID_ARGUMENT") || errMsg.contains("404")) {
                        log.warn("Gmail reported labelId not found for '{}'. Refreshing label and retrying batch...", labelName);
                        try {
                            labelId = ensureLabelExists(labelName, true);
                            getGmail().users().messages().batchModify("me",
                                    new BatchModifyMessagesRequest()
                                            .setIds(subList)
                                            .setAddLabelIds(List.of(labelId))).execute();
                            tagged.addAll(subList);
                            continue;
                        } catch (Exception retryEx) {
                            log.warn("Retry batch modify failed for '{}': {}", labelName, retryEx.getMessage());
                            continue;
                        }
                    }

                    // Only fallback to individual tagging if specific message IDs are missing or trashed
                    log.warn("Batch chunk modify failed for {} IDs on label '{}' ({}), attempting individual tagging...",
                            subList.size(), labelName, chunkEx.getMessage());
                    for (String singleId : subList) {
                        try {
                            getGmail().users().messages().modify("me", singleId,
                                    new ModifyMessageRequest().setAddLabelIds(List.of(labelId))).execute();
                            tagged.add(singleId);
                        } catch (Exception indEx) {
                            log.debug("Individual label add failed for message {}: {}", singleId, indEx.getMessage());
                        }
                    }
                }
            }
            log.info("Batch added label '{}' to {}/{} messages in Gmail", labelName, tagged.size(), cleanIds.size());
        } catch (Exception e) {
            log.warn("Failed to ensure label '{}' for batch add: {}", labelName, e.getMessage());
        }
        return tagged;
    }

    /**
     * Lists message IDs carrying a Gmail label, up to about 2000. Throws rather than returning a
     * partial list, because callers treat a missing ID as a change made by the user.
     */
    public List<String> listMessageIdsWithLabel(String labelId) throws Exception {
        List<String> ids = new ArrayList<>();
        String pageToken = null;
        do {
            paceRequest();
            var req = getGmail().users().messages().list("me")
                    .setLabelIds(List.of(labelId))
                    .setMaxResults(500L);
            if (pageToken != null) {
                req.setPageToken(pageToken);
            }
            ListMessagesResponse resp = req.execute();
            if (resp.getMessages() != null) {
                for (Message m : resp.getMessages()) {
                    if (m.getId() != null) {
                        ids.add(m.getId());
                    }
                }
            }
            pageToken = resp.getNextPageToken();
        } while (pageToken != null && ids.size() < 2000);
        return ids;
    }

    /**
     * Batch removes a label from multiple messages with chunking and individual fallback.
     */
    public void batchRemoveLabel(List<String> messageIds, String labelName) {
        if (messageIds == null || messageIds.isEmpty() || labelName == null || labelName.isBlank()) return;
        List<String> cleanIds = messageIds.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .collect(java.util.stream.Collectors.toList());
        if (cleanIds.isEmpty()) return;

        try {
            String labelId = findLabelId(labelName);
            if (labelId == null) {
                log.debug("Label '{}' does not exist in Gmail, skipping batch removal", labelName);
                return;
            }
            int batchSize = 100;
            int totalSuccess = 0;
            for (int i = 0; i < cleanIds.size(); i += batchSize) {
                List<String> subList = cleanIds.subList(i, Math.min(i + batchSize, cleanIds.size()));
                try {
                    getGmail().users().messages().batchModify("me",
                            new BatchModifyMessagesRequest()
                                     .setIds(subList)
                                     .setRemoveLabelIds(List.of(labelId))).execute();
                    totalSuccess += subList.size();
                } catch (Exception chunkEx) {
                    log.warn("Batch chunk remove failed for {} IDs on label '{}' ({}), falling back to individual removal...",
                            subList.size(), labelName, chunkEx.getMessage());
                    for (String singleId : subList) {
                        try {
                            getGmail().users().messages().modify("me", singleId,
                                    new ModifyMessageRequest().setRemoveLabelIds(List.of(labelId))).execute();
                            totalSuccess++;
                        } catch (Exception indEx) {
                            log.debug("Individual label remove failed for {}: {}", singleId, indEx.getMessage());
                        }
                    }
                }
            }
            log.info("Batch removed label '{}' from {}/{} messages in Gmail", labelName, totalSuccess, cleanIds.size());
        } catch (Exception e) {
            log.warn("Failed to batch remove label '{}': {}", labelName, e.getMessage());
        }
    }

    /**
     * Renames an existing label in Gmail.
     * Does NOT create oldName if it did not exist in Gmail.
     */
    public void renameLabel(String oldName, String newName) throws Exception {
        if (oldName == null || newName == null || oldName.trim().equalsIgnoreCase(newName.trim())) {
            return;
        }
        oldName = oldName.trim();
        newName = newName.trim();
        String labelId = findLabelId(oldName);
        if (labelId == null) {
            log.info("Label '{}' does not exist in Gmail, skipping rename to '{}'", oldName, newName);
            return;
        }
        Gmail client = getGmail();
        Label patch = new Label().setName(newName);
        client.users().labels().patch("me", labelId, patch).execute();
        labelNameToIdCache.remove(oldName.toLowerCase());
        labelNameToIdCache.put(newName.toLowerCase(), labelId);
        log.info("Renamed Gmail label from '{}' to '{}' (id: {})", oldName, newName, labelId);
    }

    public void clearCache() {
        labelNameToIdCache.clear();
    }

    /**
     * Looks up an existing label's ID without creating it.
     */
    public synchronized String findLabelId(String labelName) {
        if (labelName == null || labelName.isBlank()) return null;
        String cleanName = labelName.trim().toLowerCase();

        if (labelNameToIdCache.containsKey(cleanName)) {
            return labelNameToIdCache.get(cleanName);
        }

        try {
            ListLabelsResponse listResp = getGmail().users().labels().list("me").execute();
            if (listResp.getLabels() != null) {
                for (Label l : listResp.getLabels()) {
                    labelNameToIdCache.put(l.getName().toLowerCase(), l.getId());
                }
            }
            return labelNameToIdCache.get(cleanName);
        } catch (Exception e) {
            log.warn("Failed to find label id for '{}': {}", labelName, e.getMessage());
            return null;
        }
    }

    /**
     * Deletes a label completely from Gmail without creating it if it doesn't exist.
     */
    public void deleteLabel(String labelName) {
        if (labelName == null || labelName.isBlank()) return;
        String cleanName = labelName.trim();
        try {
            String labelId = findLabelId(cleanName);
            if (labelId == null) {
                ListLabelsResponse listResp = getGmail().users().labels().list("me").execute();
                if (listResp.getLabels() != null) {
                    for (Label l : listResp.getLabels()) {
                        labelNameToIdCache.put(l.getName().toLowerCase(), l.getId());
                        if (l.getName().equalsIgnoreCase(cleanName)) {
                            labelId = l.getId();
                        }
                    }
                }
            }

            if (labelId == null) {
                log.info("Label '{}' does not exist in Gmail, nothing to delete", cleanName);
                return;
            }

            getGmail().users().labels().delete("me", labelId).execute();
            labelNameToIdCache.remove(cleanName.toLowerCase());
            log.info("Deleted Gmail label '{}' (id: {})", cleanName, labelId);
        } catch (com.google.api.client.googleapis.json.GoogleJsonResponseException ge) {
            if (ge.getStatusCode() == 404) {
                labelNameToIdCache.remove(cleanName.toLowerCase());
                log.info("Label '{}' was already removed from Gmail (404)", cleanName);
                return;
            }
            log.warn("Failed to delete Gmail label '{}': {}", cleanName, ge.getMessage());
        } catch (Exception e) {
            log.warn("Failed to delete Gmail label '{}': {}", cleanName, e.getMessage());
        }
    }

    /**
     * Deletes any user-created labels in Gmail whose names match the given collection (case-insensitive).
     */
    public void deleteAllMatchingLabels(Collection<String> labelNames) {
        if (labelNames == null || labelNames.isEmpty()) return;
        try {
            ListLabelsResponse listResp = getGmail().users().labels().list("me").execute();
            if (listResp.getLabels() == null) return;

            Set<String> targets = labelNames.stream()
                    .filter(Objects::nonNull)
                    .map(s -> s.trim().toLowerCase())
                    .filter(s -> !s.isEmpty())
                    .collect(java.util.stream.Collectors.toSet());

            for (Label l : listResp.getLabels()) {
                // Only delete user labels, NEVER system labels (INBOX, TRASH, etc.)
                if ("user".equalsIgnoreCase(l.getType()) || l.getType() == null) {
                    String name = l.getName().toLowerCase();
                    if (targets.contains(name)) {
                        try {
                            getGmail().users().labels().delete("me", l.getId()).execute();
                            labelNameToIdCache.remove(name);
                            log.info("Deleted matching Gmail label '{}' (id: {})", l.getName(), l.getId());
                        } catch (Exception ex) {
                            log.warn("Failed to delete matching Gmail label '{}': {}", l.getName(), ex.getMessage());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Failed to list and delete matching Gmail labels: {}", e.getMessage());
        }
    }

    public record GmailLabelStats(
            String id,
            String name,
            int messagesTotal,
            int messagesUnread,
            int threadsTotal,
            int threadsUnread
    ) {}

    /**
     * Fetches live statistics from Gmail for a given label (messagesTotal vs threadsTotal).
     * Does NOT create the label in Gmail if it does not already exist.
     */
    public GmailLabelStats getLabelStats(String labelName) {
        if (labelName == null || labelName.isBlank()) return null;
        try {
            String labelId = findLabelId(labelName);
            if (labelId == null) {
                return null;
            }
            Label label = getGmail().users().labels().get("me", labelId).execute();
            return new GmailLabelStats(
                    label.getId(),
                    label.getName(),
                    label.getMessagesTotal() != null ? label.getMessagesTotal() : 0,
                    label.getMessagesUnread() != null ? label.getMessagesUnread() : 0,
                    label.getThreadsTotal() != null ? label.getThreadsTotal() : 0,
                    label.getThreadsUnread() != null ? label.getThreadsUnread() : 0
            );
        } catch (Exception e) {
            log.debug("Could not fetch Gmail label stats for '{}': {}", labelName, e.getMessage());
            return null;
        }
    }

    /**
     * Extracts full body text for richer classification if needed.
     */
    public String fetchFullBody(String messageId) {
        try {
            Message full = getGmail().users().messages().get("me", messageId)
                    .setFormat("full")
                    .execute();
            return extractBodyText(full.getPayload());
        } catch (Exception e) {
            log.warn("Full body fetch failed for {}: {}", messageId, e.getMessage());
            return "";
        }
    }

    private String extractBodyText(MessagePart payload) {
        if (payload == null) return "";
        StringBuilder sb = new StringBuilder();
        collectTextByMime(payload, sb, "text/plain");
        if (sb.length() == 0) {
            StringBuilder htmlSb = new StringBuilder();
            collectTextByMime(payload, htmlSb, "text/html");
            sb.append(htmlSb.toString().replaceAll("<[^>]+>", " "));
        }
        String text = sb.toString().replaceAll("\\s+", " ").trim();
        text = text.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'");
        return text.length() > 1500 ? text.substring(0, 1500) : text;
    }

    private void collectTextByMime(MessagePart part, StringBuilder sb, String targetMime) {
        if (part == null) return;
        if (targetMime.equalsIgnoreCase(part.getMimeType())
                && part.getBody() != null && part.getBody().getData() != null) {
            byte[] decoded = Base64.getUrlDecoder().decode(part.getBody().getData());
            sb.append(new String(decoded, StandardCharsets.UTF_8)).append(" ");
        }
        if (part.getParts() != null) {
            for (MessagePart p : part.getParts()) collectTextByMime(p, sb, targetMime);
        }
    }
}

