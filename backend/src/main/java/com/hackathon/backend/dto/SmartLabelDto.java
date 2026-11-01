package com.hackathon.backend.dto;

import java.time.Instant;

public record SmartLabelDto(
        Long id,
        String slug,
        String name,
        String gmailLabelName,
        String icon,
        String prompt,
        String gmailQuery,
        boolean isTrained,
        int sampleCount,
        int modelVersion,
        long emailCount,
        Instant lastTrainedAt,
        Instant createdAt
) {}

