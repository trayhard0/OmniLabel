package com.omnilabel.backend.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * Adds or removes OmniLabel's shortcut in the user's Windows Startup folder. That needs no admin
 * rights, affects only this user, and shows up under Startup apps in Task Manager.
 */
@Component
public class WindowsStartup {

    private static final Logger log = LoggerFactory.getLogger(WindowsStartup.class);

    private final Path shortcut;
    private final Path script;

    public WindowsStartup(
            @Value("${omnilabel.startup-dir:${APPDATA:.}/Microsoft/Windows/Start Menu/Programs/Startup}") String startupDir,
            @Value("${omnilabel.scripts-dir:../scripts}") String scriptsDir) {
        this.shortcut = Path.of(startupDir, "OmniLabel.lnk").toAbsolutePath().normalize();
        this.script = Path.of(scriptsDir, "startup-shortcut.ps1").toAbsolutePath().normalize();
    }

    public boolean isEnabled() {
        return Files.exists(shortcut);
    }

    /** Returns whether Windows will start OmniLabel at login afterwards. */
    public synchronized boolean setEnabled(boolean enabled) {
        try {
            if (!enabled) {
                Files.deleteIfExists(shortcut);
            } else if (System.getProperty("os.name", "").startsWith("Windows") && Files.exists(script)) {
                Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
                        "-File", script.toString(), "-Shortcut", shortcut.toString())
                        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                if (!p.waitFor(30, TimeUnit.SECONDS)) p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Could not update the Windows startup shortcut: {}", e.getMessage());
        }
        return isEnabled();
    }
}
