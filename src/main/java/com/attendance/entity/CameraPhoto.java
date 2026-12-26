package com.attendance.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * One face captured by a camera (known or unknown), archived as a JPEG file on the server
 * (see {@code attendance.camera-photos.dir}). Only the file paths are stored here, never the bytes.
 */
@Entity
@Table(name = "camera_photos",
        uniqueConstraints = @UniqueConstraint(name = "uk_camera_photo_source", columnNames = "source_key"),
        indexes = {
                @Index(name = "idx_camera_photo_capture_time", columnList = "capture_time"),
                @Index(name = "idx_camera_photo_camera", columnList = "camera_id"),
                @Index(name = "idx_camera_photo_employee_code", columnList = "employee_code")
        })
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString(exclude = "employee")
public class CameraPhoto {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Plain id (no FK) so deleting a camera never breaks the archive. */
    @Column(name = "camera_id")
    private Long cameraId;

    @Column(name = "camera_name")
    private String cameraName;

    /**
     * Role of the camera when the photo was archived: CHECK_IN, CHECK_OUT or AUTO. Null for photos
     * archived before this column existed (the camera's current role is used for those).
     */
    @Column(name = "direction_role", length = 20)
    private String directionRole;

    /** Capture time as stamped by the camera (camera clock, app time zone). */
    @Column(name = "capture_time", nullable = false)
    private LocalDateTime captureTime;

    /** True when the camera matched the face to a library person. */
    @Column(name = "known", nullable = false)
    private boolean known;

    @ManyToOne(fetch = FetchType.LAZY, optional = true)
    @JoinColumn(name = "employee_id", nullable = true)
    private Employee employee;

    @Column(name = "person_name")
    private String personName;

    /** Employee.employeeId when resolved, otherwise the camera's certificateNumber. */
    @Column(name = "employee_code")
    private String employeeCode;

    @Column(name = "similarity")
    private Double similarity;

    /**
     * Which recognizer placed a known face: {@code CAMERA}, {@code INSIGHTFACE}, {@code MANUAL}
     * (recorded by hand) or {@code REVIEW} (confirmed in the review queue). Null for unknown faces
     * and for rows written before this column existed (a known face then counts as CAMERA).
     */
    @Column(name = "recognition_source", length = 20)
    private String recognitionSource;

    /** For an unknown face: the employee InsightFace guessed best, even below the match threshold. */
    @Column(name = "insightface_guess_code", length = 64)
    private String insightfaceGuessCode;

    @Column(name = "insightface_guess_name")
    private String insightfaceGuessName;

    /** The guess's cosine score (0..1). */
    @Column(name = "insightface_score")
    private Double insightfaceScore;

    /**
     * Why InsightFace did not match the unknown face: NO_FACE, LOW_QUALITY:&lt;issue&gt;, BELOW_LOW,
     * EMPTY_GALLERY, etc. The main tool for tuning recognition.
     */
    @Column(name = "insightface_reason", length = 64)
    private String insightfaceReason;

    /**
     * True when a user assigned this (unmatched) photo to an employee by hand and recorded their
     * attendance from it on the Camera Photos page. Null for older rows (= false).
     */
    @Column(name = "manual_attendance")
    private Boolean manualAttendance;

    /** Captured snapshot, relative to the archive folder. */
    @Column(name = "snap_path", nullable = false, length = 512)
    private String snapPath;

    /** Enrolled (library) face picture for known faces, relative to the archive folder. */
    @Column(name = "face_path", length = 512)
    private String facePath;

    /** Dedup key: cameraId|snapTime|pid-or-cert-or-snapUrl (SHA-256 hex when too long). */
    @Column(name = "source_key", nullable = false, length = 255)
    private String sourceKey;

    @Column(name = "file_size")
    private Long fileSize;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    /**
     * L2-normalized probe embedding of this capture (little-endian, 4 bytes per float), cached so the
     * bulk jobs ("remove similar", "find other captures", diagnostics) never re-analyse the same photo.
     * Null until the capture is first embedded; {@code embeddingModel} records which model produced it.
     */
    @Column(name = "embedding", length = 8192)
    private byte[] embedding;

    @Column(name = "embedding_model", length = 64)
    private String embeddingModel;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
