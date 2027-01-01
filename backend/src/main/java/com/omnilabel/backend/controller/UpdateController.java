package com.omnilabel.backend.controller;

import com.omnilabel.backend.service.UpdateInstaller;
import com.omnilabel.backend.service.UpdateService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/update")
public class UpdateController {

    /** version and url are null when there is no newer version, and current is null when running from source. */
    public record Update(String current, String version, String url, boolean canInstall, String state, String message) {}

    private final UpdateService updates;
    private final UpdateInstaller installer;

    public UpdateController(UpdateService updates, UpdateInstaller installer) {
        this.updates = updates;
        this.installer = installer;
    }

    @GetMapping
    public Update get() {
        UpdateService.Release newer = updates.newer();
        UpdateInstaller.Status status = installer.status();
        return new Update(updates.current(),
                newer == null ? null : newer.version(),
                newer == null ? null : "https://github.com/trayhard0/OmniLabel/releases/tag/v" + newer.version(),
                newer != null && newer.sha256() != null,
                status.state(), status.message());
    }

    @PostMapping
    public Update install() {
        try {
            installer.start();
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
        return get();
    }
}
