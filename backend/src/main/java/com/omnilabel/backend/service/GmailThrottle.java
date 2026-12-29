package com.omnilabel.backend.service;

import com.google.api.client.googleapis.json.GoogleJsonError;
import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.client.googleapis.services.AbstractGoogleClientRequest;
import com.google.api.services.gmail.Gmail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;

/**
 * Keeps every Gmail call inside one shared budget, so a large first sync runs slowly instead of
 * failing.
 *
 * Google allows each user 6,000 quota units a minute, and calls cost different amounts: reading
 * a full email costs 60, its headers 20. A burst of 1,000 units may go out at once and 80 more
 * are earned each second, so no 60-second window can pass 5,800.
 *
 * If Gmail still says to slow down, all calls pause together. Retrying one call while the rest
 * carry on would keep the limit tripped.
 *
 * Limits: https://developers.google.com/workspace/gmail/api/guides/quotas
 */
@Component
public class GmailThrottle {

    private static final Logger log = LoggerFactory.getLogger(GmailThrottle.class);

    static final double BURST_UNITS = 1_000;
    private static final long SECOND = 1_000_000_000L;
    /** Waits of 1, 2, 4... up to 60 seconds add up to about two minutes, longer than Google's window. */
    private static final int MAX_RATE_LIMIT_RETRIES = 7;
    private static final int MAX_SERVER_ERROR_RETRIES = 3;
    private static final long MAX_WAIT_SECONDS = 60;
    private static final Set<String> RATE_LIMIT_REASONS = Set.of("rateLimitExceeded", "userRateLimitExceeded");

    interface Sleeper {
        void sleep(long nanos) throws InterruptedException;
    }

    private final double unitsPerSecond;
    private final LongSupplier clock;
    private final Sleeper sleeper;

    private double units = BURST_UNITS;
    private long lastRefill;
    private long pausedUntil;

    @Autowired
    public GmailThrottle(@Value("${omnilabel.gmail.units-per-second:80}") double unitsPerSecond) {
        this(unitsPerSecond, System::nanoTime, nanos -> Thread.sleep(nanos / 1_000_000, (int) (nanos % 1_000_000)));
    }

    GmailThrottle(double unitsPerSecond, LongSupplier clock, Sleeper sleeper) {
        this.unitsPerSecond = unitsPerSecond;
        this.clock = clock;
        this.sleeper = sleeper;
        this.lastRefill = clock.getAsLong();
        this.pausedUntil = lastRefill;
    }

    /** Sends a request once the budget allows, waiting and retrying if Gmail is busy. */
    public <T> T call(AbstractGoogleClientRequest<T> request) throws IOException {
        int cost = cost(request);
        for (int attempt = 0; ; attempt++) {
            waitForTurn(cost);
            try {
                return request.execute();
            } catch (GoogleJsonResponseException e) {
                boolean rateLimited = isRateLimit(e);
                boolean retry = rateLimited ? attempt < MAX_RATE_LIMIT_RETRIES
                        : e.getStatusCode() >= 500 && attempt < MAX_SERVER_ERROR_RETRIES;
                long wait = Math.max(Math.min(1L << attempt, MAX_WAIT_SECONDS), retryAfter(e));
                if (!retry || wait > 2 * MAX_WAIT_SECONDS) throw e;
                long nanos = wait * SECOND + ThreadLocalRandom.current().nextLong(SECOND / 2);
                if (rateLimited) {
                    log.info("Gmail asked us to slow down. Pausing all requests for {}s", wait);
                    pauseEveryone(nanos);
                } else {
                    sleep(nanos);
                }
            }
        }
    }

    /** Seconds until paused requests resume, or 0 when running normally. */
    public synchronized long pausedSeconds() {
        return Math.max(0, (pausedUntil - clock.getAsLong() + SECOND - 1) / SECOND);
    }

    private void waitForTurn(int cost) throws IOException {
        sleep(reserve(cost));
        for (long left = pauseLeft(); left > 0; left = pauseLeft()) sleep(left);
    }

    /** Takes units now, going into debt if needed, and returns how long to wait for them. */
    private synchronized long reserve(int cost) {
        long now = clock.getAsLong();
        units = Math.min(BURST_UNITS, units + (now - lastRefill) * unitsPerSecond / SECOND) - cost;
        lastRefill = now;
        return units >= 0 ? 0 : (long) (-units / unitsPerSecond * SECOND);
    }

    private synchronized long pauseLeft() {
        return pausedUntil - clock.getAsLong();
    }

    private synchronized void pauseEveryone(long nanos) {
        pausedUntil = Math.max(pausedUntil, clock.getAsLong() + nanos);
        units = Math.min(units, 0); // Gmail disagrees with our count, so do not burst afterwards
    }

    private void sleep(long nanos) throws IOException {
        if (nanos <= 0) return;
        try {
            sleeper.sleep(nanos);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for Gmail", e);
        }
    }

    static boolean isRateLimit(GoogleJsonResponseException e) {
        if (e.getStatusCode() == 429) return true;
        GoogleJsonError details = e.getDetails();
        return e.getStatusCode() == 403 && details != null && details.getErrors() != null
                && details.getErrors().stream().anyMatch(i -> RATE_LIMIT_REASONS.contains(i.getReason()));
    }

    private static long retryAfter(GoogleJsonResponseException e) {
        try {
            return Long.parseLong(e.getHeaders().getRetryAfter().trim());
        } catch (RuntimeException missingOrADate) {
            return 0;
        }
    }

    static int cost(AbstractGoogleClientRequest<?> request) {
        if (request instanceof Gmail.Users.Messages.Get get) {
            return "metadata".equals(get.getFormat()) || "minimal".equals(get.getFormat()) ? 20 : 60;
        }
        if (request instanceof Gmail.Users.Messages.BatchModify) return 50;
        if (request instanceof Gmail.Users.Labels.List || request instanceof Gmail.Users.Labels.Get) return 1;
        return 5; // listing or modifying messages, and creating, renaming or deleting labels
    }
}
