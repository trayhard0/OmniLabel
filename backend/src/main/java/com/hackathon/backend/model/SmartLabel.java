package com.hackathon.backend.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "smart_labels")
@Getter
@Setter
@NoArgsConstructor
public class SmartLabel {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private String slug;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String gmailLabelName;

    private String icon;

    @Column(columnDefinition = "TEXT")
    private String prompt;

    @Column(columnDefinition = "TEXT")
    private String gmailQuery;

    private boolean isTrained = false;

    private int sampleCount = 0;

    private int modelVersion = 0;

    private Instant lastTrainedAt;

    private Instant createdAt = Instant.now();

    @JsonIgnore
    @OneToMany(mappedBy = "smartLabel", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<LabeledEmail> emails = new ArrayList<>();

    public void setName(String name) {
        this.name = name;
        this.gmailLabelName = name;
    }

    public String getGmailLabelName() {
        return (this.name != null && !this.name.isBlank()) ? this.name : this.gmailLabelName;
    }

    public SmartLabel(String slug, String name, String gmailLabelName, String icon, String prompt, String gmailQuery) {
        this.slug = slug;
        this.name = name;
        this.gmailLabelName = (name != null && !name.isBlank()) ? name : gmailLabelName;
        this.icon = icon;
        this.prompt = prompt;
        this.gmailQuery = gmailQuery;
        this.createdAt = Instant.now();
    }
}

