package com.omnilabel.backend.dto;

import java.time.Instant;

public record TrainingStatsDto(
        Long labelId,
        int modelVersion,
        Instant lastTrainedAt,
        long exampleCount,
        long confirmedCount,
        long totalPositives,
        long unlabelCount,
        int designK,
        int cliffTarget,
        boolean usesTrainedModel
) {}
