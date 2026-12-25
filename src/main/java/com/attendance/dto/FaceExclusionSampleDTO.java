package com.attendance.dto;

import lombok.Builder;
import lombok.Data;

/** One reference photo of an excluded person, for the Excluded people UI. */
@Data
@Builder
public class FaceExclusionSampleDTO {
    private Long id;
    private Long personId;
    private String source;
    private String imageUrl;
    private Double qualityScore;
    private Double detScore;
    private String createdBy;
    private String createdAt;
}
