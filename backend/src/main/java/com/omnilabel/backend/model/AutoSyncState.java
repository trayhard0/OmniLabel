package com.omnilabel.backend.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** The single saved row behind automatic sync. */
@Entity
@Table(name = "auto_sync_state")
@Getter
@Setter
@NoArgsConstructor
public class AutoSyncState {

    public static final long ID = 1L;

    @Id
    private Long id = ID;

    private boolean enabled = false;

    /** Every email received before this moment has been checked. Only moves after a clean run. */
    private Instant syncedThrough;

    private Instant lastSuccessAt;
}
