package com.attendance.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;

/**
 * Per-person, per-day tally of how many captured faces were dropped because they matched this
 * excluded person. Kept so the Excluded people cards can show "excluded today" and "last 7 days"
 * without scanning an event log, and so the figures survive a restart. One row per (person, day).
 */
@Entity
@Table(name = "face_exclusion_hits",
        uniqueConstraints = @UniqueConstraint(name = "uq_face_exclusion_hit",
                columnNames = {"person_id", "hit_day"}),
        indexes = @Index(name = "idx_face_exclusion_hit_day", columnList = "hit_day"))
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FaceExclusionHit {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "person_id", nullable = false)
    private Long personId;

    @Column(name = "hit_day", nullable = false)
    private LocalDate hitDay;

    @Column(name = "hit_count", nullable = false)
    private long hitCount;
}
