package com.omnilabel.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Asks GitHub once a day whether there is a newer release. It only tells the page, and never installs anything. */
@Service
public class UpdateService {

    private static final Logger log = LoggerFactory.getLogger(UpdateService.class);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern VERSION = Pattern.compile("v?(\\d{1,6})\\.(\\d{1,6})\\.(\\d{1,6})");

    private final String latestUrl;
    /** Null when running from source, which has no version and is updated with git. */
    private final int[] current;
    private volatile String newerVersion;
    private Instant lastAnswer = Instant.EPOCH;

    public UpdateService(@Value("${omnilabel.version-file:../version.txt}") String versionFile,
                         @Value("${omnilabel.update-url:https://api.github.com/repos/trayhard0/OmniLabel/releases/latest}") String latestUrl) {
        this.latestUrl = latestUrl;
        this.current = readVersion(Path.of(versionFile));
    }

    /** The newer version's number, such as 1.0.3, or null if there is none that we know of. */
    public String newerVersion() {
        return newerVersion;
    }

    /** Runs often so that a check missed while offline is made up soon, but stops asking for a day after an answer. */
    @Scheduled(fixedDelay = 10 * 60_000)
    void tick() {
        checkIfDue(Instant.now());
    }

    void checkIfDue(Instant now) {
        if (current == null || now.isBefore(lastAnswer.plus(Duration.ofDays(1)))) return;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(latestUrl))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "application/vnd.github+json")
                    .build();
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new IOException("GitHub answered " + response.statusCode());
            int[] latest = parse(MAPPER.readTree(response.body()).path("tag_name").asText());
            if (latest == null) throw new IOException("The latest release has no version number");
            newerVersion = Arrays.compare(latest, current) > 0
                    ? latest[0] + "." + latest[1] + "." + latest[2] : null;
            lastAnswer = now;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // Not worth bothering anyone about, for example when there is no internet
            log.debug("Could not check for a new version: {}", e.toString());
        }
    }

    private static int[] readVersion(Path file) {
        try {
            return Files.exists(file) ? parse(Files.readString(file)) : null;
        } catch (IOException e) {
            log.warn("Could not read {}: {}", file, e.toString());
            return null;
        }
    }

    private static int[] parse(String version) {
        Matcher m = VERSION.matcher(version.strip());
        return m.matches()
                ? new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))}
                : null;
    }
}
