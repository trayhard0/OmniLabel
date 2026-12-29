package com.omnilabel.backend.dto;

import java.time.Instant;

public record LabeledEmailDto(
        String id,
        Long smartLabelId,
        String sender,
        String subject,
        String snippet,
        Instant emailDate,
        float confidence,
        String classificationSource,
        boolean isUserCorrected,
        boolean isExample,
        Instant labeledAt
) {}
