package com.attendance.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

@Entity
@Table(name = "attendance_records")
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AttendanceRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "employee_id", nullable = false)
    private Employee employee;

    @Column(name = "attendance_date", nullable = false)
    private LocalDate attendanceDate;

    @Column(name = "check_in")
    private LocalDateTime checkIn;

    @Column(name = "check_out")
    private LocalDateTime checkOut;

    @Column(name = "work_hours")
    private Double workHours;

    @Column(name = "status")
    @Enumerated(EnumType.STRING)
    private AttendanceStatus status;

    @Column(name = "device_id")
    private String deviceId;

    @Column(name = "similarity_score")
    private Double similarityScore;

    @Column(name = "face_image_url")
    private String faceImageUrl;

    @Column(name = "direction")
    private String direction;

    /**
     * Camera time of the latest check-in / check-out applied to this record: the last entry while
     * the employee is in work, the check-out once they left. Used to recognise older events that
     * arrive late. Null on rows written before this column existed.
     */
    @Column(name = "last_event_time")
    private LocalDateTime lastEventTime;

    /**
     * Camera time of the entry that put the employee (back) in work: the first check-in, or the
     * latest re-entry after a check-out. Unlike {@link #lastEventTime} it is not moved by repeat
     * sightings at the entrance. Null on rows written before this column existed (use checkIn).
     */
    @Column(name = "last_entry_time")
    private LocalDateTime lastEntryTime;

    /**
     * Which recognizer produced this record: {@code CAMERA} (Hikvision on-device match) or
     * {@code INSIGHTFACE} (the secondary fallback layer). Nullable — historical rows and the
     * camera path may leave it null, which is treated as CAMERA.
     */
    @Column(name = "recognition_source")
    private String recognitionSource;

    @Column(name = "notes")
    private String notes;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
        if (attendanceDate == null) {
            attendanceDate = LocalDate.now();
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public enum AttendanceStatus {
        PRESENT, ABSENT, LATE, EARLY_LEAVE, ON_LEAVE, UNKNOWN
    }
}
