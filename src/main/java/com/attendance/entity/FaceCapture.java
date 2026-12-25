package com.attendance.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * One face picture captured by a camera. Every face event with a picture lands here;
 * rows (and their image files) are deleted once they are older than the configured
 * retention (24 hours by default). A capture that has been turned into an employee
 * is kept as long as any other capture — the enrolled photo is copied to the
 * employee's own persistent file at enrollment time.
 */
@Entity
@Table(name = "face_captures", indexes = {
        @Index(name = "idx_face_capture_expires", columnList = "expires_at"),
        @Index(name = "idx_face_capture_captured", columnList = "captured_at")
})
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FaceCapture {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Camera that took the picture. */
    @Column(name = "camera_id")
    private Long cameraId;

    @Column(name = "camera_name")
    private String cameraName;

    /** Public URL path of the stored JPEG (served from the face storage dir). */
    @Column(name = "image_url")
    private String imageUrl;

    /** Employee matched by the camera (certificateNumber / PID), when known. */
    @Column(name = "matched_employee_id")
    private String matchedEmployeeId;

    @Column(name = "matched_employee_name")
    private String matchedEmployeeName;

    /** Person name reported by the camera event, if any. */
    @Column(name = "person_name")
    private String personName;

    private Double similarity;

    /**
     * Which recognizer looked at this capture: {@code CAMERA} (default, Hikvision) or
     * {@code INSIGHTFACE} (the fallback layer that produced an uncertain suggestion below).
     */
    @Column(name = "recognition_source")
    private String recognitionSource;

    /** For an uncertain InsightFace match: the suggested employee's business id, awaiting review. */
    @Column(name = "candidate_employee_id")
    private String candidateEmployeeId;

    /** For an uncertain InsightFace match: the suggested employee's name. */
    @Column(name = "candidate_employee_name")
    private String candidateEmployeeName;

    /** For an uncertain InsightFace match: the cosine similarity (0..1) of the suggestion. */
    @Column(name = "candidate_score")
    private Double candidateScore;

    /**
     * Why this capture needs a human decision, for the reviewer: e.g. the score was below the
     * automatic threshold, it was too close to another employee, or the camera and InsightFace
     * disagreed.
     */
    @Column(name = "match_note", length = 500)
    private String matchNote;

    /**
     * A second plausible employee for the reviewer to choose instead of the candidate: the
     * runner-up when two people scored close, or InsightFace's pick when it disagreed with the camera.
     */
    @Column(name = "alternative_employee_id")
    private String alternativeEmployeeId;

    @Column(name = "alternative_employee_name")
    private String alternativeEmployeeName;

    @Column(name = "alternative_score")
    private Double alternativeScore;

    /**
     * Review state of this capture. {@code NONE} for ordinary captures; {@code PENDING_REVIEW} for an
     * uncertain InsightFace suggestion awaiting a human decision; {@code CONFIRMED}/{@code REJECTED}
     * once reviewed. Stored as text; null is treated as NONE.
     */
    @Column(name = "review_status")
    @Enumerated(EnumType.STRING)
    private ReviewStatus reviewStatus;

    /**
     * What this capture did to the matched employee's attendance: {@code CHECK_IN},
     * {@code CHECK_OUT} or {@code DUPLICATE}. Null for unrecognised faces, captures still waiting
     * for review, and rows stored before this link existed.
     */
    @Column(name = "attendance_action", length = 20)
    private String attendanceAction;

    @Column(name = "captured_at", nullable = false)
    private LocalDateTime capturedAt;

    /** When this capture becomes eligible for deletion. */
    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (capturedAt == null) {
            capturedAt = now;
        }
    }

    public enum ReviewStatus {
        NONE, PENDING_REVIEW, CONFIRMED, REJECTED
    }
}
