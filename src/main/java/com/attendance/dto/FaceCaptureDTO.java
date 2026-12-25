package com.attendance.dto;

import lombok.*;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FaceCaptureDTO {
    private Long id;
    private Long cameraId;
    private String cameraName;
    private String imageUrl;
    private String capturedAt;
    private String expiresAt;
    /** Employee ID the camera matched (certificateNumber / employee ID), when known. */
    private String matchedEmployeeId;
    private String matchedEmployeeName;
    private String matchedEmployeeNameKurdish;
    /** Person name reported by the camera event. */
    private String personName;
    private Double similarity;
    /** True when the capture matched a known employee. */
    private boolean matched;

    /** Recognizer that looked at this capture: CAMERA or INSIGHTFACE. */
    private String recognitionSource;
    /** For an uncertain InsightFace suggestion awaiting review: the suggested employee + score. */
    private String candidateEmployeeId;
    private String candidateEmployeeName;
    private String candidateEmployeeNameKurdish;
    private Double candidateScore;
    /** Why the capture is waiting for review (shown to the reviewer). */
    private String matchNote;
    /** Second plausible employee the reviewer can pick instead (may be null). */
    private String alternativeEmployeeId;
    private String alternativeEmployeeName;
    private String alternativeEmployeeNameKurdish;
    private Double alternativeScore;
    /** Review state: NONE / PENDING_REVIEW / CONFIRMED / REJECTED. */
    private String reviewStatus;
    /** What the capture did to attendance: CHECK_IN / CHECK_OUT / DUPLICATE, or null. */
    private String attendanceAction;
}
