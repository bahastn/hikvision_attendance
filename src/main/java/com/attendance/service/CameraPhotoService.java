package com.attendance.service;

import com.attendance.dto.AttendanceDTO;
import com.attendance.dto.CameraPhotoDTO;
import com.attendance.dto.EmployeeDTO;
import com.attendance.entity.AttendanceRecord;
import com.attendance.entity.CameraConfig;
import com.attendance.entity.CameraPhoto;
import com.attendance.entity.Employee;
import com.attendance.repository.AttendanceRecordRepository;
import com.attendance.repository.CameraConfigRepository;
import com.attendance.repository.CameraPhotoRepository;
import com.attendance.repository.EmployeeRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Camera Photos archive: listing / filtering archived captures, statistics, and safe access to
 * the JPEG files under {@code attendance.camera-photos.dir}.
 *
 * <p>Layout on disk: {@code {dir}/{yyyy-MM-dd}/{cameraId}/{HHmmss}_{known|unknown}_{code-or-x}_{hash}.jpg}
 * (plus {@code ..._face.jpg} for the enrolled picture of a known person). Every path component is
 * sanitized; camera-provided strings never reach the file system unfiltered.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CameraPhotoService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HHmmss");

    private final CameraPhotoRepository repository;
    private final CameraConfigRepository cameraRepository;
    private final EmployeeRepository employeeRepository;
    private final EmployeeService employeeService;
    private final FaceEnrollmentService faceEnrollmentService;
    private final AttendanceService attendanceService;
    private final AttendanceRecordRepository attendanceRecordRepository;

    @Value("${attendance.camera-photos.dir:camera-photos}")
    private String storageDir;

    /** Where the app already keeps its face pictures; always writable for the app user. */
    @Value("${attendance.face-storage-dir:faces}")
    private String faceStorageDir;

    /** The folder new photos are written to (see {@link #chooseStorage()}); null until first used. */
    private volatile Path activeDir;

    // ------------------------------------------------------------------
    // Search / stats
    // ------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Page<CameraPhotoDTO> search(int page, int size, LocalDateTime from, LocalDateTime to, String status,
                                       String name, String employeeId, Long cameraId) {
        return search(page, size, from, to, status, name, employeeId, cameraId, null);
    }

    /**
     * @param direction "CHECK_IN", "CHECK_OUT" or "AUTO": only photos taken by a camera that had that
     *                  role (photos archived before the role was stored use the camera's current
     *                  role); anything else / null = every camera
     */
    @Transactional(readOnly = true)
    public Page<CameraPhotoDTO> search(int page, int size, LocalDateTime from, LocalDateTime to, String status,
                                       String name, String employeeId, Long cameraId, String direction) {
        Map<Long, String> roles = cameraRoles();
        Set<Long> directionCameras = null;
        String wanted = normalizeDirection(direction);
        if (wanted != null) {
            directionCameras = roles.entrySet().stream()
                    .filter(e -> wanted.equals(e.getValue()))
                    .map(Map.Entry::getKey)
                    .collect(Collectors.toSet());
        }
        int safeSize = Math.min(Math.max(size, 1), 200);
        int safePage = Math.max(page, 0);
        PageRequest pageable = PageRequest.of(safePage, safeSize,
                Sort.by(Sort.Order.desc("captureTime"), Sort.Order.desc("id")));
        return repository.findAll(CameraPhotoRepository.filter(from, to, status, name, employeeId, cameraId,
                        wanted, directionCameras), pageable)
                .map(p -> toDto(p, roles));
    }

    /** Camera id -> its current role name (CHECK_IN / CHECK_OUT / AUTO). */
    private Map<Long, String> cameraRoles() {
        Map<Long, String> roles = new HashMap<>();
        for (CameraConfig camera : cameraRepository.findAll()) {
            CameraConfig.CameraDirection role = camera.getDirectionRole();
            roles.put(camera.getId(), (role != null ? role : CameraConfig.CameraDirection.AUTO).name());
        }
        return roles;
    }

    /** "CHECK_IN" / "CHECK_OUT" / "AUTO" (also accepts "in" / "out"), or null for no direction filter. */
    static String normalizeDirection(String direction) {
        if (direction == null) {
            return null;
        }
        return switch (direction.trim().toUpperCase(Locale.ROOT).replace('-', '_')) {
            case "CHECK_IN", "IN", "CHECKIN" -> "CHECK_IN";
            case "CHECK_OUT", "OUT", "CHECKOUT" -> "CHECK_OUT";
            case "AUTO" -> "AUTO";
            default -> null;
        };
    }

    @Transactional(readOnly = true)
    public Map<String, Object> stats() {
        long known = repository.countByKnown(true);
        long unknown = repository.countByKnown(false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", known + unknown);
        out.put("known", known);
        out.put("unknown", unknown);
        out.put("last24h", repository.countByCaptureTimeGreaterThanEqual(LocalDateTime.now().minusHours(24)));
        out.put("storageDir", baseDir().toString());
        return out;
    }

    CameraPhotoDTO toDto(CameraPhoto p) {
        return toDto(p, cameraRoles());
    }

    private CameraPhotoDTO toDto(CameraPhoto p, Map<Long, String> roles) {
        Employee e = p.getEmployee();
        String personName = p.getPersonName();
        if ((personName == null || personName.isBlank()) && e != null) {
            personName = e.getFullName();
        }
        boolean manual = Boolean.TRUE.equals(p.getManualAttendance());
        boolean matched = p.isKnown() || e != null;
        // Which recognizer to show. A known face with no stored source predates the column: it came
        // from the camera. A manual record shows MANUAL. Unknown faces have no recognizer.
        String recognitionSource = null;
        if (manual) {
            recognitionSource = p.getRecognitionSource() != null ? p.getRecognitionSource() : "MANUAL";
        } else if (matched) {
            recognitionSource = p.getRecognitionSource() != null ? p.getRecognitionSource() : "CAMERA";
        }
        // Kurdish name of the InsightFace best guess (unknown faces only): a cheap lookup, and only
        // when there is a guess at all (most rows have none).
        String guessNameKurdish = null;
        if (!matched && p.getInsightfaceGuessCode() != null && !p.getInsightfaceGuessCode().isBlank()) {
            guessNameKurdish = employeeRepository.findByEmployeeId(p.getInsightfaceGuessCode())
                    .map(Employee::getFullNameKurdish).orElse(null);
        }
        return CameraPhotoDTO.builder()
                .id(p.getId())
                .cameraId(p.getCameraId())
                .cameraName(p.getCameraName())
                .direction(p.getDirectionRole() != null ? p.getDirectionRole()
                        : p.getCameraId() != null ? roles.get(p.getCameraId()) : null)
                .captureTime(p.getCaptureTime())
                .known(p.isKnown())
                .personName(personName)
                .personNameKurdish(e != null ? e.getFullNameKurdish() : null)
                .employeeCode(p.getEmployeeCode())
                .manualAttendance(manual)
                .employeeDbId(e != null ? e.getId() : null)
                .similarity(p.getSimilarity())
                .recognitionSource(recognitionSource)
                .insightfaceGuessCode(matched ? null : p.getInsightfaceGuessCode())
                .insightfaceGuessName(matched ? null : p.getInsightfaceGuessName())
                .insightfaceGuessNameKurdish(guessNameKurdish)
                .insightfaceScore(matched ? null : p.getInsightfaceScore())
                .insightfaceReason(matched ? null : p.getInsightfaceReason())
                .imageUrl("/api/camera-photos/" + p.getId() + "/image")
                .faceImageUrl(p.getFacePath() != null ? "/api/camera-photos/" + p.getId() + "/image?kind=face" : null)
                .build();
    }

    /** The archived file of a photo ({@code kind} = "snap" (default) or "face"), if it exists on disk. */
    @Transactional(readOnly = true)
    public Optional<Path> imageFile(Long id, String kind) {
        return repository.findById(id)
                .map(p -> "face".equalsIgnoreCase(kind) ? p.getFacePath() : p.getSnapPath())
                .flatMap(this::resolveExisting);
    }

    // ------------------------------------------------------------------
    // Add as employee
    // ------------------------------------------------------------------

    /**
     * Turn an archived photo into an employee: creates the employee, uses the captured picture as
     * the employee's face photo and pushes it to the selected cameras (all active cameras when
     * {@code cameraIds} is empty). The photo is then linked to the new employee. Everything rolls
     * back when the employee cannot be created or no camera accepts the picture.
     */
    @Transactional
    public FaceEnrollmentService.EnrollmentResult enrollAsEmployee(Long photoId, EmployeeDTO employeeDTO,
                                                                   List<Long> cameraIds) {
        // Locked until commit: a second request for the same photo waits, then sees it is taken.
        CameraPhoto photo = repository.findByIdForUpdate(photoId)
                .orElseThrow(() -> new RuntimeException("Photo not found"));
        if (photo.getEmployee() != null) {
            throw new RuntimeException("This photo already belongs to employee "
                    + photo.getEmployee().getEmployeeId());
        }
        Path file = resolveExisting(photo.getSnapPath())
                .orElseThrow(() -> new RuntimeException("The photo file is missing on the server"));
        byte[] picture;
        try {
            picture = Files.readAllBytes(file);
        } catch (IOException e) {
            throw new RuntimeException("Could not read the photo: " + e.getMessage());
        }

        EmployeeDTO created = employeeService.createEmployee(employeeDTO);
        FaceEnrollmentService.EnrollmentResult result =
                faceEnrollmentService.enrollFace(created.getId(), picture, cameraIds);

        photo.setEmployee(employeeRepository.getReferenceById(created.getId()));
        photo.setEmployeeCode(created.getEmployeeId());
        if (photo.getPersonName() == null || photo.getPersonName().isBlank()) {
            photo.setPersonName(created.getFullName());
        }
        repository.save(photo);
        return result;
    }

    // ------------------------------------------------------------------
    // Record attendance from an unmatched photo
    // ------------------------------------------------------------------

    /**
     * A face the camera could not match: the user says who it is, and the employee's attendance is
     * recorded at the moment the photo was taken. The direction is {@code "IN"} / {@code "OUT"} when
     * given; otherwise the role of the camera that took the photo decides (an automatic camera goes
     * by the employee's state on that day, like a live camera event). The photo is then linked to
     * the employee.
     */
    @Transactional
    public AttendanceDTO recordAttendance(Long photoId, Long employeeDbId, String direction) {
        // Locked until commit: a second click for the same photo waits, then sees it is taken.
        CameraPhoto photo = repository.findByIdForUpdate(photoId)
                .orElseThrow(() -> new RuntimeException("Photo not found"));
        if (photo.getEmployee() != null) {
            throw new RuntimeException("This photo already belongs to employee "
                    + photo.getEmployee().getEmployeeId());
        }
        Employee employee = employeeRepository.findById(employeeDbId)
                .orElseThrow(() -> new RuntimeException("Employee not found"));
        if (!Boolean.TRUE.equals(employee.getIsActive())) {
            throw new RuntimeException("Employee " + employee.getEmployeeId() + " is not active");
        }
        LocalDateTime captureTime = photo.getCaptureTime();
        Long millis = captureTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();

        String dir = normalizeDirection(direction);
        String resolved;
        if ("CHECK_IN".equals(dir)) {
            resolved = "IN";
        } else if ("CHECK_OUT".equals(dir)) {
            resolved = "OUT";
        } else {
            CameraConfig camera = photo.getCameraId() != null
                    ? cameraRepository.findById(photo.getCameraId()).orElse(null) : null;
            String role = photo.getDirectionRole() != null ? photo.getDirectionRole()
                    : camera != null ? roleOf(camera) : null;
            if ("CHECK_IN".equals(role)) {
                resolved = "IN";
            } else if ("CHECK_OUT".equals(role)) {
                resolved = "OUT";
            } else {
                // Automatic camera. This page is mostly used to fill in older photos afterwards, so a
                // photo from before the day's recorded check-in is an (earlier) arrival; otherwise the
                // employee's state on that day decides, like a live camera event.
                LocalDateTime dayCheckIn = attendanceRecordRepository
                        .findFirstByEmployeeIdAndAttendanceDateOrderByIdAsc(employee.getId(), captureTime.toLocalDate())
                        .map(AttendanceRecord::getCheckIn).orElse(null);
                resolved = dayCheckIn != null && captureTime.isBefore(dayCheckIn)
                        ? "IN" : attendanceService.resolveDirection(null, employee.getId(), millis);
            }
        }

        AttendanceDTO attendance = attendanceService.processDetection(
                employee.getEmployeeId(),
                photo.getCameraName() != null ? photo.getCameraName() : "MANUAL",
                null,
                resolved,
                "/api/camera-photos/" + photo.getId() + "/image",
                millis,
                "MANUAL");
        // The attendance rules may ignore a punch (a repeat, an exit from before the entry, ...).
        // Then nothing was recorded: say so and roll back, so the photo stays unassigned and the
        // user can try again with the other direction.
        boolean applied = attendance != null
                && (sameSecond(captureTime, attendance.getCheckIn()) || sameSecond(captureTime, attendance.getCheckOut()));
        if (!applied) {
            throw new RuntimeException("Nothing was changed: the attendance of " + employee.getEmployeeId()
                    + " on that day already covers " + captureTime.toLocalTime()
                    + " (" + ("IN".equals(resolved) ? "check-in" : "check-out")
                    + "). Choose the other direction if this is wrong.");
        }

        photo.setEmployee(employee);
        photo.setEmployeeCode(employee.getEmployeeId());
        photo.setPersonName(employee.getFullName());
        photo.setManualAttendance(true);
        photo.setRecognitionSource("MANUAL");
        repository.save(photo);
        log.info("Attendance recorded by hand from camera photo {} for {} ({}, {})",
                photo.getId(), employee.getEmployeeId(), resolved, attendance != null ? attendance.getAction() : "-");
        return attendance;
    }

    private static boolean sameSecond(LocalDateTime a, LocalDateTime b) {
        return a != null && b != null
                && a.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).equals(b.truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
    }

    // ------------------------------------------------------------------
    // Exclusion-library support
    // ------------------------------------------------------------------

    /** Unknown (unmatched, un-enrolled) photos captured at/after {@code from}, newest first, capped. */
    @Transactional(readOnly = true)
    public List<CameraPhoto> unknownSince(LocalDateTime from, int max) {
        int limit = Math.min(Math.max(max, 1), 5000);
        return repository.findByKnownFalseAndEmployeeIsNullAndCaptureTimeGreaterThanEqualOrderByCaptureTimeDesc(
                from, PageRequest.of(0, limit));
    }

    /** JPEG bytes of a stored photo's captured picture, or empty when the file is missing. */
    @Transactional(readOnly = true)
    public Optional<byte[]> readSnapshotBytes(Long photoId) {
        return imageFile(photoId, "snap").flatMap(path -> {
            try {
                return Optional.of(Files.readAllBytes(path));
            } catch (IOException e) {
                log.debug("Could not read camera photo {} file: {}", photoId, e.getMessage());
                return Optional.empty();
            }
        });
    }

    /** Delete one archived photo: database row plus its stored files. Only unknown photos may be deleted here. */
    @Transactional
    public boolean deleteUnknownPhoto(Long photoId) {
        CameraPhoto photo = repository.findById(photoId).orElse(null);
        if (photo == null) {
            return false;
        }
        if (photo.isKnown() || photo.getEmployee() != null) {
            // Never delete a photo tied to an employee through the exclusion flow.
            return false;
        }
        deleteFileQuietly(photo.getSnapPath());
        deleteFileQuietly(photo.getFacePath());
        repository.delete(photo);
        return true;
    }

    private void deleteFileQuietly(String relative) {
        resolveExisting(relative).ifPresent(path -> {
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                log.debug("Could not delete camera photo file {}: {}", relative, e.getMessage());
            }
        });
    }

    // ------------------------------------------------------------------
    // Files
    // ------------------------------------------------------------------

    /** Absolute, normalized archive folder that new photos are written to. */
    public Path baseDir() {
        Path dir = activeDir;
        return dir != null ? dir : chooseStorage();
    }

    /** The folder from the configuration ({@code attendance.camera-photos.dir}). */
    Path configuredDir() {
        return Paths.get(storageDir).toAbsolutePath().normalize();
    }

    /** Used when the configured folder cannot be written: {@code {face-storage-dir}/camera-photos}. */
    Path fallbackDir() {
        return Paths.get(faceStorageDir, "camera-photos").toAbsolutePath().normalize();
    }

    /**
     * Pick the archive folder: the configured one when the app may write there, otherwise the
     * fallback inside the face storage folder (a system path such as /var/lib/... needs an
     * administrator to create it and hand it to the app user first). Called before every sync, so
     * the configured folder is picked up as soon as it becomes writable; photos already stored in
     * the other folder stay readable (see {@link #resolveExisting}).
     */
    public synchronized Path chooseStorage() {
        Path configured = configuredDir();
        if (isWritable(configured)) {
            activeDir = configured;
        } else {
            Path fallback = fallbackDir();
            if (isWritable(fallback)) {
                if (!fallback.equals(activeDir)) {
                    log.warn("Camera photo folder {} is not writable for the app user; using {} instead",
                            configured, fallback);
                }
                activeDir = fallback;
            } else {
                activeDir = configured;
            }
        }
        return activeDir;
    }

    /** Null when the archive folder can be written, else the reason. */
    public String storageProblem() {
        Path dir = chooseStorage();
        return isWritable(dir) ? null : "storage folder not writable: " + dir;
    }

    private static boolean isWritable(Path dir) {
        try {
            Files.createDirectories(dir);
            Path probe = Files.createTempFile(dir, ".probe-", ".tmp");
            Files.deleteIfExists(probe);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** The stored file, looked up in the active folder first and then in the other candidates. */
    public Optional<Path> resolveExisting(String relative) {
        for (Path base : new java.util.LinkedHashSet<>(List.of(baseDir(), configuredDir(), fallbackDir()))) {
            Optional<Path> file = resolveUnder(base, relative).filter(Files::isRegularFile);
            if (file.isPresent()) {
                return file;
            }
        }
        return Optional.empty();
    }

    /**
     * Archive a picture the app already has (a live capture from the camera event stream, or a
     * file of the capture folder). Returns false when {@code sourceKey} is archived already. Runs
     * in its own transaction so a problem here can never undo the caller's work.
     *
     * @param employeeDbId the recognised employee, or null for an unknown face
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public boolean archiveLocal(String sourceKey, Long cameraId, String cameraName, String directionRole,
                                LocalDateTime captureTime, byte[] jpeg, Long employeeDbId, String personName,
                                String code, Double similarity) throws IOException {
        return store(sourceKey, cameraId, cameraName, directionRole, captureTime, jpeg, employeeDbId, personName,
                code, similarity, Recognition.none());
    }

    /** As {@link #archiveLocal}, recording which recognizer placed a known face and/or the
     *  InsightFace best-guess for an unknown face. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public boolean archiveLocal(String sourceKey, Long cameraId, String cameraName, String directionRole,
                                LocalDateTime captureTime, byte[] jpeg, Long employeeDbId, String personName,
                                String code, Double similarity, Recognition recognition) throws IOException {
        return store(sourceKey, cameraId, cameraName, directionRole, captureTime, jpeg, employeeDbId, personName,
                code, similarity, recognition != null ? recognition : Recognition.none());
    }

    /**
     * How a camera photo was recognized, for the Camera Photos badges and tuning: {@code source} is
     * the recognizer of a known face (CAMERA / INSIGHTFACE / MANUAL / REVIEW); the {@code guess*}
     * fields carry InsightFace's best guess and the reason it did not match for an unknown face.
     */
    public record Recognition(String source, Double matchScore, String guessCode, String guessName,
                              Double guessScore, String guessReason) {
        public static Recognition none() {
            return new Recognition(null, null, null, null, null, null);
        }

        public static Recognition source(String source) {
            return new Recognition(source, null, null, null, null, null);
        }

        /** A known match by {@code source} with its recognizer score as a percentage (0..100). */
        public static Recognition matched(String source, Double scorePercent) {
            return new Recognition(source, scorePercent, null, null, null, null);
        }

        public static Recognition guess(String code, String name, Double score, String reason) {
            return new Recognition(null, null, code, name, score, reason);
        }
    }

    /**
     * Archive the picture of a camera event that the attendance pipeline skipped (a repeat sighting
     * inside the cooldown, or a match below the similarity threshold), so the page shows every face
     * the cameras sent and not only the ones that were processed. The same picture is stored once;
     * a recognised person already archived by this camera within two seconds is not stored again
     * (the same sighting can arrive twice: event stream and match history).
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public boolean archiveSighting(CameraConfig camera, LocalDateTime captureTime, byte[] jpeg, Employee employee,
                                   String personName, String code, Double similarity) throws IOException {
        if (camera == null || captureTime == null || !HikvisionIsapiClient.isImage(jpeg)) {
            return false;
        }
        String personCode = employee != null ? employee.getEmployeeId() : code;
        if (personCode != null && !personCode.isBlank()
                && repository.existsByCameraIdAndEmployeeCodeAndCaptureTimeBetween(camera.getId(),
                personCode.trim(), captureTime.minusSeconds(2), captureTime.plusSeconds(2))) {
            return false;
        }
        return store(pictureKey(camera.getId(), jpeg), camera.getId(), camera.getCameraName(), roleOf(camera),
                captureTime, jpeg, employee != null ? employee.getId() : null,
                employee != null ? employee.getFullName() : personName, personCode, similarity, Recognition.none());
    }

    /** Source key of a picture identified by its content: {@code pic|<cameraId>|<sha-256 prefix>}. */
    static String pictureKey(Long cameraId, byte[] jpeg) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(jpeg);
            StringBuilder sb = new StringBuilder("pic|").append(cameraId).append('|');
            for (int i = 0; i < 20; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean store(String sourceKey, Long cameraId, String cameraName, String directionRole,
                          LocalDateTime captureTime, byte[] jpeg, Long employeeDbId, String personName,
                          String code, Double similarity, Recognition recognition) throws IOException {
        if (jpeg == null || jpeg.length == 0 || sourceKey == null || repository.existsBySourceKey(sourceKey)) {
            return false;
        }
        boolean known = employeeDbId != null;
        Recognition rec = recognition != null ? recognition : Recognition.none();
        String shortHash = CameraPhotoSyncService.sha256Hex(sourceKey).substring(0, 10);
        String path = relativePath(captureTime, cameraId, known, code, shortHash, null);
        long size = writeAtomically(path, jpeg);
        repository.save(CameraPhoto.builder()
                .cameraId(cameraId)
                .cameraName(cameraName)
                .directionRole(directionRole)
                .captureTime(captureTime)
                .known(known)
                .employee(known ? employeeRepository.getReferenceById(employeeDbId) : null)
                .personName(personName == null || personName.isBlank() ? null : personName.trim())
                .employeeCode(code == null || code.isBlank() ? null : code.trim())
                // For a known match, prefer the recognizer's own score (the camera's similarity, or
                // the InsightFace match score) so the card badge can read "Camera 87%" / "InsightFace 72%".
                .similarity(known && rec.matchScore() != null ? rec.matchScore() : similarity)
                .recognitionSource(known ? rec.source() : null)
                .insightfaceGuessCode(known ? null : rec.guessCode())
                .insightfaceGuessName(known ? null : rec.guessName())
                .insightfaceScore(known ? null : rec.guessScore())
                .insightfaceReason(known ? null : rec.guessReason())
                .snapPath(path)
                .sourceKey(sourceKey)
                .fileSize(size)
                .build());
        return true;
    }

    /** Role name stored with a photo for this camera. */
    public static String roleOf(CameraConfig camera) {
        CameraConfig.CameraDirection role = camera != null ? camera.getDirectionRole() : null;
        return (role != null ? role : CameraConfig.CameraDirection.AUTO).name();
    }

    /** Source key of a picture that lives in the capture folder ({@code faces/captures/<fileName>}). */
    public static String captureFileKey(String fileName) {
        return "file|" + fileName;
    }

    /**
     * Resolve a stored relative path inside the archive folder. Empty for null/blank paths, absolute
     * paths or anything that would escape the folder (e.g. "../").
     */
    public Optional<Path> resolveStored(String relative) {
        return resolveUnder(baseDir(), relative);
    }

    static Optional<Path> resolveUnder(Path base, String relative) {
        if (relative == null || relative.isBlank()) {
            return Optional.empty();
        }
        try {
            Path rel = Paths.get(relative);
            if (rel.isAbsolute() || rel.getRoot() != null) {
                return Optional.empty();
            }
            Path normalizedBase = base.toAbsolutePath().normalize();
            Path resolved = normalizedBase.resolve(rel).normalize();
            if (!resolved.startsWith(normalizedBase) || resolved.equals(normalizedBase)) {
                return Optional.empty();
            }
            return Optional.of(resolved);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Keep only {@code [A-Za-z0-9-]} (everything else becomes '-'), max 40 chars; "x" when nothing
     * is left. Used for every file-name component that comes from the camera.
     */
    public static String sanitizeComponent(String value) {
        if (value == null) {
            return "x";
        }
        String cleaned = value.trim().replaceAll("[^A-Za-z0-9-]", "-").replaceAll("-{2,}", "-");
        cleaned = cleaned.replaceAll("^-+", "").replaceAll("-+$", "");
        if (cleaned.length() > 40) {
            cleaned = cleaned.substring(0, 40);
        }
        return cleaned.isEmpty() ? "x" : cleaned;
    }

    /**
     * Relative path (forward slashes) for a capture:
     * {@code yyyy-MM-dd/{cameraId}/{HHmmss}_{known|unknown}_{code}_{shortHash}{suffix}.jpg}.
     */
    public static String relativePath(LocalDateTime captureTime, Long cameraId, boolean known, String code,
                                       String shortHash, String suffix) {
        String camera = cameraId != null ? String.valueOf(cameraId) : "0";
        String file = TIME.format(captureTime) + "_" + (known ? "known" : "unknown") + "_"
                + sanitizeComponent(code) + "_" + sanitizeComponent(shortHash)
                + (suffix != null ? sanitizeSuffix(suffix) : "") + ".jpg";
        return DAY.format(captureTime) + "/" + camera + "/" + file;
    }

    private static String sanitizeSuffix(String suffix) {
        return suffix.replaceAll("[^A-Za-z0-9_-]", "");
    }

    /**
     * Write bytes to {@code relative} inside the archive atomically (temp file + move). Never
     * overwrites an existing file. Returns the size written.
     */
    public long writeAtomically(String relative, byte[] data) throws IOException {
        Path target = resolveStored(relative)
                .orElseThrow(() -> new IOException("Refusing to write outside the archive folder: " + relative));
        Files.createDirectories(target.getParent());
        if (Files.exists(target)) {
            return Files.size(target);
        }
        Path tmp = Files.createTempFile(target.getParent(), ".tmp-", ".part");
        try {
            Files.write(tmp, data);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target);
            }
        } catch (java.nio.file.FileAlreadyExistsException e) {
            // Another writer won; keep its file.
        } finally {
            Files.deleteIfExists(tmp);
        }
        return data.length;
    }
}
