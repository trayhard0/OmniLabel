package com.omnilabel.backend.repository;

import com.omnilabel.backend.model.AutoSyncState;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AutoSyncStateRepository extends JpaRepository<AutoSyncState, Long> {
}
