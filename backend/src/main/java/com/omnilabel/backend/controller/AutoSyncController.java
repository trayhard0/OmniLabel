package com.omnilabel.backend.controller;

import com.omnilabel.backend.dto.AutoSyncDto;
import com.omnilabel.backend.service.AutoSyncService;
import com.omnilabel.backend.service.WindowsStartup;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalTime;

@RestController
@RequestMapping("/api/auto-sync")
public class AutoSyncController {

    /** Leave out both schedule fields to keep the saved schedule. */
    public record Update(boolean enabled, Integer intervalMinutes, LocalTime dailyAt) {}

    private final AutoSyncService autoSync;
    private final WindowsStartup startup;

    public AutoSyncController(AutoSyncService autoSync, WindowsStartup startup) {
        this.autoSync = autoSync;
        this.startup = startup;
    }

    @GetMapping
    public AutoSyncDto get() {
        AutoSyncService.Snapshot s = autoSync.snapshot();
        return new AutoSyncDto(s.enabled(), s.running(), s.status(), s.message(), s.lastSuccessAt(), s.changes(),
                s.intervalMinutes(), s.dailyAt() == null ? null : s.dailyAt().toString(), s.nextCheckAt(),
                startup.isEnabled());
    }

    @PutMapping
    public AutoSyncDto set(@RequestBody Update update) {
        Integer minutes = update.intervalMinutes();
        if (minutes != null && (minutes < 10 || minutes > 24 * 60)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose between 10 minutes and 24 hours");
        }
        if (minutes != null || update.dailyAt() != null) {
            autoSync.setSchedule(minutes != null ? minutes : autoSync.snapshot().intervalMinutes(), update.dailyAt());
        }
        autoSync.setEnabled(update.enabled());
        startup.setEnabled(update.enabled());
        return get();
    }
}
