package com.omnilabel.backend.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Covers everything up to starting the new version's script, which is only pretended here. */
class UpdateInstallerTest {

    @TempDir Path dir;
    private final UpdateService updates = mock(UpdateService.class);
    private HttpServer github;
    private byte[] zip;
    private int status = 200;
    private String requested;
    private Path launched;
    private Path root;
    private Path home;
    private UpdateInstaller installer;

    @BeforeEach
    void setUp() throws Exception {
        root = Files.createDirectories(dir.resolve("My OmniLabel"));
        home = dir.resolve("home");
        github = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        github.createContext("/", exchange -> {
            requested = exchange.getRequestURI().getPath();
            exchange.sendResponseHeaders(status, zip.length);
            exchange.getResponseBody().write(zip);
            exchange.close();
        });
        github.start();
        installer = new UpdateInstaller(updates, root.toString(), home.toString(),
                "http://127.0.0.1:" + github.getAddress().getPort()) {
            @Override
            void launch(Path script, Path root) {
                launched = script;
            }
        };
    }

    @AfterEach
    void tearDown() {
        github.stop(0);
    }

    @Test
    void downloadsChecksAndHandsOver() throws Exception {
        zip = zipOf("OmniLabel/version.txt", "1.1.0\r\n", "OmniLabel/scripts/update.ps1", "new script");
        Files.createDirectories(root.resolve(".new"));
        Files.writeString(root.resolve(".new/leftover.txt"), "from an earlier try");
        installer.run(new UpdateService.Release("1.1.0", sha(zip)));

        assertEquals("/v1.1.0/OmniLabel.zip", requested);
        assertEquals(root.resolve(".new/scripts/update.ps1"), launched);
        assertEquals("new script", Files.readString(launched));
        assertFalse(Files.exists(root.resolve(".new/leftover.txt")));
        assertFalse(Files.exists(home.resolve("update/OmniLabel.zip")));
        assertEquals("installing", installer.status().state());
    }

    @Test
    void neverRunsADownloadThatDoesNotMatchItsFingerprint() throws Exception {
        zip = zipOf("OmniLabel/version.txt", "1.1.0", "OmniLabel/scripts/update.ps1", "changed");
        installer.run(new UpdateService.Release("1.1.0", "ab".repeat(32)));
        assertFailed("damaged");
        assertFalse(Files.exists(root.resolve(".new")));
    }

    @Test
    void neverWritesOutsideItsFolder() throws Exception {
        zip = zipOf("OmniLabel/../../evil.txt", "x");
        installer.run(new UpdateService.Release("1.1.0", sha(zip)));
        assertFailed("did not work");
        assertFalse(Files.exists(root.resolve("evil.txt")));
        assertFalse(Files.exists(dir.resolve("evil.txt")));
    }

    @Test
    void reportsFailedDownloadsAndUnexpectedContents() throws Exception {
        zip = zipOf("OmniLabel/version.txt", "1.1.0");
        status = 404;
        installer.run(new UpdateService.Release("1.1.0", sha(zip)));
        assertFailed("did not work");

        status = 200;
        installer.run(new UpdateService.Release("1.1.0", sha(zip)));
        assertFailed("by hand");

        zip = zipOf("OmniLabel/version.txt", "1.0.0", "OmniLabel/scripts/update.ps1", "older");
        installer.run(new UpdateService.Release("1.1.0", sha(zip)));
        assertFailed("by hand");
    }

    @Test
    void onlyStartsWhenThereIsACheckableUpdate() {
        assertThrows(IllegalStateException.class, installer::start);
        when(updates.newer()).thenReturn(new UpdateService.Release("1.1.0", null));
        assertThrows(IllegalStateException.class, installer::start);
        assertEquals("idle", installer.status().state());
    }

    @Test
    void readsWhatTheScriptReports() throws Exception {
        Path file = Files.createDirectories(home.resolve("update")).resolve("status.json");
        Files.writeString(file, "{\"state\":\"failed\",\"message\":\"Went back to 1.0.3.\",\"version\":\"1.1.0\"}");
        when(updates.newer()).thenReturn(new UpdateService.Release("1.1.1", null));
        assertEquals("idle", installer.status().state(), "a failure of an older version is not repeated");
        when(updates.newer()).thenReturn(new UpdateService.Release("1.1.0", null));
        assertEquals(new UpdateInstaller.Status("failed", "Went back to 1.0.3."), installer.status());

        // Still "restarting", but nothing holds the lock: the computer was turned off halfway
        Files.writeString(file, "{\"state\":\"restarting\"}");
        Files.writeString(home.resolve("update/lock"), "");
        assertEquals("failed", installer.status().state());
    }

    private void assertFailed(String message) {
        assertNull(launched);
        assertEquals("failed", installer.status().state());
        assertTrue(installer.status().message().contains(message), installer.status().message());
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static byte[] zipOf(String... namesAndContents) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            for (int i = 0; i < namesAndContents.length; i += 2) {
                out.putNextEntry(new ZipEntry(namesAndContents[i]));
                out.write(namesAndContents[i + 1].getBytes());
            }
        }
        return bytes.toByteArray();
    }
}
