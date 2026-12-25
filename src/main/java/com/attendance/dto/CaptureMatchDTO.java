package com.attendance.dto;

import lombok.Builder;
import lombok.Data;

/**
 * An unknown camera capture that, re-checked against an employee's current face photos, now matches
 * them at or above the high threshold. Offered as "other captures of this person" to record.
 */
@Data
@Builder
public class CaptureMatchDTO {
    private Long photoId;
    private String captureTime;
    private String cameraName;
    private String direction;
    /** Cosine score (0..1) against the employee's samples. */
    private double score;
    private String imageUrl;
}
