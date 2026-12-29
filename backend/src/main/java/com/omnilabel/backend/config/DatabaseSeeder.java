package com.omnilabel.backend.config;

import com.omnilabel.backend.model.SmartLabel;
import com.omnilabel.backend.repository.SmartLabelRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class DatabaseSeeder implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(DatabaseSeeder.class);
    private final SmartLabelRepository smartLabelRepository;
    private final JdbcTemplate jdbcTemplate;

    public DatabaseSeeder(SmartLabelRepository smartLabelRepository, JdbcTemplate jdbcTemplate) {
        this.smartLabelRepository = smartLabelRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(String... args) {
        // Ensure schema matches current per-label LR model (keep model_version & last_trained_at!)
        try {
            jdbcTemplate.execute("ALTER TABLE smart_labels DROP COLUMN IF EXISTS is_trained");
            jdbcTemplate.execute("ALTER TABLE smart_labels DROP COLUMN IF EXISTS sample_count");
            jdbcTemplate.execute("ALTER TABLE smart_labels ADD COLUMN IF NOT EXISTS model_version INT DEFAULT 0");
            jdbcTemplate.execute("ALTER TABLE smart_labels ADD COLUMN IF NOT EXISTS last_trained_at TIMESTAMP");
            jdbcTemplate.execute("UPDATE smart_labels SET model_version = 0 WHERE model_version IS NULL");
            try {
                jdbcTemplate.execute("ALTER TABLE cached_emails ADD COLUMN IF NOT EXISTS is_promotional BOOLEAN DEFAULT FALSE");
                jdbcTemplate.execute("UPDATE cached_emails SET is_promotional = FALSE WHERE is_promotional IS NULL");
                jdbcTemplate.execute("ALTER TABLE labeled_emails ADD COLUMN IF NOT EXISTS is_example BOOLEAN DEFAULT FALSE");
                jdbcTemplate.execute("UPDATE labeled_emails SET is_example = FALSE WHERE is_example IS NULL");
            } catch (Exception ignored) {}
            log.info("Database schema verified.");
        } catch (Exception e) {
            log.warn("Notice during schema check: {}", e.getMessage());
        }

        if (smartLabelRepository.count() == 0) {
            log.info("Database is empty. Seeding the 4 default presets: Jobs, Orders, Appointments, School...");

            List<SmartLabel> presets = com.omnilabel.backend.service.LabelSyncService.ORIGINAL_PRESETS.stream()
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
