package com.omnilabel.backend.repository;

import com.omnilabel.backend.model.GmailMember;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Set;

public interface GmailMemberRepository extends JpaRepository<GmailMember, Long> {

    @Query("select m.emailId from GmailMember m where m.smartLabelId = :labelId")
    Set<String> findEmailIds(@Param("labelId") Long labelId);

    @Transactional
    @Modifying
    @Query("delete from GmailMember m where m.smartLabelId = :labelId")
    void deleteByLabel(@Param("labelId") Long labelId);

    @Transactional
    @Modifying
    @Query("delete from GmailMember m where m.smartLabelId = :labelId and m.emailId in :ids")
    void deleteMembers(@Param("labelId") Long labelId, @Param("ids") Collection<String> ids);
}
