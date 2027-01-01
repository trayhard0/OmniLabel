package com.omnilabel.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Downloads a newer release into a ".new" folder inside this one and checks it. The release's own
 * scripts/update.ps1 does the rest, because this program cannot replace itself while it is running.
 */
@Service
public class UpdateInstaller {

    /** state: idle, downloading, installing, restarting or failed */
    public record Status(String state, String message) {}

    private static final Logger log = LoggerFactory.getLogger(UpdateInstaller.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private static final Status IDLE = new Status("idle", "");
    private static final Duration SCRIPT_START_TIME = Duration.ofMinutes(1);

    /** Something the user can be told as it is. */
    private static class UpdateException extends Exception {
        UpdateException(String message) {
            super(message);
        }
    }

    private final UpdateService updates;
    private final Path root;
    private final Path work;
    private final String downloadUrl;
    /** What this program is doing. Null once the script has taken over, which reports through a file instead. */
    private volatile Status own;
    private volatile Instant handedOverAt = Instant.EPOCH;

    public UpdateInstaller(UpdateService updates,
                           @Value("${omnilabel.root:..}") String root,
                           @Value("${omnilabel.home:${user.home}/.omnilabel}") String home,
                           @Value("${omnilabel.download-url:https://github.com/trayhard0/OmniLabel/releases/download}") String downloadUrl) {
        this.updates = updates;
        this.root = Path.of(root).toAbsolutePath().normalize();
        this.work = Path.of(home, "update").toAbsolutePath().normalize();
        this.downloadUrl = downloadUrl;
    }

    /** Starts installing the newer release. Does nothing if that is already happening. */
    public synchronized void start() {
        UpdateService.Release release = updates.newer();
        if (release == null || release.sha256() == null) throw new IllegalStateException("There is no update to install");
        if (isBusy(status())) return;
        own = new Status("downloading", "");
        Thread thread = new Thread(() -> run(release), "update");
        thread.setDaemon(true);
        thread.start();
    }

    public Status status() {
        Status mine = own;
        if (mine != null) return mine;
        boolean justHandedOver = Instant.now().isBefore(handedOverAt.plus(SCRIPT_START_TIME));
        Status script = readStatusFile();
        if (script == null) script = justHandedOver ? new Status("installing", "") : IDLE;
        // The script holds a lock for as long as it runs, so without the lock it was cut off
        if (isBusy(script) && !justHandedOver && !isScriptRunning()) {
            return new Status("failed", "The update was interrupted. You can try again.");
        }
        return script;
    }

    private static boolean isBusy(Status status) {
        return !status.state().equals("idle") && !status.state().equals("failed");
    }

    void run(UpdateService.Release release) {
        Path zip = work.resolve("OmniLabel.zip");
        Path fresh = root.resolve(".new");
        try {
            Files.createDirectories(work);
            Files.deleteIfExists(work.resolve("status.json"));
            FileSystemUtils.deleteRecursively(fresh);
            download(release, zip);
            extract(zip, fresh);
            Path script = fresh.resolve("scripts").resolve("update.ps1");
            if (!Files.exists(script) || !Files.readString(fresh.resolve("version.txt")).strip().equals(release.version())) {
                throw new UpdateException("This version has to be installed by hand.");
            }
            launch(script, root);
            handedOverAt = Instant.now();
            own = null;
        } catch (UpdateException e) {
            own = new Status("failed", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Could not download version {}", release.version(), e);
            own = new Status("failed", "The download did not work. Check your internet connection and try again.");
        } finally {
            try {
                Files.deleteIfExists(zip);
            } catch (IOException e) {
                log.debug("Could not delete {}", zip, e);
            }
        }
    }

    private void download(UpdateService.Release release, Path zip) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(downloadUrl + "/v" + release.version() + "/OmniLabel.zip"))
                .timeout(Duration.ofMinutes(1))
                .build();
        HttpResponse<InputStream> response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new DigestInputStream(response.body(), sha256);
             OutputStream out = Files.newOutputStream(zip)) {
            if (response.statusCode() != 200) throw new IOException("GitHub answered " + response.statusCode());
            long total = response.headers().firstValueAsLong("Content-Length").orElse(0);
            long done = 0;
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
                done += n;
                if (total > 0) own = new Status("downloading", 100 * done / total + "%");
            }
        }
        if (!HexFormat.of().formatHex(sha256.digest()).equals(release.sha256())) {
            throw new UpdateException("The download was damaged, so it was not installed. You can try again.");
        }
    }

    /** Leaves out the "OmniLabel" folder that everything in the ZIP is in. */
    private static void extract(Path zip, Path target) throws IOException {
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
                String name = entry.getName().replace('\\', '/');
                if (!name.startsWith("OmniLabel/")) throw new IOException("Unexpected file in the ZIP: " + name);
                Path file = target.resolve(name.substring("OmniLabel/".length())).normalize();
                if (!file.startsWith(target)) throw new IOException("Unexpected file in the ZIP: " + name);
                if (entry.isDirectory()) {
                    Files.createDirectories(file);
                } else {
                    Files.createDirectories(file.getParent());
                    Files.copy(in, file);
                }
            }
        }
    }

    /**
     * Starts the script through a second PowerShell that exits right away. The script stops this program together
     * with everything it started, and would otherwise stop itself too.
     */
    void launch(Path script, Path root) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("powershell.exe", "-NoProfile", "-Command",
                "Start-Process powershell.exe $env:OMNILABEL_UPDATE_ARGS -WindowStyle Hidden")
                .directory(work.toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.environment().putAll(Map.of("OMNILABEL_UPDATE_ARGS",
                "-NoProfile -ExecutionPolicy Bypass -File \"" + script + "\" -Root \"" + root + "\""));
        if (builder.start().waitFor() != 0) throw new IOException("Could not start " + script);
    }

    private Status readStatusFile() {
        Path file = work.resolve("status.json");
        if (!Files.exists(file)) return null;
        try {
            JsonNode json = MAPPER.readTree(Files.readString(file));
            // A failure says nothing about a version that came out since
            UpdateService.Release newer = updates.newer();
            if (json.path("state").asText().equals("failed")
                    && (newer == null || !newer.version().equals(json.path("version").asText()))) return IDLE;
            return new Status(json.path("state").asText("idle"), json.path("message").asText());
        } catch (IOException e) {
            // The script is writing it at this moment
            return new Status("installing", "");
        }
    }

    private boolean isScriptRunning() {
        Path lock = work.resolve("lock");
        if (!Files.exists(lock)) return false;
        try (FileChannel ignored = FileChannel.open(lock, StandardOpenOption.WRITE)) {
            return false;
        } catch (IOException e) {
            return true;
        }
    }
}
