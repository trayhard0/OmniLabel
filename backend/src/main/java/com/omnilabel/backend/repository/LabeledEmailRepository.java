package com.omnilabel.backend.repository;

import com.omnilabel.backend.model.LabeledEmail;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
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

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update LabeledEmail e set e.gmailTagged = :tagged where e.smartLabel.id = :labelId and e.id in :ids")
    void setGmailTagged(@Param("labelId") Long labelId, @Param("ids") Collection<String> ids, @Param("tagged") boolean tagged);
}


