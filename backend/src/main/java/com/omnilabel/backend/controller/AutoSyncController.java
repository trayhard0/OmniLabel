package com.omnilabel.backend.controller;

import com.omnilabel.backend.dto.AutoSyncDto;
import com.omnilabel.backend.service.AutoSyncService;
import com.omnilabel.backend.service.WindowsStartup;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auto-sync")
public class AutoSyncController {

    public record Update(boolean enabled) {}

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
                AutoSyncService.intervalMinutes(), startup.isEnabled());
    }

    @PutMapping
    public AutoSyncDto set(@RequestBody Update update) {
        autoSync.setEnabled(update.enabled());
        startup.setEnabled(update.enabled());
        return get();
    }
}
