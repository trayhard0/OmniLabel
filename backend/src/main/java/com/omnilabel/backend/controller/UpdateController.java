package com.omnilabel.backend.controller;

import com.omnilabel.backend.service.UpdateService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/update")
public class UpdateController {

    /** Both are null when there is no newer version. */
    public record Update(String version, String url) {}

    private final UpdateService updates;

    public UpdateController(UpdateService updates) {
        this.updates = updates;
    }

    @GetMapping
    public Update get() {
        String version = updates.newerVersion();
        return new Update(version,
                version == null ? null : "https://github.com/trayhard0/OmniLabel/releases/tag/v" + version);
    }
}
