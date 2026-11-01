package com.hackathon.backend.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "cached_emails")
@Getter
@Setter
@NoArgsConstructor
public class CachedEmail {

    @Id
    private String id; // Gmail message ID

    private String sender;
    private String subject;

    @Column(columnDefinition = "TEXT")
    private String snippet;

    private Instant emailDate;

    @Column(name = "is_promotional")
    private Boolean isPromotional = false;

    private Instant cachedAt = Instant.now();

    public CachedEmail(String id, String sender, String subject, String snippet, Instant emailDate) {
        this(id, sender, subject, snippet, emailDate, false);
    }

    public CachedEmail(String id, String sender, String subject, String snippet, Instant emailDate, Boolean isPromotional) {
        this.id = id;
        this.sender = sender;
        this.subject = subject;
        this.snippet = snippet;
        this.emailDate = emailDate;
        this.isPromotional = isPromotional != null ? isPromotional : false;
        this.cachedAt = Instant.now();
    }
}

