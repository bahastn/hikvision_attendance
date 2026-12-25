package com.attendance.dto;

import lombok.*;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AttendanceDTO {
    private Long id;
    /** Database id of the employee. */
    private Long employeeDbId;
    /** Employee group, used for access filtering (null = no group). */
    private Long groupId;
    private String employeeId;
    private String employeeName;
    private String employeeNameKurdish;
    private String department;
    private LocalDate attendanceDate;
    private LocalDateTime checkIn;
    private LocalDateTime checkOut;
    private Double workHours;
    private String status;
    private String deviceId;
    private Double similarityScore;
    private String faceImageUrl;
    private String employeePhotoUrl;
    private String direction;
    /** Derived presence: IN_PROGRESS ("in work"), CHECKED_OUT ("left work"), or NONE. */
    private String workState;
    /** When the latest check-in / check-out on this record happened (the re-entry time after a return). */
    private LocalDateTime eventTime;
    /**
     * What a detection just did to this record: CHECK_IN, CHECK_OUT or DUPLICATE (nothing changed).
     * Only set on the result of {@code AttendanceService.processDetection}; null when the record is
     * merely listed.
     */
    private String action;
    /**
     * Which recognizer produced this record: CAMERA, INSIGHTFACE, MANUAL or REVIEW. Null (treated as
     * CAMERA) on historical rows. Used for the recognizer badge in the attendance list.
     */
    private String recognitionSource;
    private String notes;
}
