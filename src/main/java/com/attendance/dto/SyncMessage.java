package com.attendance.dto;

import lombok.*;
import java.time.LocalDateTime;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SyncMessage {
    private String type;
    private String employeeId;
    private String employeeName;
    private String employeeNameKurdish;
    private String status;
    private LocalDateTime timestamp;
    private String deviceId;
    private Double similarityScore;
    private String direction;
    /** Derived presence after this event: IN_PROGRESS ("in work"), CHECKED_OUT ("left work"), NONE. */
    private String workState;
    private LocalDateTime checkIn;
    private LocalDateTime checkOut;
    private String faceImageUrl;
    private String employeePhotoUrl;
    private Integer totalPresent;
    private Integer totalAbsent;
    private Integer totalLate;
}
