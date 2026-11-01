package com.hackathon.backend.config;

import com.hackathon.backend.model.SmartLabel;
import com.hackathon.backend.repository.SmartLabelRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class DatabaseSeeder implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(DatabaseSeeder.class);
    private final SmartLabelRepository smartLabelRepository;

    public DatabaseSeeder(SmartLabelRepository smartLabelRepository) {
        this.smartLabelRepository = smartLabelRepository;
    }

    @Override
    public void run(String... args) {
        if (smartLabelRepository.count() == 0) {
            log.info("Database is empty. Seeding the 4 default presets: Jobs, Orders, Appointments, School...");

            List<SmartLabel> presets = com.hackathon.backend.service.LabelSyncService.ORIGINAL_PRESETS.stream()
                    .map(p -> new SmartLabel(p.slug(), p.name(), p.name(), p.icon(), p.prompt(), p.gmailQuery()))
                    .toList();

            smartLabelRepository.saveAll(presets);
            log.info("Successfully seeded 4 smart label presets.");
        } else {
            // Align any existing labels so gmailLabelName always identically matches category name
            for (SmartLabel sl : smartLabelRepository.findAll()) {
                if (!sl.getName().equals(sl.getGmailLabelName())) {
                    log.info("Aligning label '{}' gmailLabelName from '{}' to '{}'", sl.getName(), sl.getGmailLabelName(), sl.getName());
                    sl.setGmailLabelName(sl.getName());
                    smartLabelRepository.save(sl);
                }
            }
        }
    }
}



