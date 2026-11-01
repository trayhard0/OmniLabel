package com.hackathon.backend.repository;

import com.hackathon.backend.model.IgnoredEmail;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface IgnoredEmailRepository extends JpaRepository<IgnoredEmail, Long> {
    boolean existsByEmailIdAndSmartLabelId(String emailId, Long smartLabelId);
    List<IgnoredEmail> findBySmartLabelId(Long smartLabelId);
    void deleteBySmartLabelId(Long smartLabelId);
}

