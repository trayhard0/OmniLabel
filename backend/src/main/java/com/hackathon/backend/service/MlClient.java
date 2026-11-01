package com.hackathon.backend.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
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
import java.util.Collections;
import java.util.List;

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

    public record EmailBatchItem(
            String id,
            String sender,
            String subject,
            String snippet,
            boolean is_promotional
    ) {
        public EmailBatchItem(String id, String sender, String subject, String snippet) {
            this(id, sender, subject, snippet, false);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BatchItemResult(
            String id,
            boolean is_match,
            float confidence,
            String source,
            double latency_ms,
            double raw_similarity,
            double negative_similarity,
            boolean is_noise,
            double promo_affinity,
            double state_bias
    ) {
        public BatchItemResult(String id, boolean is_match, float confidence, String source,
                               double latency_ms, double raw_similarity, double negative_similarity, boolean is_noise) {
            this(id, is_match, confidence, source, latency_ms, raw_similarity, negative_similarity, is_noise, 0.0, 0.0);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BatchClassifyResponse(
            List<BatchItemResult> results,
            int batch_latency_ms,
            int batch_size
    ) {}

    public ClassifyResponse classify(String labelId, String categoryPrompt, String sender, String subject, String snippet) {
        return classify(labelId, categoryPrompt, sender, subject, snippet, false);
    }

    public ClassifyResponse classify(String labelId, String categoryPrompt, String sender, String subject, String snippet, boolean isPromotional) {
        try {
            var payload = MAPPER.writeValueAsString(new ClassifyPayload(
                    labelId != null ? labelId : "",
                    categoryPrompt != null ? categoryPrompt : "",
                    sender != null ? sender : "",
                    subject != null ? subject : "",
                    snippet != null ? snippet : "",
                    isPromotional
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

    public List<BatchItemResult> classifyBatch(String labelId, String categoryPrompt, List<EmailBatchItem> items) {
        if (items == null || items.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            var payload = MAPPER.writeValueAsString(new BatchClassifyPayload(
                    labelId != null ? labelId : "",
                    categoryPrompt != null ? categoryPrompt : "",
                    items
            ));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(mlServiceUrl + "/classify-batch"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();

            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                BatchClassifyResponse batchResp = MAPPER.readValue(resp.body(), BatchClassifyResponse.class);
                if (batchResp.results() != null) {
                    return batchResp.results();
                }
            }
            log.warn("ML service classify-batch returned HTTP {}: {}", resp.statusCode(), resp.body());
        } catch (Exception e) {
            log.warn("ML service classify-batch failed ({}), falling back to defaults: {}", e.getMessage(), e);
        }

        return items.stream()
                .map(it -> new BatchItemResult(it.id(), false, 0.0f, "fallback-error", 0.0, 0.0, 0.0, false))
                .toList();
    }

    private record ClassifyPayload(String label_id, String category_prompt, String sender, String subject, String snippet, boolean is_promotional) {}
    private record BatchClassifyPayload(String label_id, String category_prompt, List<EmailBatchItem> emails) {}
}
