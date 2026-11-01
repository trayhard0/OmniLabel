package com.hackathon.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

@Service
public class MlClient {

    private static final Logger log = LoggerFactory.getLogger(MlClient.class);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Value("${ml.service.url:http://localhost:8000}")
    private String mlServiceUrl;

    public record ClassifyResponse(
            boolean is_match,
            float confidence,
            String source,
            int latency_ms
    ) {}

    public ClassifyResponse classify(String labelId, String categoryPrompt, String sender, String subject, String snippet) {
        try {
            var payload = MAPPER.writeValueAsString(new ClassifyPayload(
                    labelId != null ? labelId : "",
                    categoryPrompt != null ? categoryPrompt : "",
                    sender != null ? sender : "",
                    subject != null ? subject : "",
                    snippet != null ? snippet : ""
            ));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(mlServiceUrl + "/classify"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();

            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                return MAPPER.readValue(resp.body(), ClassifyResponse.class);
            }
            log.warn("ML service classify returned HTTP {}: {}", resp.statusCode(), resp.body());
        } catch (Exception e) {
            log.warn("ML service classify failed ({}), falling back to false", e.getMessage());
        }
        return new ClassifyResponse(false, 0.0f, "fallback-error", 0);
    }

    private record ClassifyPayload(String label_id, String category_prompt, String sender, String subject, String snippet) {}
}
