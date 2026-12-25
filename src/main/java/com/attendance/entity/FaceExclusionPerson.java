package com.attendance.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * A person who works in front of the cameras (a security guard and the like) whose face should
 * never be treated as an unknown capture, matched to an employee, or learned. Their reference
 * photos live in {@link FaceExclusionSample} and are held in the in-memory exclusion gallery; a
 * captured face similar enough to any of them is dropped before it reaches the face library.
 *
 * <p>This is deliberately separate from employees and from the recognition gallery: an excluded
 * person is not an employee and must never become one automatically.
 */
@Entity
@Table(name = "face_exclusion_persons")
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FaceExclusionPerson {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Human-readable label, e.g. "Guard – Ahmad". */
    @Column(name = "label", nullable = false, length = 160)
    private String label;

    @Column(name = "note", length = 1000)
    private String note;

    /** Login name of the user who created the entry, when known. */
    @Column(name = "created_by", length = 128)
    private String createdBy;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
