package com.omnilabel.backend.service;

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
import java.util.Map;

@Service
public class MlClient {

    private static final Logger log = LoggerFactory.getLogger(MlClient.class);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Value("${ml.service.url:http://127.0.0.1:8766}")
    private String mlServiceUrl;

    public static class LabelNotTrainedException extends RuntimeException {
        public LabelNotTrainedException(String labelId) {
            super("Label not trained in ML service: " + labelId);
        }
    }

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
            double effective_score,
            double raw_similarity,
            double negative_similarity,
            boolean is_noise
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BatchClassifyResponse(
            List<BatchItemResult> results,
            int batch_size,
            double embed_and_score_ms
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TrainLabelResponse(
            String label_id,
            int version,
            boolean applied,
            int positives,
            int negatives,
            double train_ms,
            int explicit_negatives_kept,
            int sampled_negatives_kept,
            int sampled_negatives_dropped,
            int other_label_negatives_added,
            int other_label_negatives_dropped
    ) {
        public TrainLabelResponse(String label_id, int version, boolean applied, int positives, int negatives, double train_ms) {
            this(label_id, version, applied, positives, negatives, train_ms, 0, 0, 0, 0, 0);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TrainedItemResult(
            String id,
            boolean is_match,
            double score
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TrainedClassifyResponse(
            String label_id,
            int version,
            List<TrainedItemResult> results,
            int batch_size,
            double threshold_used,
            double embed_and_score_ms
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MultiLabelClassifyResponse(
            Map<String, List<TrainedItemResult>> results_by_label,
            List<String> missing_label_ids,
            int batch_size,
            double threshold_used,
            double embed_and_score_ms
    ) {}

    public TrainLabelResponse trainLabel(
            String labelId,
            List<EmailBatchItem> positives,
            List<EmailBatchItem> negatives,
            int version
    ) {
        return trainLabel(labelId, positives, negatives, Collections.emptyList(), Collections.emptyList(), version);
    }

    public TrainLabelResponse trainLabel(
            String labelId,
            List<EmailBatchItem> positives,
            List<EmailBatchItem> explicitNegatives,
            List<EmailBatchItem> sampledNegatives,
            List<EmailBatchItem> otherLabelExamples,
            int version
    ) {
        try {
            var payload = MAPPER.writeValueAsString(new TrainLabelPayload(
                    labelId,
                    positives,
                    Collections.emptyList(),
                    explicitNegatives,
                    sampledNegatives,
                    otherLabelExamples,
                    version
            ));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(mlServiceUrl + "/train-label"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                return MAPPER.readValue(resp.body(), TrainLabelResponse.class);
            }
            throw new IllegalStateException("ML service train-label returned HTTP " + resp.statusCode() + ": " + resp.body());
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new IllegalStateException("ML service train-label failed: " + e.getMessage(), e);
        }
    }

    public TrainedClassifyResponse classifyTrained(String labelId, List<EmailBatchItem> items) {
        if (items == null || items.isEmpty()) {
            return new TrainedClassifyResponse(labelId, 0, Collections.emptyList(), 0, 0.0, 0.0);
        }
        try {
            var payload = MAPPER.writeValueAsString(new TrainedClassifyPayload(labelId, items));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(mlServiceUrl + "/classify-trained"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 404) {
                throw new LabelNotTrainedException(labelId);
            }
            if (resp.statusCode() == 200) {
                return MAPPER.readValue(resp.body(), TrainedClassifyResponse.class);
            }
            throw new IllegalStateException("ML service classify-trained returned HTTP " + resp.statusCode() + ": " + resp.body());
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new IllegalStateException("ML service classify-trained failed: " + e.getMessage(), e);
        }
    }

    public MultiLabelClassifyResponse classifyTrainedBatch(List<String> labelIds, List<EmailBatchItem> items) {
        if (items == null || items.isEmpty() || labelIds == null || labelIds.isEmpty()) {
            return new MultiLabelClassifyResponse(Collections.emptyMap(), Collections.emptyList(), 0, 0.0, 0.0);
        }
        try {
            var payload = MAPPER.writeValueAsString(new MultiLabelClassifyPayload(labelIds, items));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(mlServiceUrl + "/classify-trained-batch"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                return MAPPER.readValue(resp.body(), MultiLabelClassifyResponse.class);
            }
            throw new IllegalStateException("ML service classify-trained-batch returned HTTP " + resp.statusCode() + ": " + resp.body());
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new IllegalStateException("ML service classify-trained-batch failed: " + e.getMessage(), e);
        }
    }

    /** Forget the embeddings saved for the user's emails. Part of a full reset. */
    public void clearSavedEmbeddings() {
        try {
            HttpRequest req = HttpRequest.newBuilder().uri(URI.create(mlServiceUrl + "/saved-embeddings"))
                    .timeout(Duration.ofSeconds(10)).DELETE().build();
            int status = HTTP.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status != 200) log.warn("Saved embeddings were not cleared: HTTP {}", status);
        } catch (Exception e) {
            log.warn("Saved embeddings were not cleared: {}", e.toString());
        }
    }

    public BatchClassifyResponse classifyBatchWithTiming(String labelId, String categoryPrompt, List<EmailBatchItem> items) {
        if (items == null || items.isEmpty()) {
            return new BatchClassifyResponse(Collections.emptyList(), 0, 0.0);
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
                return MAPPER.readValue(resp.body(), BatchClassifyResponse.class);
            }
            log.warn("ML service classify-batch returned HTTP {}: {}", resp.statusCode(), resp.body());
        } catch (Exception e) {
            log.warn("ML service classify-batch failed ({})", e.getMessage());
        }
        List<BatchItemResult> fallback = items.stream()
                .map(it -> new BatchItemResult(it.id(), false, 0.0, 0.0, 0.0, false))
                .toList();
        return new BatchClassifyResponse(fallback, 0, 0.0);
    }

    public List<BatchItemResult> classifyBatch(String labelId, String categoryPrompt, List<EmailBatchItem> items) {
        return classifyBatchWithTiming(labelId, categoryPrompt, items).results();
    }

    private record BatchClassifyPayload(String label_id, String category_prompt, List<EmailBatchItem> emails) {}
    private record TrainLabelPayload(
            String label_id,
            List<EmailBatchItem> positives,
            List<EmailBatchItem> negatives,
            List<EmailBatchItem> explicit_negatives,
            List<EmailBatchItem> sampled_negatives,
            List<EmailBatchItem> other_label_examples,
            int version
    ) {}
    private record TrainedClassifyPayload(String label_id, List<EmailBatchItem> emails) {}
    private record MultiLabelClassifyPayload(List<String> label_ids, List<EmailBatchItem> emails) {}
}
