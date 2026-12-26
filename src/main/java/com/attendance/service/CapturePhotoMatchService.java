package com.attendance.service;

import com.attendance.dto.CaptureMatchDTO;
import com.attendance.entity.CameraPhoto;
import com.attendance.entity.Employee;
import com.attendance.entity.EmployeeFaceSample;
import com.attendance.repository.EmployeeRepository;
import com.attendance.service.insightface.FaceSampleService;
import com.attendance.service.insightface.InsightFaceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Bridges the Camera Photos archive and the InsightFace recognition layer for the manual workflow on
 * that page: adding a capture to an employee's face photos after attendance is recorded by hand, and
 * finding other recent unknown captures of the same person once their photos have improved.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CapturePhotoMatchService {

    private final CameraPhotoService cameraPhotoService;
    private final FaceSampleService faceSampleService;
    private final InsightFaceService insightFaceService;
    private final EmployeeRepository employeeRepository;

    /** Cap on how many archived photos "find other captures" re-embeds in one request. */
    @Value("${insightface.manual.find-others-max-scan:400}")
    private int findOthersMaxScan;

    /**
     * Result of trying to add a capture to an employee's face photos. {@code attempted} is false when
     * InsightFace is disabled (nothing was tried); otherwise {@code added} says whether it was stored.
     */
    public record ManualSampleResult(boolean attempted, boolean added, String code, String message,
                                     long count, int limit, String employeeName, String employeeNameKurdish) {
    }

    /**
     * Add the picture of an archived camera photo to {@code employeeDbId}'s face photos as a
     * MANUAL_CONFIRMED sample. Best-effort and self-contained: it never throws, so a failure here
     * leaves the already-recorded attendance untouched.
     */
    public ManualSampleResult addPhotoAsSample(Long photoId, Long employeeDbId, String username) {
        Employee employee = employeeRepository.findById(employeeDbId).orElse(null);
        String name = employee != null ? employee.getFullName() : null;
        String nameKu = employee != null ? employee.getFullNameKurdish() : null;
        int limit = faceSampleService.maxPerEmployee();
        if (!faceSampleService.isEnabled()) {
            return new ManualSampleResult(false, false, "DISABLED", null, 0, limit, name, nameKu);
        }
        try {
            byte[] bytes = cameraPhotoService.readSnapshotBytes(photoId).orElse(null);
            if (bytes == null || bytes.length == 0) {
                return new ManualSampleResult(true, false, "NO_IMAGE", "The photo file is missing", 0, limit, name, nameKu);
            }
            FaceSampleService.AddOutcome outcome = faceSampleService.addCaptureAsSample(
                    employeeDbId, bytes, EmployeeFaceSample.Source.MANUAL_CONFIRMED, photoId, username);
            long count = faceSampleService.countSamples(employeeDbId);
            return new ManualSampleResult(true, outcome.accepted(), outcome.code(), outcome.message(),
                    count, limit, name, nameKu);
        } catch (RuntimeException e) {
            log.warn("Could not add camera photo {} to employee #{} face photos: {}", photoId, employeeDbId,
                    e.getMessage());
            return new ManualSampleResult(true, false, "ERROR", e.getMessage(),
                    faceSampleService.countSamples(employeeDbId), limit, name, nameKu);
        }
    }

    /**
     * Unknown captures from the last {@code hours} hours that, re-checked against the employee's
     * current face photos, now score at or above the high threshold. Re-embeds each candidate via the
     * sidecar (bounded by {@code find-others-max-scan}); returns best score first. Empty when the
     * feature is off.
     */
    public List<CaptureMatchDTO> findMatchingUnknownCaptures(Long employeeDbId, int hours) {
        if (!insightFaceService.isEnabled() || employeeDbId == null) {
            return List.of();
        }
        int lookback = hours > 0 ? hours : 24;
        LocalDateTime from = LocalDateTime.now().minusHours(lookback);
        double high = insightFaceService.highThreshold();
        List<CameraPhoto> candidates = cameraPhotoService.unknownSince(from, findOthersMaxScan);
        List<CaptureMatchDTO> matches = new ArrayList<>();
        for (CameraPhoto photo : candidates) {
            byte[] bytes = cameraPhotoService.readSnapshotBytes(photo.getId()).orElse(null);
            if (bytes == null) {
                continue;
            }
            float[] vector = insightFaceService.probeVectorBulk(bytes);
            if (vector == null) {
                continue;
            }
            double score = insightFaceService.scoreFor(employeeDbId, vector).orElse(0.0);
            if (score >= high) {
                matches.add(CaptureMatchDTO.builder()
                        .photoId(photo.getId())
                        .captureTime(photo.getCaptureTime() != null ? photo.getCaptureTime().toString() : null)
                        .cameraName(photo.getCameraName())
                        .direction(photo.getDirectionRole())
                        .score(score)
                        .imageUrl("/api/camera-photos/" + photo.getId() + "/image")
                        .build());
            }
        }
        matches.sort(Comparator.comparingDouble(CaptureMatchDTO::getScore).reversed());
        log.info("Find-other-captures for employee #{}: {} match(es) in {} unknown capture(s) from the last {}h",
                employeeDbId, matches.size(), candidates.size(), lookback);
        return matches;
    }
}
