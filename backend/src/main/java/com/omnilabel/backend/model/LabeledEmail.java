package com.omnilabel.backend.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.ColumnDefault;

import java.time.Instant;

@Entity
@Table(
        name = "labeled_emails",
        uniqueConstraints = @UniqueConstraint(name = "uk_email_smart_label", columnNames = {"email_id", "smart_label_id"})
)
@Getter
@Setter
@NoArgsConstructor
public class LabeledEmail {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long recordId;

    /** Gmail message ID (e.g. 19253457a8dfb012) */
    @Column(name = "email_id", nullable = false)
    private String id;

    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "smart_label_id", nullable = false)
    private SmartLabel smartLabel;

    private String sender;

    private String subject;

    @Column(columnDefinition = "TEXT")
    private String snippet;

    private Instant emailDate;

    private float confidence;

    private String classificationSource;

    private boolean isUserCorrected = false;

    private boolean isExample = false;

    /**
     * True once Gmail has accepted the label. Until then a missing label in Gmail means our
     * request has not gone through, not that the user removed it. Rows from before this column
     * existed default to true.
     */
    @Column(nullable = false)
    @ColumnDefault("true")
    private boolean gmailTagged = false;

    private Instant labeledAt = Instant.now();

    public LabeledEmail(String id, SmartLabel smartLabel, String sender, String subject,
                        String snippet, Instant emailDate, float confidence, String classificationSource) {
        this.id = id;
        this.smartLabel = smartLabel;
        this.sender = sender;
        this.subject = subject;
        this.snippet = snippet;
        this.emailDate = emailDate;
        this.confidence = confidence;
        this.classificationSource = classificationSource;
        this.labeledAt = Instant.now();
    }
}


