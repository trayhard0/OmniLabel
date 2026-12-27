package com.hackathon.backend.dto;

public record EmailAuditDto(
        String id,
        String sender,
        String subject,
        boolean isMatch,
        double score,
        String source,      // "cached", "ignored", "label-lr", "zero-shot"
        String details
) {}
