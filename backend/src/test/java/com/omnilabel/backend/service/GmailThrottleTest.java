package com.omnilabel.backend.service;

import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.LowLevelHttpRequest;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.api.client.testing.http.MockLowLevelHttpRequest;
import com.google.api.client.testing.http.MockLowLevelHttpResponse;
import com.google.api.services.gmail.Gmail;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Deque;

import static org.junit.jupiter.api.Assertions.*;

/** Runs against a pretend Gmail that enforces the real limit, on a pretend clock. */
class GmailThrottleTest {

    private static final long SECOND = 1_000_000_000L;
    private static final int LIMIT = 6_000;

    private long now = 0;
    private int refused = 0;
    private int served = 0;
    private String retryAfter = null;
    private final Deque<long[]> window = new ArrayDeque<>();
    private final GmailThrottle throttle = new GmailThrottle(80, () -> now, nanos -> now += nanos);

    /** Counts units over the last 60 seconds and refuses anything past the limit, as Google does. */
    private Gmail gmail(int unitsPerCall) {
        HttpTransport transport = new MockHttpTransport() {
            @Override
            public LowLevelHttpRequest buildRequest(String method, String url) {
                return new MockLowLevelHttpRequest() {
                    @Override
                    public MockLowLevelHttpResponse execute() {
                        now += SECOND / 20;
                        while (!window.isEmpty() && window.peek()[0] <= now - 60 * SECOND) window.poll();
                        long used = window.stream().mapToLong(w -> w[1]).sum();
                        window.add(new long[]{now, unitsPerCall});
                        MockLowLevelHttpResponse response = new MockLowLevelHttpResponse().setContentType("application/json");
                        if (used + unitsPerCall > LIMIT) {
                            refused++;
                            if (retryAfter != null) response.addHeader("Retry-After", retryAfter);
                            return response.setStatusCode(403).setContent("{\"error\":{\"code\":403,\"message\":\"User Rate Limit Exceeded\","
                                    + "\"errors\":[{\"domain\":\"usageLimits\",\"reason\":\"userRateLimitExceeded\"}]}}");
                        }
                        served++;
                        return response.setContent("{\"id\":\"x\"}");
                    }
                };
            }
        };
        return new Gmail.Builder(transport, GsonFactory.getDefaultInstance(), null).setApplicationName("test").build();
    }

    @Test
    void aThousandFullEmailsNeverTripTheLimit() throws Exception {
        Gmail gmail = gmail(60);
        for (int i = 0; i < 1000; i++) throttle.call(gmail.users().messages().get("me", "x").setFormat("full"));

        assertEquals(0, refused);
        assertEquals(1000, served);
        assertTrue(now < 14 * 60 * SECOND, "took " + now / SECOND + "s");
    }

    @Test
    void recoversWhenAnotherAppAlreadyUsedTheAllowance() throws Exception {
        Gmail gmail = gmail(20);
        window.add(new long[]{0, LIMIT});

        for (int i = 0; i < 300; i++) throttle.call(gmail.users().messages().get("me", "x").setFormat("metadata"));

        assertEquals(300, served);
        assertTrue(refused < 10, "refused " + refused);
    }

    @Test
    void obeysTheWaitGmailAsksFor() throws Exception {
        Gmail gmail = gmail(20);
        window.add(new long[]{0, LIMIT});
        retryAfter = "61";

        throttle.call(gmail.users().messages().get("me", "x").setFormat("metadata"));

        assertEquals(1, refused);
        assertTrue(now >= 61 * SECOND);
    }

    @Test
    void chargesWhatGoogleCharges() throws Exception {
        Gmail.Users users = gmail(0).users();
        assertEquals(60, GmailThrottle.cost(users.messages().get("me", "x")), "full is Google's default");
        assertEquals(20, GmailThrottle.cost(users.messages().get("me", "x").setFormat("metadata")));
        assertEquals(20, GmailThrottle.cost(users.messages().get("me", "x").setFormat("minimal")));
        assertEquals(50, GmailThrottle.cost(users.messages().batchModify("me", null)));
        assertEquals(5, GmailThrottle.cost(users.messages().list("me")));
        assertEquals(1, GmailThrottle.cost(users.labels().list("me")));
    }
}
