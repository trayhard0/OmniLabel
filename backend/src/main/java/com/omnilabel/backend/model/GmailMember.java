package com.omnilabel.backend.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * An email last seen under a label in Gmail. An email that appears there without being listed here
 * and without having been labeled by us must have been labeled by the user.
 */
@Entity
@Table(name = "gmail_members", indexes = @Index(name = "ix_gmail_members_label", columnList = "smart_label_id"))
@Getter
@NoArgsConstructor
public class GmailMember {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "smart_label_id", nullable = false)
    private Long smartLabelId;

    @Column(name = "email_id", nullable = false)
    private String emailId;

    public GmailMember(Long smartLabelId, String emailId) {
        this.smartLabelId = smartLabelId;
        this.emailId = emailId;
    }
}
