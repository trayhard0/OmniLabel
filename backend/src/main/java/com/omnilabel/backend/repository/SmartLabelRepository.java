package com.omnilabel.backend.repository;

import com.omnilabel.backend.model.SmartLabel;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface SmartLabelRepository extends JpaRepository<SmartLabel, Long> {
    Optional<SmartLabel> findBySlug(String slug);
    boolean existsBySlug(String slug);
    boolean existsByNameIgnoreCase(String name);
    boolean existsByNameIgnoreCaseAndIdNot(String name, Long id);
}

