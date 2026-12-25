package com.attendance.dto;

import lombok.*;
import java.time.LocalDateTime;
import java.util.List;

/**
 * DTO for face match records with camera and processing info.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FaceMatchRecordDTO {
    private Long id;
    private String cameraPid;
    private String certificateNumber;
    private String personName;
    private Double similarity;
    private LocalDateTime matchTime;
    private Long cameraId;
    private String cameraName;
    private String facePicUrl;
    private String snapPicUrl;
    private String status;
    private String processedBy;
    private LocalDateTime processedAt;
    private Long employeeId;
    private String employeeName;
    private String employeeNameKurdish;
    private boolean hasPhoto;
    /** Role of the camera that saw the match: AUTO, CHECK_IN or CHECK_OUT. */
    private String cameraRole;
    /**
     * What the event did to attendance: CHECK_IN, CHECK_OUT, DUPLICATE, PENDING_REVIEW,
     * LOW_SIMILARITY, NOT_RECOGNIZED; null when not processed yet (or processed before the link existed).
     */
    private String attendanceAction;
    /** The attendance record this event checked in or out, when any. */
    private Long attendanceRecordId;
}
