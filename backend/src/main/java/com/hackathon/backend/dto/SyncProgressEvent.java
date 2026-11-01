package com.hackathon.backend.dto;

import java.util.List;

public record SyncProgressEvent(
        String type,              // "init", "progress", "trained", "complete", "error"
        int evaluated,
        int matched,
        int targetMatches,
        String currentSubject,
        String currentSender,
        boolean isMatch,
        double latencyMs,
        double confidence,
        String source,
        boolean isTrained,
        int modelVersion,
        int totalSamples,
        String message,
        List<EmailAuditDto> audit,
        int queryMatchCount,
        int fallbackCount,
        String queryWarning
) {
    public SyncProgressEvent(
            String type,
            int evaluated,
            int matched,
            int targetMatches,
            String currentSubject,
            String currentSender,
            boolean isMatch,
            double latencyMs,
            double confidence,
            String source,
            boolean isTrained,
            int modelVersion,
            int totalSamples,
            String message,
            List<EmailAuditDto> audit
    ) {
        this(type, evaluated, matched, targetMatches, currentSubject, currentSender, isMatch, latencyMs, confidence, source, isTrained, modelVersion, totalSamples, message, audit, 0, 0, null);
    }

    public SyncProgressEvent(
            String type,
            int evaluated,
            int matched,
            int targetMatches,
            String currentSubject,
            String currentSender,
            boolean isMatch,
            double latencyMs,
            double confidence,
            String source,
            boolean isTrained,
            int modelVersion,
            int totalSamples,
            String message
    ) {
        this(type, evaluated, matched, targetMatches, currentSubject, currentSender, isMatch, latencyMs, confidence, source, isTrained, modelVersion, totalSamples, message, null, 0, 0, null);
    }

    public SyncProgressEvent(
            String type,
            int evaluated,
            int matched,
            int targetMatches,
            String currentSubject,
            String currentSender,
            boolean isMatch,
            double latencyMs,
            String source,
            boolean isTrained,
            int modelVersion,
            int totalSamples,
            String message
    ) {
        this(type, evaluated, matched, targetMatches, currentSubject, currentSender, isMatch, latencyMs, isMatch ? 0.95 : 0.50, source, isTrained, modelVersion, totalSamples, message, null, 0, 0, null);
    }

    public SyncProgressEvent(
            String type,
            int evaluated,
            int matched,
            int targetMatches,
            String currentSubject,
            String currentSender,
            boolean isMatch,
            double latencyMs,
            String source,
            boolean isTrained,
            int modelVersion,
            int totalSamples,
            String message,
            List<EmailAuditDto> audit
    ) {
        this(type, evaluated, matched, targetMatches, currentSubject, currentSender, isMatch, latencyMs, isMatch ? 0.95 : 0.50, source, isTrained, modelVersion, totalSamples, message, audit, 0, 0, null);
    }
}
