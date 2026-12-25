package com.attendance.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * One reference face sample (photo + InsightFace embedding) of an excluded person
 * ({@link FaceExclusionPerson}). Mirrors {@link EmployeeFaceSample} but for the exclusion gallery:
 * several photos per person, compared against every captured face so a guard in front of the
 * cameras is dropped instead of filling the face library.
 *
 * <p>The embedding is stored as little-endian float bytes, L2-normalized (see
 * {@link com.attendance.service.insightface.EmbeddingCodec}). Photos live under
 * {@code faces/excluded/person_{id}/}.
 */
@Entity
@Table(name = "face_exclusion_samples",
        indexes = @Index(name = "idx_face_exclusion_sample_person", columnList = "person_id"))
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FaceExclusionSample {

    /** Where an exclusion sample came from. */
    public enum Source {
        /** A photo uploaded by an administrator. */
        UPLOADED,
        /** A camera capture an administrator marked as an excluded person. */
        FROM_CAPTURE
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Owning excluded person's database id. */
    @Column(name = "person_id", nullable = false)
    private Long personId;

    @Enumerated(EnumType.STRING)
    @Column(name = "source", nullable = false, length = 24)
    private Source source;

    /** Public URL of the sample photo ({@code /faces/excluded/...}). */
    @Column(name = "image_url", length = 512)
    private String imageUrl;

    /** L2-normalized embedding, little-endian 4 bytes per float. */
    @Column(name = "embedding", length = 8192, nullable = false)
    private byte[] embedding;

    @Column(name = "dim")
    private Integer dim;

    /** InsightFace model that produced the embedding (e.g. buffalo_l). */
    @Column(name = "model", length = 64)
    private String model;

    @Column(name = "det_score")
    private Double detScore;

    /** 0..1 overall quality (see FaceQuality#score). */
    @Column(name = "quality_score")
    private Double qualityScore;

    /** For FROM_CAPTURE samples: the camera photo / capture it came from. */
    @Column(name = "source_capture_id")
    private Long sourceCaptureId;

    /** Login name of the user who added it, when known. */
    @Column(name = "created_by", length = 128)
    private String createdBy;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
