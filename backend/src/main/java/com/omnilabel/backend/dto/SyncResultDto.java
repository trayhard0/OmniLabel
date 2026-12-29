package com.omnilabel.backend.dto;

public record SyncResultDto(
        int fetched,
        int evaluated,
        int matched,
        int alreadyStored,
        int failed
) {}
