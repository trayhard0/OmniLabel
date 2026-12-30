package com.omnilabel.backend.dto;

import java.time.Instant;

public record AutoSyncDto(
        boolean enabled,
        boolean running,
        /** off, waiting, ok, retrying or sign-in-needed */
        String status,
        String message,
        Instant lastSuccessAt,
        /** Goes up whenever a run adds or removes a label, so the page knows to reload. */
        long changes,
        int intervalMinutes,
        String dailyAt,
        Instant nextCheckAt,
        boolean startsWithWindows
) {}
