package com.attendance.controller;

import com.attendance.dto.ApiResponse;
import com.attendance.dto.AttendanceDTO;
import com.attendance.dto.CameraPhotoDTO;
import com.attendance.dto.CameraPhotoSyncStatus;
import com.attendance.dto.EmployeeDTO;
import com.attendance.security.AccessControlService;
import com.attendance.security.RequiresPermission;
import com.attendance.service.CameraPhotoService;
import com.attendance.service.CameraPhotoSyncService;
import com.attendance.service.FaceEnrollmentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.Page;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static com.attendance.security.AppModule.ATTENDANCE;
import static com.attendance.security.AppModule.EMPLOYEES;
import static com.attendance.security.AppModule.FACE_RECOGNITION;
import static com.attendance.security.PermissionAction.MODIFY;
import static com.attendance.security.PermissionAction.VIEW;

/**
 * Camera Photos: every face captured by the cameras (known and unknown), archived on the server.
 */
@RestController
@RequestMapping("/api/camera-photos")
@RequiredArgsConstructor
@Slf4j
public class CameraPhotoRestController {

    private final CameraPhotoService photoService;
    private final CameraPhotoSyncService syncService;
    private final AccessControlService access;
    private final com.attendance.service.RecognitionCounters recognitionCounters;
    private final com.attendance.service.FaceExclusionService exclusionService;
    private final com.attendance.service.CapturePhotoMatchService captureMatchService;

