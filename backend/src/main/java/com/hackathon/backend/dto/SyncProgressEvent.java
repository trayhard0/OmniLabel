package com.hackathon.backend.dto;

import java.util.List;

public record SyncProgressEvent(
        String type,              // "init", "progress", "complete", "error"
        int evaluated,
        int matched,
        int targetMatches,
        String currentSubject,
        String currentSender,
        boolean isMatch,
        double latencyMs,
        double confidence,
        String source,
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
            String message
    ) {
        this(type, evaluated, matched, targetMatches, currentSubject, currentSender, isMatch, latencyMs, confidence, source, message, null, 0, 0, null);
    }
}
