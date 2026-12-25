package com.attendance.repository;

import com.attendance.entity.FaceExclusionHit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

@Repository
public interface FaceExclusionHitRepository extends JpaRepository<FaceExclusionHit, Long> {

    Optional<FaceExclusionHit> findByPersonIdAndHitDay(Long personId, LocalDate hitDay);

    /** Atomic increment of an existing (person, day) row; returns the number of rows changed. */
    @Modifying
    @Query("update FaceExclusionHit h set h.hitCount = h.hitCount + :by "
            + "where h.personId = :personId and h.hitDay = :day")
    int increment(@Param("personId") Long personId, @Param("day") LocalDate day, @Param("by") long by);

    @Query("select coalesce(sum(h.hitCount), 0) from FaceExclusionHit h "
            + "where h.personId = :personId and h.hitDay >= :from")
    long sumForPersonSince(@Param("personId") Long personId, @Param("from") LocalDate from);

    @Query("select coalesce(sum(h.hitCount), 0) from FaceExclusionHit h where h.hitDay = :day")
    long sumForDay(@Param("day") LocalDate day);

    void deleteByPersonId(Long personId);

    List<FaceExclusionHit> findByHitDayBefore(LocalDate day);
}
