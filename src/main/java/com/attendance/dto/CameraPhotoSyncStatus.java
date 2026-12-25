package com.attendance.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.*;

import java.time.LocalDateTime;

/** Snapshot of the Camera Photos sync (manual or nightly). */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder(toBuilder = true)
public class CameraPhotoSyncStatus {
    private boolean running;
    /** "MANUAL", "SCHEDULED" or null when no sync ran since startup. */
    private String trigger;
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime startedAt;
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime finishedAt;
    private int camerasTotal;
    private int camerasDone;
    /** Faces reported by the cameras in the window. */
    private int found;
    /** New photos saved. */
    private int downloaded;
    /** Already archived (or without a picture). */
    private int skipped;
    /** Download / save errors. */
    private int failed;
    private String message;
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime lastSuccessAt;
}
