package com.attendance.dto;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/** An excluded person with their reference photos and recent exclusion activity. */
@Data
@Builder
public class FaceExclusionPersonDTO {
    private Long id;
    private String label;
    private String note;
    private String createdBy;
    private String createdAt;
    private int sampleCount;
    /** How many captured faces were dropped as this person today. */
    private long excludedToday;
    /** How many captured faces were dropped as this person in the last 7 days. */
    private long excludedLast7Days;
    private List<FaceExclusionSampleDTO> samples;
}