    /** Paginated, filtered list (newest first). Every filter is optional. */
    @GetMapping
    @RequiresPermission(module = FACE_RECOGNITION, action = VIEW)
    public ResponseEntity<ApiResponse<Map<String, Object>>> search(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "24") int size,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(required = false, defaultValue = "all") String status,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String employeeId,
            @RequestParam(required = false) Long cameraId,
            @RequestParam(required = false) String direction) {
        // The page's datetime-local input has minute precision ("...T23:59"): include that whole minute.
        if (to != null && to.getSecond() == 0 && to.getNano() == 0) {
            to = to.plusMinutes(1).minusNanos(1);
        }
        Page<CameraPhotoDTO> result = photoService.search(page, size, from, to, status, name, employeeId, cameraId, direction);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("content", result.getContent());
        body.put("page", result.getNumber());
        body.put("size", result.getSize());
        body.put("totalElements", result.getTotalElements());
        body.put("totalPages", result.getTotalPages());
        return ResponseEntity.ok(ApiResponse.success(body));
    }

    /** The archived JPEG: kind=snap (captured picture, default) or kind=face (enrolled picture). */
    @GetMapping("/{id}/image")
    @RequiresPermission(module = FACE_RECOGNITION, action = VIEW)
    public ResponseEntity<Resource> image(@PathVariable Long id,
                                          @RequestParam(required = false, defaultValue = "snap") String kind) {
        Optional<Path> file = photoService.imageFile(id, kind);
        if (file.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(1, TimeUnit.DAYS).cachePrivate())
                .body(new FileSystemResource(file.get()));
    }

    /**
     * Start a sync for all active cameras (or return the one already running). {@code hours} = how
     * far back to download: absent = the configured lookback (24h), 0 = every photo still stored on
     * the cameras.
     */
    @PostMapping("/sync")
    @RequiresPermission(module = FACE_RECOGNITION, action = MODIFY)
    public ResponseEntity<ApiResponse<CameraPhotoSyncStatus>> sync(@RequestParam(required = false) Integer hours) {
        return ResponseEntity.ok(ApiResponse.success(syncService.startManual(hours)));
    }

    /**
     * Turn an archived photo into an employee: creates the employee, uses the photo as the
     * employee's face and pushes it to the selected cameras ({@code cameraIds} comma-separated;
     * all active cameras when absent/empty). Same fields as the employee form.
     */
    @PostMapping("/{id}/enroll")
    @RequiresPermission(module = FACE_RECOGNITION, action = MODIFY)
    public ResponseEntity<ApiResponse<EmployeeDTO>> enroll(
            @PathVariable Long id,
            @RequestParam String employeeId,
            @RequestParam String fullName,
            @RequestParam(required = false) String fullNameKurdish,
            @RequestParam(required = false) String department,
            @RequestParam(required = false) String position,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String email,
            @RequestParam(required = false) String phone,
            @RequestParam(required = false) Long groupId,
            @RequestParam(required = false) String cameraIds) {
        // Creates an employee: needs employee MODIFY on the target group (no group = all groups).
        access.requireGroup(EMPLOYEES, MODIFY, groupId);
        try {
            EmployeeDTO dto = EmployeeDTO.builder()
                    .employeeId(employeeId)
                    .fullName(fullName)
                    .fullNameKurdish(fullNameKurdish)
                    .department(department)
                    .position(position)
                    .category(category)
                    .email(email)
                    .phone(phone)
                    .groupId(groupId)
                    .build();
            FaceEnrollmentService.EnrollmentResult result =
                    photoService.enrollAsEmployee(id, dto, parseCameraIds(cameraIds));
            return ResponseEntity.ok(ApiResponse.success(result.message(), result.employee()));
        } catch (Exception e) {
            log.warn("Adding camera photo {} as employee failed: {}", id, e.getMessage());
            return ResponseEntity.ok(ApiResponse.error("Could not add employee: " + e.getMessage()));
        }
    }

    /**
     * A face the camera could not match: record attendance for the chosen employee at the moment
     * the photo was taken. {@code direction} = IN / OUT; absent = decided by the camera's role.
     */
    @PostMapping("/{id}/attendance")
    @RequiresPermission(module = ATTENDANCE, action = MODIFY)
    public ResponseEntity<ApiResponse<Map<String, Object>>> recordAttendance(
            @PathVariable Long id,
            @RequestParam Long employeeId,
            @RequestParam(required = false) String direction) {
        access.requireEmployee(ATTENDANCE, MODIFY, employeeId);
        AttendanceDTO attendance;
        try {
            attendance = photoService.recordAttendance(id, employeeId, direction);
        } catch (RuntimeException e) {
            log.warn("Recording attendance from camera photo {} failed: {}", id, e.getMessage());
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        }
        // Attendance is committed. Now (separately, so a rejection cannot undo it) add the capture to
        // the employee's face photos, and report the result so the toast can show it.
        var photoSample = captureMatchService.addPhotoAsSample(id, employeeId, currentUser());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("attendance", attendance);
        body.put("photoSample", photoSample);
        return ResponseEntity.ok(ApiResponse.success(body));
    }

    /**
     * Unknown captures from the last {@code hours} hours (default 24) that now match this employee at
     * or above the high threshold, offered as "other captures of this person" to record.
     */
    @GetMapping("/match-employee")
    @RequiresPermission(module = ATTENDANCE, action = MODIFY)
    public ResponseEntity<ApiResponse<java.util.List<com.attendance.dto.CaptureMatchDTO>>> matchEmployee(
            @RequestParam Long employeeId,
            @RequestParam(required = false, defaultValue = "24") int hours) {
        access.requireEmployee(ATTENDANCE, MODIFY, employeeId);
        return ResponseEntity.ok(ApiResponse.success(captureMatchService.findMatchingUnknownCaptures(employeeId, hours)));
    }

    private static String currentUser() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return auth != null ? auth.getName() : null;
    }

    private static List<Long> parseCameraIds(String cameraIds) {
        if (cameraIds == null || cameraIds.isBlank()) {
            return List.of();
        }
        return Arrays.stream(cameraIds.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(Long::valueOf)
                .toList();
    }

    @GetMapping("/sync/status")
    @RequiresPermission(module = FACE_RECOGNITION, action = VIEW)
    public ResponseEntity<ApiResponse<CameraPhotoSyncStatus>> syncStatus() {
        return ResponseEntity.ok(ApiResponse.success(syncService.getStatus()));
    }

    @GetMapping("/stats")
    @RequiresPermission(module = FACE_RECOGNITION, action = VIEW)
    public ResponseEntity<ApiResponse<Map<String, Object>>> stats() {
        return ResponseEntity.ok(ApiResponse.success(photoService.stats()));
    }

    /**
     * Today's recognition tally for the page header: faces matched by the camera, matched by the
     * InsightFace fallback, sent to review (live, since app start) and excluded (authoritative).
     */
    @GetMapping("/recognition-counters")
    @RequiresPermission(module = FACE_RECOGNITION, action = VIEW)
    public ResponseEntity<ApiResponse<Map<String, Object>>> recognitionCounters() {
        Map<String, Object> body = recognitionCounters.snapshotToday();
        body.put("excluded", exclusionService.excludedToday());
        return ResponseEntity.ok(ApiResponse.success(body));
    }
}
