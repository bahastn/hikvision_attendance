package com.attendance.service;

import com.attendance.dto.AttendanceDTO;
import com.attendance.dto.FaceEvent;
import com.attendance.entity.CameraConfig;
import com.attendance.entity.Employee;
import com.attendance.repository.CameraConfigRepository;
import com.attendance.repository.EmployeeCameraTargetRepository;
import com.attendance.repository.EmployeeRepository;
import com.attendance.service.insightface.FaceMatcher;
import com.attendance.service.insightface.FaceLearningService;
import com.attendance.service.insightface.InsightFaceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Turns one face event from a camera into an attendance record. Shared by the
 * real-time stream watcher and the (fallback) polling mode.
 *
 * Steps: per-person cooldown, save the captured picture to the 24-hour face
 * capture library, map the camera-reported identifier to an {@link Employee},
 * similarity check, then record attendance via
 * {@link AttendanceService#processDetection} (with a persistent picture copy).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class FaceEventProcessor {

    private final EmployeeRepository employeeRepository;
    private final EmployeeCameraTargetRepository targetRepository;
    private final CameraConfigRepository cameraRepository;
    private final HikvisionIsapiClient isapiClient;
    private final AttendanceService attendanceService;
    private final FaceCaptureService faceCaptureService;
    private final InsightFaceService insightFaceService;
    private final FaceLearningService faceLearningService;
    private final RecognitionSettingsService recognitionSettings;
    private final FaceExclusionService faceExclusionService;
    private final RecognitionCounters recognitionCounters;
    private final com.attendance.service.insightface.InsightFaceSettings insightFaceSettings;

    @Value("${attendance.face-storage-dir:faces}")
    private String faceStorageDir;


    @Value("${attendance.camera.cooldown-seconds:60}")
    private long cooldownSeconds;

    /**
     * Event time of the last accepted event per person (camera + identifier), for the cooldown.
     * Event time (not arrival time) is used so that matches replayed later by the catch-up sync —
     * e.g. a morning check-in and an evening check-out handled in the same second — are not
     * mistaken for duplicates.
     */
    private final Map<String, Instant> lastAcceptedByPerson = new ConcurrentHashMap<>();

    /** What the last accepted event of a person (same key as the cooldown) did, and when it happened. */
    private record Remembered(Instant at, Outcome outcome) {
    }

    private final Map<String, Remembered> lastOutcomeByPerson = new ConcurrentHashMap<>();

    /** Serialises attendance updates per employee (see {@link #recordAttendance}). */
    private final Map<Long, Object> employeeLocks = new ConcurrentHashMap<>();

    /** Attendance actions an event can end in (stored on the match / capture that produced it). */
    public static final String ACTION_CHECK_IN = "CHECK_IN";
    public static final String ACTION_CHECK_OUT = "CHECK_OUT";
    public static final String ACTION_DUPLICATE = "DUPLICATE";
    public static final String ACTION_PENDING_REVIEW = "PENDING_REVIEW";
    public static final String ACTION_LOW_SIMILARITY = "LOW_SIMILARITY";
    public static final String ACTION_NOT_RECOGNIZED = "NOT_RECOGNIZED";
    /** A reviewer rejected the capture this event was held for. */
    public static final String ACTION_REJECTED = "REJECTED";
    /** The face matched the exclusion library (a guard working under the cameras): dropped, no record. */
    public static final String ACTION_EXCLUDED = "EXCLUDED";

    /**
     * What one camera event did: the attendance {@code action} (one of the {@code ACTION_*}
     * constants), the employee it was attributed to and the attendance record it touched (both
     * null when there is none). Lets the caller link the stored camera event to the check-in or
     * check-out it produced.
     */
    public record Outcome(String action, Long employeeDbId, Long attendanceRecordId) {
        static Outcome of(String action) {
            return new Outcome(action, null, null);
        }

        static Outcome of(String action, Employee employee) {
            return new Outcome(action, employee != null ? employee.getId() : null, null);
        }
    }

    public Outcome process(CameraConfig camera, FaceEvent event, byte[] picture) {
        String identifier = event.getEmployeeNo() != null && !event.getEmployeeNo().isBlank()
                ? event.getEmployeeNo().trim()
                : (event.getPid() != null && !event.getPid().isBlank()
                ? "pid:" + event.getPid().trim()
                : (event.getPersonName() != null && !event.getPersonName().isBlank()
                ? "name:" + event.getPersonName().trim() : "unknown"));
        String cooldownKey = camera.getId() + ":" + identifier;

        Instant now = event.getEventTimeMillis() != null ? Instant.ofEpochMilli(event.getEventTimeMillis()) : Instant.now();
        Instant last = lastAcceptedByPerson.get(cooldownKey);
        if (last != null && Math.abs(Duration.between(last, now).getSeconds()) < cooldownSeconds) {
            log.debug("Cooldown: skipping {} on {} (seen {}s apart)", identifier,
                    camera.getIpAddress(), Math.abs(Duration.between(last, now).getSeconds()));
            // The same sighting delivered twice (event stream and match history, or a retry):
            // answer with what it did the first time, so the stored event is labelled correctly.
            Remembered remembered = lastOutcomeByPerson.get(cooldownKey);
            if (remembered != null && Math.abs(Duration.between(remembered.at(), now).toMillis()) <= 2000) {
                return remembered.outcome();
            }
            // Not processed again, but the picture is still kept: the Camera Photos page shows every
            // face the camera sent (all unknown faces of a camera share one cooldown slot, so without
            // this only one unknown face per minute would be kept).
            boolean trusted = !"unknown".equals(identifier) && (event.getSimilarity() == null
                    || event.getSimilarity() >= recognitionSettings.getSimilarityThreshold());
            archiveSkipped(camera, event, picture, trusted);
            return Outcome.of(ACTION_DUPLICATE);
        }

        Optional<Employee> employeeOpt = resolveEmployee(camera, event);

        // Low-similarity recognition of a known face: skip without consuming the
        // cooldown slot, so a better capture a second later still gets through.
        double similarityThreshold = recognitionSettings.getSimilarityThreshold();
        if (employeeOpt.isPresent() && event.getSimilarity() != null
                && event.getSimilarity() < similarityThreshold) {
            log.info("Skipping low-similarity detection for {} ({}% < {}%)",
                    employeeOpt.get().getEmployeeId(), event.getSimilarity(), similarityThreshold);
            // Too uncertain to say who it is: kept in the Camera Photos archive as an unknown face.
            archiveSkipped(camera, event, picture, false);
            return Outcome.of(ACTION_LOW_SIMILARITY, employeeOpt.get());
        }

        // Resolve the JPEG once: from the stream part, or by downloading the URL the
        // camera reported. Every accepted event lands in the 24h face capture library;
        // matched employees additionally get a persistent copy on their attendance record.
        byte[] pictureBytes = resolvePictureBytes(camera, event, picture);

        // --- The camera recognized the employee: record attendance, after an optional ---
        // --- InsightFace second opinion (insightface.verify.enabled).                 ---
        if (employeeOpt.isPresent()) {
            Employee employee = employeeOpt.get();
            lastAcceptedByPerson.put(cooldownKey, now);
            try {
                if (insightFaceService.isEnabled() && pictureBytes != null && pictureBytes.length > 0
                        && holdForReview(camera, event, employee, pictureBytes)) {
                    recognitionCounters.incrementSentToReview();
                    return Outcome.of(ACTION_PENDING_REVIEW, employee);
                }
                // Attendance first, so the capture can say whether it was a check-in or a check-out.
                Outcome outcome = recordAttendance(camera, event, employee, pictureBytes, event.getSimilarity(), "CAMERA");
                recognitionCounters.incrementCameraMatched();
                lastOutcomeByPerson.put(cooldownKey, new Remembered(now, outcome));
                recordCaptureQuietly(camera, event, pictureBytes, employee, outcome.action(),
                        CameraPhotoService.Recognition.matched("CAMERA", event.getSimilarity()));
                return outcome;
            } catch (RuntimeException e) {
                // Nothing was recorded: free the cooldown slot so the retry of this event is not
                // mistaken for a repeat sighting and dropped.
                restoreCooldown(cooldownKey, last, now);
                throw e;
            }
        }

        // --- The camera did NOT recognize the face: try the InsightFace fallback layer. ---
        lastAcceptedByPerson.put(cooldownKey, now);
        try {
            return processUnrecognized(camera, event, pictureBytes, now);
        } catch (RuntimeException e) {
            restoreCooldown(cooldownKey, last, now);
            throw e;
        }
    }

    /**
     * Store the capture of an event whose attendance is already recorded. A failure here must not
     * fail the event: its retry would then look like a repeat sighting of the check-in it just made.
     */
    private void recordCaptureQuietly(CameraConfig camera, FaceEvent event, byte[] pictureBytes,
                                      Employee employee, String action, CameraPhotoService.Recognition recognition) {
        try {
            faceCaptureService.recordCapture(camera, event, pictureBytes, employee, action, recognition);
        } catch (RuntimeException e) {
            log.warn("Could not store the capture of {} on {}: {}", employee.getEmployeeId(),
                    camera.getIpAddress(), e.getMessage());
        }
    }

    /**
     * Keep the picture of an event that is not processed (see {@link FaceCaptureService#archiveSkipped}).
     * Never fails the event.
     */
    private void archiveSkipped(CameraConfig camera, FaceEvent event, byte[] picture, boolean resolvePerson) {
        try {
            // Only a picture that came with the event: no extra download on the event thread.
            byte[] bytes = picture;
            if (bytes == null || bytes.length == 0) {
                return;
            }
            Employee employee = resolvePerson ? resolveEmployee(camera, event).orElse(null) : null;
            faceCaptureService.archiveSkipped(camera, event, bytes, employee);
        } catch (RuntimeException e) {
            log.debug("Skipped event picture of {} not archived: {}", camera.getIpAddress(), e.getMessage());
        }
    }

    /** Put the cooldown entry back to what it was before a failed attempt stamped it. */
    private void restoreCooldown(String cooldownKey, Instant previous, Instant stamped) {
        if (previous != null) {
            lastAcceptedByPerson.replace(cooldownKey, stamped, previous);
        } else {
            lastAcceptedByPerson.remove(cooldownKey, stamped);
        }
    }

    /** The camera did not name anyone: ask InsightFace, else keep the capture as an unknown face. */
    private Outcome processUnrecognized(CameraConfig camera, FaceEvent event, byte[] pictureBytes, Instant now) {
        InsightFaceService.RecognitionResult result = null;
        if (insightFaceService.isEnabled() && pictureBytes != null && pictureBytes.length > 0) {
            result = insightFaceService.recognize(pictureBytes, () -> downloadBackgroundPicture(camera, event));
            if (result.band() == FaceMatcher.Band.HIGH && result.candidate() != null) {
                // High confidence -> validate and record attendance just like a camera match.
                Employee employee = result.candidate();
                Outcome outcome = recordAttendance(camera, event, employee, pictureBytes, result.score() * 100.0, "INSIGHTFACE");
                recognitionCounters.incrementInsightFaceMatched();
                lastOutcomeByPerson.put(camera.getId() + ":" + employee.getEmployeeId(), new Remembered(now, outcome));
                recordCaptureQuietly(camera, event, pictureBytes, employee, outcome.action(),
                        CameraPhotoService.Recognition.matched("INSIGHTFACE", result.score() * 100.0));
                // Stamp the cooldown under the identified employee too, so a camera event for the
                // same person moments later on another ingestion path respects the window.
                lastAcceptedByPerson.put(camera.getId() + ":" + employee.getEmployeeId(), now);
                log.info("InsightFace recognized {} ({}) score {} on {}", employee.getEmployeeId(),
                        employee.getFullName(), String.format("%.3f", result.score()), camera.getIpAddress());
                // Very confident matches may become new reference samples (off by default).
                faceLearningService.considerAutoLearn(employee, result);
                return outcome;
            }
            // Neither the camera nor InsightFace placed this face at the high threshold: before
            // creating any capture or review item, check the exclusion library — a guard working
            // under the cameras is dropped here. Reuses the embedding recognize() already computed
            // (no second sidecar call); only possible when a usable face was found. The face is only
            // dropped when the excluded-person score clears the threshold AND beats the best employee
            // score by the margin; otherwise it keeps the normal review/unknown flow.
            if (result.probe() != null) {
                Optional<FaceExclusionService.ExclusionMatch> excluded =
                        faceExclusionService.matchExcluded(result.probe());
                if (excluded.isPresent() && ExclusionDecision.shouldExclude(
                        excluded.get().score(), result.score(),
                        insightFaceSettings.getExclusionThreshold(), insightFaceSettings.getMinMargin())) {
                    faceExclusionService.recordHit(excluded.get().personId());
                    log.debug("Face on {} dropped by the exclusion library (person #{}, score {} vs employee {})",
                            camera.getIpAddress(), excluded.get().personId(),
                            String.format("%.3f", excluded.get().score()), String.format("%.3f", result.score()));
                    return Outcome.of(ACTION_EXCLUDED);
                }
            }
            if (result.band() == FaceMatcher.Band.UNCERTAIN && result.candidate() != null) {
                // Uncertain -> queue for a human to confirm/reject (no attendance yet).
                Employee alternative = "AMBIGUOUS".equals(result.reason()) && result.runnerUpDbId() != null
                        ? employeeRepository.findById(result.runnerUpDbId()).orElse(null) : null;
                faceCaptureService.recordUncertainMatch(camera, event, pictureBytes, result.candidate(), result.score(),
                        insightFaceService.describeUncertain(result), "INSIGHTFACE",
                        alternative, alternative != null ? result.runnerUpScore() : null);
                recognitionCounters.incrementSentToReview();
                return Outcome.of(ACTION_PENDING_REVIEW, result.candidate());
            }
        }

        // No match (or fallback disabled/unavailable): keep today's behavior — save the unknown
        // capture, attaching InsightFace's best guess and the reason it did not match (for tuning).
        faceCaptureService.recordCapture(camera, event, pictureBytes, null, null, guessOf(result));
        log.info("Face event from {} did not match any employee (id={}, name={})",
                camera.getIpAddress(), event.getEmployeeNo(), event.getPersonName());
        return Outcome.of(ACTION_NOT_RECOGNIZED);
    }

    /**
     * Turn an unmatched recognition result into the best-guess metadata stored on the unknown
     * capture: the top-scoring employee (below the match threshold), its score, and the machine
     * reason (BELOW_LOW, NO_FACE, LOW_QUALITY:..., EMPTY_GALLERY). None when InsightFace was off or
     * did not run.
     */
    private CameraPhotoService.Recognition guessOf(InsightFaceService.RecognitionResult result) {
        if (result == null) {
            return CameraPhotoService.Recognition.none();
        }
        Employee candidate = result.candidate();
        return CameraPhotoService.Recognition.guess(
                candidate != null ? candidate.getEmployeeId() : null,
                candidate != null ? candidate.getFullName() : null,
                candidate != null ? result.score() * 100.0 : null,
                result.reason());
    }

    /**
     * Phase 5: ask InsightFace whether it agrees with the camera's match. Returns true when the
     * event was put in the review queue instead of recording attendance:
     * <ul>
     *   <li>CONFLICT — another employee matches clearly better: always reviewed, and the reviewer
     *       can pick either person;</li>
     *   <li>WEAK — the face does not look like the employee's photos: reviewed when
     *       {@code insightface.verify.on-weak=REVIEW} (default), accepted when ACCEPT.</li>
     * </ul>
     * AGREE and NOT_CHECKED (no usable face, no photos, service down) keep the camera's decision.
     */
    private boolean holdForReview(CameraConfig camera, FaceEvent event, Employee employee, byte[] pictureBytes) {
        InsightFaceService.VerificationResult check = insightFaceService.verifyCameraMatch(
                employee, pictureBytes, () -> downloadBackgroundPicture(camera, event));
        switch (check.outcome()) {
            case CONFLICT -> {
                String note = String.format("Camera said %s (%s, %.0f%%), but the face looks more like %s (%s): %.2f vs %.2f",
                        employee.getFullName(), employee.getEmployeeId(),
                        event.getSimilarity() != null ? event.getSimilarity() : 0.0,
                        check.other().getFullName(), check.other().getEmployeeId(),
                        check.otherScore(), check.cameraScore());
                log.warn("InsightFace disagrees with camera {} on {}: {}", camera.getIpAddress(),
                        employee.getEmployeeId(), note);
                faceCaptureService.recordUncertainMatch(camera, event, pictureBytes, employee, check.cameraScore(),
                        note, "CAMERA_VERIFY", check.other(), check.otherScore());
                return true;
            }
            case WEAK -> {
                String note = String.format("Camera said %s (%.0f%%), but the face does not look like their photos "
                                + "(%.2f < %.2f)", employee.getFullName(),
                        event.getSimilarity() != null ? event.getSimilarity() : 0.0,
                        check.cameraScore(), insightFaceService.lowThreshold());
                if (insightFaceService.verifyWeakGoesToReview()) {
                    log.info("InsightFace could not confirm camera match {} on {}: {}", employee.getEmployeeId(),
                            camera.getIpAddress(), note);
                    faceCaptureService.recordUncertainMatch(camera, event, pictureBytes, employee, check.cameraScore(),
                            note, "CAMERA_VERIFY");
                    return true;
                }
                log.info("Accepting camera match despite weak InsightFace score: {}", note);
                return false;
            }
            case AGREE -> {
                if (check.recognition() != null) {
                    faceLearningService.considerAutoLearn(employee, check.recognition());
                }
                return false;
            }
            default -> {
                log.debug("Camera match of {} not checked by InsightFace: {}", employee.getEmployeeId(), check.reason());
                return false;
            }
        }
    }

    /**
     * Persist the event picture and record an attendance detection for the given employee. The
     * camera's role decides the direction (see {@link AttendanceService#resolveDirection}).
     */
    private Outcome recordAttendance(CameraConfig camera, FaceEvent event, Employee employee,
                                     byte[] pictureBytes, Double similarity, String source) {
        String storedImagePath = savePicture(camera, pictureBytes);
        String deviceId = event.getDeviceId() != null ? event.getDeviceId() : camera.getCameraName();
        // The caller may have held this camera object for a long time (an open event stream): read
        // its role fresh so a change made on the Cameras page applies to the very next event.
        CameraConfig current = cameraRepository.findById(camera.getId()).orElse(camera);
        String direction;
        AttendanceDTO dto;
        // One employee at a time: the entrance and exit camera are processed on different threads,
        // and deciding the direction and applying it must not interleave for the same person.
        synchronized (employeeLocks.computeIfAbsent(employee.getId(), id -> new Object())) {
            direction = attendanceService.resolveDirection(current, employee.getId(), event.getEventTimeMillis());
            dto = attendanceService.processDetection(
                    employee.getEmployeeId(),
                    deviceId,
                    similarity,
                    direction,
                    storedImagePath,
                    event.getEventTimeMillis(),
                    source);
        }
        try {
            markConnected(camera);
        } catch (RuntimeException e) {
            log.debug("Could not mark {} connected: {}", camera.getIpAddress(), e.getMessage());
        }
        String action = dto != null && dto.getAction() != null
                ? dto.getAction()
                : ("OUT".equals(direction) ? ACTION_CHECK_OUT : ACTION_CHECK_IN);
        return new Outcome(action, employee.getId(), dto != null ? dto.getId() : null);
    }

    /**
     * Map the camera's identifier to an Employee: the per-camera PID link first, then the
     * employeeId (sent to the camera as certificateNumber), then faceTemplateId (a PID), then
     * the camera-reported name.
     */
    private Optional<Employee> resolveEmployee(CameraConfig camera, FaceEvent event) {
        // The camera-local PID is the most precise link: it is recorded per camera when a face is
        // enrolled or a library sync links the person (employee_camera_targets).
        if (event.getPid() != null && !event.getPid().isBlank()) {
            Optional<Employee> byPid = targetRepository.findFirstByCameraIdAndPid(camera.getId(), event.getPid().trim())
                    .map(t -> t.getEmployee().getId())
                    .flatMap(employeeRepository::findById);
            if (byPid.isPresent()) return byPid;
        }
        if (event.getEmployeeNo() != null && !event.getEmployeeNo().isBlank()) {
            String no = event.getEmployeeNo().trim();

            // Employee ID first: camera PIDs are small numbers ("12") that could otherwise collide
            // with another employee's ID and pick the wrong person.
            Optional<Employee> byEmployeeId = employeeRepository.findByEmployeeId(no);
            if (byEmployeeId.isPresent()) return byEmployeeId;

            Optional<Employee> byTemplate = employeeRepository.findByFaceTemplateId(no);
            if (byTemplate.isPresent()) return byTemplate;
        }
        if (event.getPid() != null && !event.getPid().isBlank()) {
            Optional<Employee> byTemplate = employeeRepository.findByFaceTemplateId(event.getPid().trim());
            if (byTemplate.isPresent()) return byTemplate;
        }

        if (event.getPersonName() != null && !event.getPersonName().isBlank()) {
            String name = event.getPersonName().trim();
            return employeeRepository.findByIsActiveTrue().stream()
                    .filter(e -> name.equalsIgnoreCase(e.getFullName())
                            || (e.getFullNameKurdish() != null && name.equalsIgnoreCase(e.getFullNameKurdish())))
                    .findFirst();
        }
        return Optional.empty();
    }

    /** Get the event JPEG: the stream part when present, otherwise the camera's picture URL. */
    private byte[] resolvePictureBytes(CameraConfig camera, FaceEvent event, byte[] picture) {
        if (picture != null && picture.length > 0) {
            return picture;
        }
        if (event.getPictureUrl() != null && !event.getPictureUrl().isBlank()) {
            return isapiClient.downloadPicture(camera, event.getPictureUrl()).orElse(null);
        }
        return null;
    }

    /** The event's second picture (wider scene), downloaded on demand; null when there is none. */
    private byte[] downloadBackgroundPicture(CameraConfig camera, FaceEvent event) {
        String url = event.getBackgroundPictureUrl();
        if (url == null || url.isBlank() || url.equals(event.getPictureUrl())) {
            return null;
        }
        return isapiClient.downloadPicture(camera, url).orElse(null);
    }

    /** Save the event JPEG to disk and return the public URL path, or null if unavailable. */
    private String savePicture(CameraConfig camera, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        try {
            Path dir = Paths.get(faceStorageDir);
            Files.createDirectories(dir);

            String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"));
            String filename = camera.getId() + "_" + ts + ".jpg";
            Files.write(dir.resolve(filename), bytes, StandardOpenOption.CREATE);

            return "/faces/" + filename;
        } catch (IOException e) {
            log.warn("Failed to save face image: {}", e.getMessage());
            return null;
        }
    }

    public void markConnected(CameraConfig camera) {
        boolean stale = camera.getLastSync() == null
                || camera.getLastSync().isBefore(LocalDateTime.now().minusSeconds(60));
        if (!Boolean.TRUE.equals(camera.getIsConnected()) || stale) {
            camera.setIsConnected(true);
            camera.setLastSync(LocalDateTime.now());
            cameraRepository.updateConnection(camera.getId(), true, camera.getLastSync());
        }
    }

    public void markDisconnected(CameraConfig camera) {
        if (Boolean.TRUE.equals(camera.getIsConnected())) {
            camera.setIsConnected(false);
            cameraRepository.markDisconnected(camera.getId());
        }
    }

    /** Drop cooldown entries that can no longer match anything, so the map stays small. */
    @Scheduled(fixedDelay = 600_000)
    public void cleanupCooldowns() {
        Instant cutoff = Instant.now().minus(Duration.ofSeconds(Math.max(cooldownSeconds * 10, 3600)));
        lastAcceptedByPerson.values().removeIf(t -> t.isBefore(cutoff));
        lastOutcomeByPerson.values().removeIf(r -> r.at().isBefore(cutoff));
    }
}
