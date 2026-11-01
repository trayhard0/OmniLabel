package com.hackathon.backend.dto;

public record SyncResultDto(
        int fetched,
        int evaluated,
        int matched,
        int alreadyStored,
        boolean isTrained,
        int totalSamples,
        int modelVersion
) {}

