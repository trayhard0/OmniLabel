package com.omnilabel.backend.dto;

import java.time.Instant;

public record SmartLabelDto(
        Long id,
        String slug,
        String name,
        String gmailLabelName,
        String icon,
        String prompt,
        String gmailQuery,
        long emailCount,
        int modelVersion,
        long positiveCount,
        long exampleCount,
        long confirmedCount,
        long unlabelCount,
        boolean usesTrainedModel,
        Instant createdAt
) {}
