package com.hackathon.backend.repository;

import com.hackathon.backend.model.CachedEmail;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface CachedEmailRepository extends JpaRepository<CachedEmail, String> {
}

