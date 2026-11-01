package com.hackathon.backend.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(
        name = "ignored_emails",
        uniqueConstraints = @UniqueConstraint(name = "uk_ignored_email_label", columnNames = {"email_id", "smart_label_id"})
)
@Getter
@Setter
@NoArgsConstructor
public class IgnoredEmail {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "email_id", nullable = false)
    private String emailId;

    @Column(name = "smart_label_id", nullable = false)
    private Long smartLabelId;

    private Instant ignoredAt = Instant.now();

    public IgnoredEmail(String emailId, Long smartLabelId) {
        this.emailId = emailId;
        this.smartLabelId = smartLabelId;
        this.ignoredAt = Instant.now();
    }
}

