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
        long emailCount,
        Instant createdAt
) {}
