package com.omnilabel.backend.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/** Runs against a pretend GitHub, so the tests never use the internet. */
class UpdateServiceTest {

    @TempDir Path dir;
    private final Instant start = Instant.parse("2027-01-01T12:00:00Z");
    private HttpServer github;
    private int status = 200;
    private String body;
    private int requests = 0;

    @BeforeEach
    void setUp() throws Exception {
        github = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        github.createContext("/", exchange -> {
            requests++;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        github.start();
    }

    @AfterEach
    void tearDown() {
        github.stop(0);
    }

    @Test
    void reportsOnlyNewerVersions() throws Exception {
        assertEquals("1.0.3", newerThan("1.0.2", "v1.0.3"));
        assertEquals("2.0.0", newerThan("1.9.9", "v2.0.0"));
        assertEquals("1.0.10", newerThan("1.0.9", "v1.0.10"), "10 is higher than 9");
        assertNull(newerThan("1.0.2", "v1.0.2"));
        assertNull(newerThan("1.0.10", "v1.0.9"));
        assertNull(newerThan("1.1.0", "v1.0.9"));
    }

    @Test
    void neverAsksWhenRunningFromSource() {
        latest("v9.0.0");
        UpdateService service = new UpdateService(dir.resolve("missing.txt").toString(), url());
        service.checkIfDue(start);
        assertNull(service.newer());
        assertEquals(0, requests);
    }

    @Test
    void asksOnceADay() throws Exception {
        latest("v1.0.2");
        UpdateService service = running("1.0.2");
        service.checkIfDue(start);
        service.checkIfDue(start.plus(Duration.ofHours(23)));
        assertEquals(1, requests);

        latest("v1.0.3");
        service.checkIfDue(start.plus(Duration.ofHours(24)));
        assertEquals(2, requests);
        assertEquals("1.0.3", service.newer().version());
    }

    @Test
    void staysQuietAndTriesAgainAfterAFailure() throws Exception {
        UpdateService service = running("1.0.2");
        latest("v1.0.3");
        status = 403;
        service.checkIfDue(start);
        status = 200;
        for (String bad : new String[]{"", "not json", "{}", "[]", "{\"tag_name\":\"v1.0.3/../../elsewhere\"}"}) {
            body = bad;
            service.checkIfDue(start);
            assertNull(service.newer(), bad);
        }
        assertEquals(6, requests);

        latest("v1.0.3");
        service.checkIfDue(start.plus(Duration.ofMinutes(10)));
        assertEquals("1.0.3", service.newer().version());
    }

    @Test
    void readsTheFingerprintOfTheDownloadOnly() throws Exception {
        String sha = "ab".repeat(32);
        body = """
                {"tag_name":"v1.1.0","assets":[
                  {"name":"other.zip","digest":"sha256:%s"},
                  {"name":"OmniLabel.zip","digest":"sha256:%s"}]}""".formatted("cd".repeat(32), sha);
        UpdateService service = running("1.0.2");
        service.checkIfDue(start);
        assertEquals(new UpdateService.Release("1.1.0", sha), service.newer());

        latest("v1.1.0");
        service.checkIfDue(start.plus(Duration.ofDays(1)));
        assertEquals(new UpdateService.Release("1.1.0", null), service.newer());
    }

    @Test
    void noInternetIsNotAnError() throws Exception {
        UpdateService service = running("1.0.2");
        github.stop(0);
        service.checkIfDue(start);
        assertNull(service.newer());
    }

    private String newerThan(String current, String latestTag) throws Exception {
        latest(latestTag);
        UpdateService service = running(current);
        service.checkIfDue(start);
        return service.newer() == null ? null : service.newer().version();
    }

    private UpdateService running(String version) throws Exception {
        // make-release.ps1 ends the file with a line break
        return new UpdateService(Files.writeString(dir.resolve("version.txt"), version + "\r\n").toString(), url());
    }

    private void latest(String tag) {
        body = "{\"tag_name\":\"" + tag + "\"}";
    }

    private String url() {
        return "http://127.0.0.1:" + github.getAddress().getPort() + "/latest";
    }
}
