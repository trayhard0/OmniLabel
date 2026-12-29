package com.omnilabel.backend.repository;

import com.omnilabel.backend.model.LabeledEmail;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface LabeledEmailRepository extends JpaRepository<LabeledEmail, Long> {
    List<LabeledEmail> findBySmartLabelIdOrderByEmailDateDesc(Long smartLabelId);
    Optional<LabeledEmail> findByIdAndSmartLabelId(String id, Long smartLabelId);
    Optional<LabeledEmail> findFirstById(String id);
    long countBySmartLabelId(Long smartLabelId);
    boolean existsByIdAndSmartLabelId(String id, Long smartLabelId);
    void deleteByIdAndSmartLabelId(String id, Long smartLabelId);
}


