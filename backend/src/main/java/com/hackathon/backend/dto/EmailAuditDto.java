package com.hackathon.backend.dto;

public record EmailAuditDto(
        String id,
        String sender,
        String subject,
        boolean isMatch,
        double latencyMs,
        double confidence,
        String source,      // "cached", "sentence-transformer"
        String details
) {
    public EmailAuditDto(
            String id,
            String sender,
            String subject,
            boolean isMatch,
            double latencyMs,
            String source,
            String details
    ) {
        this(id, sender, subject, isMatch, latencyMs, isMatch ? 0.95 : 0.50, source, details);
    }
}
