package com.omnilabel.backend.repository;

import com.omnilabel.backend.model.SmartLabel;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Repository
public interface SmartLabelRepository extends JpaRepository<SmartLabel, Long> {
    Optional<SmartLabel> findBySlug(String slug);
    boolean existsBySlug(String slug);
    boolean existsByNameIgnoreCase(String name);
    boolean existsByNameIgnoreCaseAndIdNot(String name, Long id);

    @Query("select l.gmailMembersKnown from SmartLabel l where l.id = :id")
    boolean areGmailMembersKnown(@Param("id") Long id);

    @Transactional
    @Modifying
    @Query("update SmartLabel l set l.gmailMembersKnown = :known where l.id = :id")
    void setGmailMembersKnown(@Param("id") Long id, @Param("known") boolean known);
}

