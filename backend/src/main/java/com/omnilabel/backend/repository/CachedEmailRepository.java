package com.omnilabel.backend.repository;

import com.omnilabel.backend.model.CachedEmail;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface CachedEmailRepository extends JpaRepository<CachedEmail, String> {
}

