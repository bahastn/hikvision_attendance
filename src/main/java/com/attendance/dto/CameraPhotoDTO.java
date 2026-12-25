package com.attendance.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.*;

import java.time.LocalDateTime;

/** One archived camera capture, as listed on the Camera Photos page. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CameraPhotoDTO {
    private Long id;
    private Long cameraId;
    private String cameraName;
    /**
     * Role of the camera that took the photo: CHECK_IN, CHECK_OUT or AUTO (null when the camera
     * no longer exists). Read from the camera's current settings.
     */
    private String direction;
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime captureTime;
    private boolean known;
    private String personName;
    /** Kurdish name of the linked employee (null when unknown / not set). */
    private String personNameKurdish;
    private String employeeCode;
    /** True when a user assigned this photo to an employee by hand and recorded attendance from it. */
    private boolean manualAttendance;
    /** Database id of the linked employee (null when unknown / not resolved). */
    private Long employeeDbId;
    private Double similarity;
    /**
     * Which recognizer placed a known face: CAMERA, INSIGHTFACE, MANUAL or REVIEW. A known face with
     * no stored source is reported as CAMERA. Null for unknown faces.
     */
    private String recognitionSource;
    /** For an unknown face: InsightFace's best-guess employee code, name, score and reason. */
    private String insightfaceGuessCode;
    private String insightfaceGuessName;
    private String insightfaceGuessNameKurdish;
    private Double insightfaceScore;
    private String insightfaceReason;
    private String imageUrl;
    /** Enrolled library picture (known faces only); null when not archived. */
    private String faceImageUrl;
}
