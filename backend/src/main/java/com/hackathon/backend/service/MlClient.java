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
            boolean is_trained,
            int total_samples,
            int positive_samples,
            int negative_samples,
            int model_version,
            int latency_ms
    ) {}

    public record FeedbackResponse(
            String status,
            String label_id,
            int total_samples,
            boolean retrained,
            int model_version
    ) {}

    public ClassifyResponse classify(String labelId, String categoryPrompt, String sender, String subject, String snippet) {
        return classify(labelId, categoryPrompt, sender, subject, snippet, false);
    }

    public ClassifyResponse classify(String labelId, String categoryPrompt, String sender, String subject, String snippet, boolean useLinearClassifier) {
        try {
            var payload = MAPPER.writeValueAsString(new ClassifyPayload(
                    labelId, categoryPrompt,
                    sender != null ? sender : "",
                    subject != null ? subject : "",
                    snippet != null ? snippet : "",
                    !useLinearClassifier // force_transformer is false when using linear classifier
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
        return new ClassifyResponse(false, 0.0f, "fallback-error", false, 0, 0, 0, 0, 0);
    }

    public void resetLabelData(String labelId) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(mlServiceUrl + "/clear/" + labelId))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(10))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();

            HTTP.sendAsync(req, HttpResponse.BodyHandlers.discarding());
            log.info("Sent clear command to ML service for label {}", labelId);
        } catch (Exception e) {
            log.warn("Failed to reset ML service data for {}: {}", labelId, e.getMessage());
        }
    }

    public void resetAllData() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(mlServiceUrl + "/clear-all"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(10))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();

            HTTP.send(req, HttpResponse.BodyHandlers.discarding());
            log.info("Sent clear-all command to ML service (wiped all models & datasets)");
        } catch (Exception e) {
            log.warn("Failed to reset all ML service data: {}", e.getMessage());
        }
    }

    public void triggerTraining(String labelId) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(mlServiceUrl + "/train/" + labelId))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();

            HTTP.sendAsync(req, HttpResponse.BodyHandlers.discarding());
            log.info("Triggered post-sync retraining for label {}", labelId);
        } catch (Exception e) {
            log.warn("Failed to trigger post-sync retraining for {}: {}", labelId, e.getMessage());
        }
    }

    public void sendFeedback(String labelId, String sender, String subject, String snippet, boolean isMatch, boolean isUserCorrection) {
        try {
            var payload = MAPPER.writeValueAsString(new FeedbackPayload(
                    labelId,
                    sender != null ? sender : "",
                    subject != null ? subject : "",
                    snippet != null ? snippet : "",
                    isMatch,
                    isUserCorrection
            ));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(mlServiceUrl + "/feedback"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(15))
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();

            HTTP.sendAsync(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            log.warn("Failed to send feedback to ML service: {}", e.getMessage());
        }
    }

    private record ClassifyPayload(String label_id, String category_prompt, String sender, String subject, String snippet, boolean force_transformer) {}
    private record FeedbackPayload(String label_id, String sender, String subject, String snippet, boolean is_match, boolean is_user_correction) {}
}

