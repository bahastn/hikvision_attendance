package com.attendance.service;

import com.attendance.dto.CameraPhotoSyncStatus;
import com.attendance.entity.CameraConfig;
import com.attendance.entity.CameraPhoto;
import com.attendance.entity.Employee;
import com.attendance.repository.CameraConfigRepository;
import com.attendance.repository.CameraPhotoRepository;
import com.attendance.repository.EmployeeCameraTargetRepository;
import com.attendance.repository.EmployeeRepository;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Downloads every face the cameras captured (known AND unknown) in the last
 * {@code attendance.camera-photos.lookback-hours} into the Camera Photos archive.
 *
 * <p>Runs nightly ({@code attendance.camera-photos.sync-cron}, default 01:00) and on demand from the
 * Camera Photos page. Single-flight: a manual request while a sync is running returns the running
 * status instead of starting a second one. The work runs on its own background thread (not the
 * HTTP request thread and not the shared scheduler pool). Each camera is searched in CAMERA time
 * (see {@link CameraClockService}); per-photo and per-camera errors are counted and never abort
 * the run. Existing files are never deleted.
 */
@Service
@Slf4j
public class CameraPhotoSyncService {

    private final HikvisionIsapiClient isapiClient;
    private final CameraClockService clockService;
    private final CameraConfigRepository cameraRepository;
    private final CameraPhotoRepository photoRepository;
    private final EmployeeRepository employeeRepository;
    private final EmployeeCameraTargetRepository targetRepository;
    private final CameraPhotoService photoService;
    private final com.attendance.repository.FaceCaptureRepository captureRepository;

    @Value("${attendance.face-storage-dir:faces}")
    private String faceStorageDir;

    @Value("${attendance.camera-photos.sync-enabled:true}")
    private boolean scheduledEnabled;

    @Value("${attendance.camera-photos.lookback-hours:24}")
    private int lookbackHours;

    @Value("${attendance.camera-photos.max-results-per-camera:20000}")
    private int maxResultsPerCamera;

    @Value("${attendance.camera-photos.fcsearch-event-type:}")
    private String fcsearchEventType;

    @Value("${attendance.camera-photos.overlap-hours:2}")
    private int overlapHours;

    @Value("${attendance.camera-photos.max-run-hours:6}")
    private int maxRunHours;

    @Value("${attendance.camera-photos.max-consecutive-failures:20}")
    private int maxConsecutiveFailures;

    /** Disk/folder problem: stops the whole run (every further photo would fail the same way). */
    private static final class StorageException extends RuntimeException {
        StorageException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Whole-run deadline reached. */
    private static final class TimeLimitException extends RuntimeException {
        TimeLimitException() {
            super("time limit");
        }
    }

    /** "Everything on the camera": search this far back (cameras keep far less than 10 years). */
    static final int ALL_HOURS = 10 * 366 * 24;

    /** Per-camera result cap for manual ranges longer than the nightly lookback. */
    static final int LONG_RANGE_MAX_RESULTS = 1_000_000;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object statusLock = new Object();
    private volatile CameraPhotoSyncStatus status = CameraPhotoSyncStatus.builder().build();
    private volatile LocalDateTime lastSuccessAt;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "camera-photo-sync");
        t.setDaemon(true);
        return t;
    });

    public CameraPhotoSyncService(HikvisionIsapiClient isapiClient, CameraClockService clockService,
                                  CameraConfigRepository cameraRepository, CameraPhotoRepository photoRepository,
                                  EmployeeRepository employeeRepository, EmployeeCameraTargetRepository targetRepository,
                                  CameraPhotoService photoService,
                                  com.attendance.repository.FaceCaptureRepository captureRepository) {
        this.captureRepository = captureRepository;
        this.isapiClient = isapiClient;
        this.clockService = clockService;
        this.cameraRepository = cameraRepository;
        this.photoRepository = photoRepository;
        this.employeeRepository = employeeRepository;
        this.targetRepository = targetRepository;
        this.photoService = photoService;
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /** Nightly sync (01:00 by default). */
    @Scheduled(cron = "${attendance.camera-photos.sync-cron:0 0 1 * * ?}")
    public void scheduledSync() {
        if (!scheduledEnabled) {
            return;
        }
        if (running.get()) {
            log.warn("Nightly camera photo sync skipped: the previous sync is still running ({})",
                    status.getMessage());
            return;
        }
        log.info("Nightly camera photo sync starting (last {} hours)", lookbackHours);
        start("SCHEDULED", null);
    }

    /** Manual sync from the page. Returns the running status (a new one, or the one already running). */
    public CameraPhotoSyncStatus startManual() {
        return start("MANUAL", null);
    }

    /**
     * Manual sync with a chosen range. {@code hours} null = the configured lookback, 0 (or less) =
     * every photo still stored on the cameras, otherwise that many hours back (at most 10 years).
     */
    public CameraPhotoSyncStatus startManual(Integer hours) {
        if (hours == null) {
            return start("MANUAL", null);
        }
        return start("MANUAL", hours <= 0 ? ALL_HOURS : Math.min(hours, ALL_HOURS));
    }

    public CameraPhotoSyncStatus getStatus() {
        CameraPhotoSyncStatus s = status;
        return s.toBuilder().running(running.get()).lastSuccessAt(lastSuccessAt).build();
    }

    private CameraPhotoSyncStatus start(String trigger, Integer hoursOverride) {
        if (!running.compareAndSet(false, true)) {
            return getStatus();
        }
        synchronized (statusLock) {
            status = CameraPhotoSyncStatus.builder()
                    .running(true)
                    .trigger(trigger)
                    .startedAt(LocalDateTime.now())
                    .message("Starting")
                    .build();
        }
        try {
            executor.submit(() -> runSync(trigger, hoursOverride));
        } catch (RuntimeException e) {
            running.set(false);
            update(s -> {
                s.setRunning(false);
                s.setFinishedAt(LocalDateTime.now());
                s.setMessage("Could not start: " + e.getMessage());
            });
        }
        return getStatus();
    }

    private interface StatusChange {
        void apply(CameraPhotoSyncStatus s);
    }

    private void update(StatusChange change) {
        synchronized (statusLock) {
            CameraPhotoSyncStatus copy = status.toBuilder().build();
            change.apply(copy);
            status = copy;
        }
    }

    private void runSync(String trigger, Integer hoursOverride) {
        boolean ok = false;
        try {
            // Fail fast (before pulling thousands of images from the cameras) if the folder is unusable.
            String storageProblem = photoService.storageProblem();
            if (storageProblem != null) {
                log.error("Camera photo sync cannot run: {}", storageProblem);
                update(s -> s.setMessage("Failed: " + storageProblem));
                return;
            }
            // Pictures the app already received from the cameras' live event stream.
            update(s -> s.setMessage("Importing saved captures"));
            try {
                importLocalCaptures();
            } catch (StorageException e) {
                update(s -> s.setMessage("Failed: " + e.getMessage()));
                return;
            } catch (Exception e) {
                log.warn("Importing saved captures failed: {}", e.getMessage());
            }
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.HOURS.toNanos(Math.max(maxRunHours, 1));
            List<CameraConfig> cameras = cameraRepository.findByIsActiveTrue();
            update(s -> {
                s.setCamerasTotal(cameras.size());
                s.setMessage(cameras.isEmpty() ? "No active cameras" : "Syncing");
            });
            int camerasWithErrors = 0;
            String stopReason = null;
            for (CameraConfig camera : cameras) {
                if (Thread.currentThread().isInterrupted()) {
                    stopReason = "Stopped: interrupted";
                    break;
                }
                if (System.nanoTime() > deadline) {
                    stopReason = "Stopped: time limit";
                    break;
                }
                update(s -> s.setMessage("Syncing " + camera.getCameraName()));
                try {
                    // Two sources on the camera: the pictures on its memory card (every face it
                    // snapped) and its match history (adds the names). A camera only counts as
                    // failed when neither could be read.
                    // The match history goes first: its photos carry the names, and the card
                    // download then leaves out the faces it already stored.
                    String historyProblem = null;
                    try {
                        syncCamera(camera, deadline, hoursOverride);
                    } catch (StorageException | TimeLimitException e) {
                        throw e;
                    } catch (Exception e) {
                        historyProblem = e.getMessage();
                    }
                    String cardProblem = cardEnabled ? null : "switched off";
                    int cardPictures = 0;
                    try {
                        cardPictures = syncCameraCard(camera, deadline, hoursOverride);
                    } catch (StorageException | TimeLimitException e) {
                        throw e;
                    } catch (Exception e) {
                        cardProblem = e.getMessage();
                        log.warn("Memory-card photo download failed for {} ({}): {}", camera.getCameraName(),
                                camera.getIpAddress(), cardProblem);
                    }
                    if (historyProblem != null) {
                        if (cardProblem != null || cardPictures == 0) {
                            throw new IllegalStateException("match history: " + historyProblem + "; memory card: "
                                    + (cardProblem != null ? cardProblem : "no pictures found"));
                        }
                        log.info("Match history of {} not read ({}); its memory-card pictures were read",
                                camera.getCameraName(), historyProblem);
                    } else if (cardProblem != null && cardEnabled) {
                        throw new IllegalStateException("memory card: " + cardProblem);
                    }
                } catch (StorageException e) {
                    camerasWithErrors++;
                    log.error("Camera photo sync stopped: {}", e.getMessage(), e.getCause());
                    stopReason = "Failed: " + e.getMessage();
                    break;
                } catch (TimeLimitException e) {
                    camerasWithErrors++;
                    log.warn("Camera photo sync stopped: time limit ({} h) reached on {}", maxRunHours,
                            camera.getCameraName());
                    stopReason = "Stopped: time limit";
                    break;
                } catch (Exception e) {
                    camerasWithErrors++;
                    log.warn("Camera photo sync failed for {} ({}): {}", camera.getCameraName(),
                            camera.getIpAddress(), e.getMessage());
                }
                update(s -> s.setCamerasDone(s.getCamerasDone() + 1));
            }
            // "Last successful sync" only moves when every camera was fully searched and archived.
            ok = stopReason == null && camerasWithErrors == 0;
            final int errors = camerasWithErrors;
            final String finalMessage = stopReason != null ? stopReason
                    : errors > 0 ? "Finished with errors on " + errors + " camera(s)" : "Finished";
            CameraPhotoSyncStatus s = status;
            log.info("Camera photo sync ({}) {}: {} found, {} downloaded, {} skipped, {} failed, {} camera errors",
                    trigger, finalMessage, s.getFound(), s.getDownloaded(), s.getSkipped(), s.getFailed(), errors);
            update(x -> x.setMessage(finalMessage));
        } catch (Throwable t) {
            log.error("Camera photo sync ({}) aborted: {}", trigger, t.getMessage(), t);
            update(s -> s.setMessage("Failed: " + t.getMessage()));
        } finally {
            LocalDateTime now = LocalDateTime.now();
            if (ok) {
                lastSuccessAt = now;
            }
            update(s -> {
                s.setRunning(false);
                s.setFinishedAt(now);
            });
            running.set(false);
        }
    }

    /** {@code <cameraId>_<yyyyMMdd>_<HHmmss>_<SSS>_<n>.jpg}, as written by FaceCaptureService. */
    private static final java.util.regex.Pattern CAPTURE_FILE =
            java.util.regex.Pattern.compile("(\\d+)_(\\d{8})_(\\d{6})_(\\d{3})(?:_\\d+)?\\.jpe?g");
    private static final java.time.format.DateTimeFormatter CAPTURE_FILE_TIME =
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");

    /**
     * Copy every picture of the capture folder ({@code {face-storage-dir}/captures}, filled by the
     * cameras' live event stream and emptied after 24 hours) into the archive. New captures are
     * archived as they arrive; this catches the ones stored before that, or missed. Details (who,
     * when) come from the capture's database row when it still exists, else from the file name.
     */
    private void importLocalCaptures() throws java.io.IOException {
        java.nio.file.Path dir = java.nio.file.Paths.get(faceStorageDir, "captures");
        if (!java.nio.file.Files.isDirectory(dir)) {
            return;
        }
        List<java.nio.file.Path> files;
        try (java.util.stream.Stream<java.nio.file.Path> stream = java.nio.file.Files.list(dir)) {
            files = stream.filter(java.nio.file.Files::isRegularFile).sorted().toList();
        }
        java.util.Map<Long, CameraConfig> cameras = new java.util.HashMap<>();
        for (CameraConfig camera : cameraRepository.findAll()) {
            cameras.put(camera.getId(), camera);
        }
        for (java.nio.file.Path file : files) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            String name = file.getFileName().toString();
            java.util.regex.Matcher m = CAPTURE_FILE.matcher(name);
            if (!m.matches()) {
                continue;
            }
            update(s -> s.setFound(s.getFound() + 1));
            String key = CameraPhotoService.captureFileKey(name);
            Outcome outcome;
            try {
                if (photoRepository.existsBySourceKey(key)) {
                    outcome = Outcome.SKIPPED;
                } else {
                    com.attendance.entity.FaceCapture capture =
                            captureRepository.findFirstByImageUrl("/faces/captures/" + name).orElse(null);
                    Long cameraId = capture != null && capture.getCameraId() != null
                            ? capture.getCameraId() : Long.valueOf(m.group(1));
                    LocalDateTime time = capture != null && capture.getCapturedAt() != null
                            ? capture.getCapturedAt()
                            : LocalDateTime.parse(m.group(2) + m.group(3) + m.group(4), CAPTURE_FILE_TIME);
                    // matchedEmployeeName is only set when the camera's match was resolved to an employee.
                    Employee employee = capture != null && capture.getMatchedEmployeeName() != null
                            && capture.getMatchedEmployeeId() != null
                            ? employeeRepository.findByEmployeeId(capture.getMatchedEmployeeId()).orElse(null) : null;
                    CameraConfig camera = cameras.get(cameraId);
                    byte[] jpeg = java.nio.file.Files.readAllBytes(file);
                    boolean saved = HikvisionIsapiClient.isImage(jpeg) && photoService.archiveLocal(key, cameraId,
                            camera != null ? camera.getCameraName()
                                    : capture != null ? capture.getCameraName() : null,
                            camera != null ? CameraPhotoService.roleOf(camera) : null,
                            time, jpeg,
                            employee != null ? employee.getId() : null,
                            employee != null ? employee.getFullName() : capture != null ? capture.getPersonName() : null,
                            employee != null ? employee.getEmployeeId()
                                    : capture != null ? capture.getMatchedEmployeeId() : null,
                            capture != null ? capture.getSimilarity() : null);
                    outcome = saved ? Outcome.DOWNLOADED : Outcome.SKIPPED;
                }
            } catch (java.io.IOException e) {
                update(s -> s.setFailed(s.getFailed() + 1));
                throw new StorageException("cannot write to storage folder " + photoService.baseDir() + ": " + e, e);
            } catch (Exception e) {
                log.debug("Capture file {} not imported: {}", name, e.getMessage());
                outcome = Outcome.FAILED;
            }
            final Outcome o = outcome;
            update(s -> {
                switch (o) {
                    case DOWNLOADED -> s.setDownloaded(s.getDownloaded() + 1);
                    case SKIPPED -> s.setSkipped(s.getSkipped() + 1);
                    case FAILED -> s.setFailed(s.getFailed() + 1);
                }
            });
        }
    }

    /** Largest picture still taken for a face when the file name does not say what the picture is. */
    @Value("${attendance.camera-photos.card-max-face-bytes:150000}")
    private long cardMaxFaceBytes;

    @Value("${attendance.camera-photos.card-enabled:true}")
    private boolean cardEnabled;

    /** Going back through "everything on the camera" stops after this many days without any picture. */
    private static final int CARD_EMPTY_DAYS_STOP = 30;

    /**
     * Download the face snapshots stored on the camera's memory card (the list of the camera's own
     * "Playback > Picture" page): every face the camera snapped, whether or not it reached the app
     * live. Background (whole scene) pictures are left out. Works day by day, newest first.
     */
    private int syncCameraCard(CameraConfig camera, long deadline, Integer hoursOverride) {
        if (!cardEnabled) {
            return 0;
        }
        int total = 0;
        LocalDateTime now = clockService.cameraNow(camera);
        int hours = hoursOverride != null ? hoursOverride : lookbackHours;
        boolean everything = hours >= ALL_HOURS;
        LocalDateTime oldest = now.minusHours(Math.max(hours, 1) + (long) Math.max(overlapHours, 0));
        int emptyDays = 0;
        int consecutiveFailures = 0;
        String problem = null;
        for (LocalDateTime to = now; to.isAfter(oldest); to = to.minusHours(24)) {
            if (Thread.currentThread().isInterrupted()) {
                return total;
            }
            if (System.nanoTime() > deadline) {
                throw new TimeLimitException();
            }
            LocalDateTime from = to.minusHours(24).isBefore(oldest) ? oldest : to.minusHours(24);
            HikvisionIsapiClient.SdPictureSearch result = isapiClient.searchSdPictures(camera, from, to, now);
            if (!result.complete) {
                problem = result.error;
                if (result.pictures.isEmpty()) {
                    break; // the camera refuses the search: older days would fail the same way
                }
            }
            List<HikvisionIsapiClient.SdPicture> faces = cardFaces(result.pictures);
            log.info("Memory card of {} {} .. {}: {} picture(s), {} face(s)", camera.getCameraName(), from, to,
                    result.pictures.size(), faces.size());
            if (result.pictures.isEmpty()) {
                if (everything && ++emptyDays >= CARD_EMPTY_DAYS_STOP) {
                    break;
                }
                continue;
            }
            emptyDays = 0;
            total += result.pictures.size();
            update(s -> s.setFound(s.getFound() + faces.size()));
            Set<String> existing = new HashSet<>(photoRepository.findSourceKeys(camera.getId(),
                    from.minusHours(1), to.plusHours(1)));
            // Faces that already arrived another way (live, match history) are not stored twice:
            // each such photo cancels ONE card face of the same moment, so several people snapped
            // in the same second are all kept.
            java.util.Map<Long, Integer> liveSeconds = new java.util.HashMap<>();
            for (LocalDateTime t : photoRepository.findCaptureTimesExcludingKeyPrefix(camera.getId(),
                    from.minusMinutes(1), to.plusMinutes(1), "sd|")) {
                liveSeconds.merge(t.toEpochSecond(java.time.ZoneOffset.UTC), 1, Integer::sum);
            }
            for (LocalDateTime t : photoRepository.findCaptureTimesByKeyPrefix(camera.getId(),
                    from.minusMinutes(1), to.plusMinutes(1), "sd|")) {
                consumeLive(liveSeconds, t.toEpochSecond(java.time.ZoneOffset.UTC));
            }
            for (HikvisionIsapiClient.SdPicture face : faces) {
                if (Thread.currentThread().isInterrupted()) {
                    return total;
                }
                if (System.nanoTime() > deadline) {
                    throw new TimeLimitException();
                }
                Outcome outcome;
                try {
                    outcome = saveCardFace(camera, face, existing, liveSeconds);
                } catch (java.io.IOException e) {
                    update(s -> s.setFailed(s.getFailed() + 1));
                    throw new StorageException("cannot write to storage folder " + photoService.baseDir() + ": " + e, e);
                } catch (Exception e) {
                    log.debug("Memory-card picture {} of {} not archived: {}", face.name, camera.getIpAddress(),
                            e.getMessage());
                    outcome = Outcome.FAILED;
                }
                final Outcome o = outcome;
                update(s -> {
                    switch (o) {
                        case DOWNLOADED -> s.setDownloaded(s.getDownloaded() + 1);
                        case SKIPPED -> s.setSkipped(s.getSkipped() + 1);
                        case FAILED -> s.setFailed(s.getFailed() + 1);
                    }
                });
                consecutiveFailures = outcome == Outcome.FAILED ? consecutiveFailures + 1 : 0;
                if (consecutiveFailures >= Math.max(maxConsecutiveFailures, 1)) {
                    throw new IllegalStateException(consecutiveFailures
                            + " memory-card pictures in a row could not be downloaded");
                }
            }
        }
        if (problem != null) {
            throw new IllegalStateException(problem);
        }
        return total;
    }

    private static String cardKey(CameraConfig camera, HikvisionIsapiClient.SdPicture face) {
        String key = "sd|" + camera.getId() + "|" + face.name;
        return key.length() > 255 ? "sd|" + camera.getId() + "|" + sha256Hex(face.name) : key;
    }

    /** Use up one live photo at this second (or the one before / after); false when there is none left. */
    private static boolean consumeLive(java.util.Map<Long, Integer> liveSeconds, long second) {
        for (long s : new long[]{second, second - 1, second + 1}) {
            Integer n = liveSeconds.get(s);
            if (n != null && n > 0) {
                liveSeconds.put(s, n - 1);
                return true;
            }
        }
        return false;
    }

    /**
     * The face snapshots among the card's pictures. The file name normally says it (FACE_SNAP /
     * BACKGROUND). When no name in the batch says anything, small pictures are taken as faces
     * (a face crop is a few dozen KB, a scene picture several hundred).
     */
    private List<HikvisionIsapiClient.SdPicture> cardFaces(List<HikvisionIsapiClient.SdPicture> pictures) {
        boolean namesTell = pictures.stream().anyMatch(p -> p.faceByName() != null);
        List<HikvisionIsapiClient.SdPicture> faces = new java.util.ArrayList<>();
        for (HikvisionIsapiClient.SdPicture p : pictures) {
            Boolean byName = p.faceByName();
            boolean face = namesTell ? Boolean.TRUE.equals(byName)
                    : p.size <= 0 || p.size <= cardMaxFaceBytes;
            if (face) {
                faces.add(p);
            }
        }
        return faces;
    }

    private Outcome saveCardFace(CameraConfig camera, HikvisionIsapiClient.SdPicture face, Set<String> existing,
                                 java.util.Map<Long, Integer> liveSeconds) throws java.io.IOException {
        String key = cardKey(camera, face);
        if (existing.contains(key)) {
            return Outcome.SKIPPED;
        }
        if (consumeLive(liveSeconds, face.captureTime.toEpochSecond(java.time.ZoneOffset.UTC))) {
            return Outcome.SKIPPED;
        }
        Optional<byte[]> jpeg = isapiClient.downloadSdPicture(camera, face);
        if (jpeg.isEmpty()) {
            return Outcome.FAILED;
        }
        boolean saved = photoService.archiveLocal(key, camera.getId(), camera.getCameraName(),
                CameraPhotoService.roleOf(camera), face.captureTime, jpeg.get(), null, null, null, null);
        existing.add(key);
        return saved ? Outcome.DOWNLOADED : Outcome.SKIPPED;
    }

    private void syncCamera(CameraConfig camera, long deadline, Integer hoursOverride) {
        // FCSearch must be queried in CAMERA time (snapTime is stamped by the camera clock).
        // Search overlapHours further back than the lookback so consecutive nightly windows always
        // overlap even when camera order, run duration or clock offset vary; sourceKey dedups.
        LocalDateTime to = clockService.cameraNow(camera);
        int hours = hoursOverride != null ? hoursOverride : lookbackHours;
        LocalDateTime from = to.minusHours(Math.max(hours, 1) + (long) Math.max(overlapHours, 0));
        // The per-camera cap is sized for the nightly 24h window; a longer manual range may hold far
        // more, so it is only bounded by the client's page guard and the run's time limit.
        int cap = hours > lookbackHours ? Math.max(maxResultsPerCamera, LONG_RANGE_MAX_RESULTS) : maxResultsPerCamera;
        HikvisionIsapiClient.CapturedFaces result =
                isapiClient.searchCapturedFaces(camera, from, to, cap, fcsearchEventType);
        List<HikvisionIsapiClient.FaceComparison> faces = result.faces;
        update(s -> s.setFound(s.getFound() + faces.size()));
        if (!faces.isEmpty()) {
            Set<String> existing = new HashSet<>(photoRepository.findSourceKeys(camera.getId(),
                    from.minusHours(1), to.plusHours(1)));
            ZoneId zone = ZoneId.systemDefault();
            int consecutiveFailures = 0;
            for (HikvisionIsapiClient.FaceComparison face : faces) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                if (System.nanoTime() > deadline) {
                    throw new TimeLimitException();
                }
                Outcome outcome;
                try {
                    outcome = saveFace(camera, face, zone, existing);
                } catch (StorageException e) {
                    update(s -> s.setFailed(s.getFailed() + 1));
                    throw e;
                } catch (Exception e) {
                    log.debug("Could not archive capture {} on {}: {}", face.snapTime, camera.getIpAddress(), e.getMessage());
                    outcome = Outcome.FAILED;
                }
                final Outcome o = outcome;
                update(s -> {
                    switch (o) {
                        case DOWNLOADED -> s.setDownloaded(s.getDownloaded() + 1);
                        case SKIPPED -> s.setSkipped(s.getSkipped() + 1);
                        case FAILED -> s.setFailed(s.getFailed() + 1);
                    }
                });
                consecutiveFailures = outcome == Outcome.FAILED ? consecutiveFailures + 1 : 0;
                if (consecutiveFailures >= Math.max(maxConsecutiveFailures, 1)) {
                    throw new IllegalStateException(consecutiveFailures
                            + " photo downloads failed in a row; camera skipped for this run");
                }
            }
        }
        if (!result.complete) {
            // Photos from the pages that did load are kept; the camera still counts as an error.
            throw new IllegalStateException(result.error);
        }
    }

    private long write(String relative, byte[] data) {
        try {
            return photoService.writeAtomically(relative, data);
        } catch (java.io.IOException e) {
            throw new StorageException("cannot write to storage folder " + photoService.baseDir()
                    + ": " + e, e);
        }
    }

    private enum Outcome { DOWNLOADED, SKIPPED, FAILED }

    private Outcome saveFace(CameraConfig camera, HikvisionIsapiClient.FaceComparison face, ZoneId zone,
                             Set<String> existing) throws Exception {
        if (face.snapPicUrl == null || face.snapPicUrl.isBlank()) {
            return Outcome.SKIPPED; // nothing to download
        }
        String sourceKey = sourceKey(camera.getId(), face);
        if (existing.contains(sourceKey) || photoRepository.existsBySourceKey(sourceKey)) {
            return Outcome.SKIPPED;
        }
        LocalDateTime captureTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(face.snapTimeMillis), zone);
        // The same face may already be archived from the live event stream (same camera, same moment).
        for (String prefix : new String[]{"file|", "pic|", "sd|"}) {
            if (photoRepository.existsByCameraIdAndCaptureTimeBetweenAndSourceKeyStartingWith(camera.getId(),
                    captureTime.minusSeconds(2), captureTime.plusSeconds(2), prefix)) {
                return Outcome.SKIPPED;
            }
        }
        Optional<byte[]> snap = isapiClient.downloadPicture(camera, face.snapPicUrl)
                .map(HikvisionIsapiClient::extractImage)
                .filter(HikvisionIsapiClient::isImage);
        if (snap.isEmpty()) {
            return Outcome.FAILED;
        }

        Employee employee = face.known ? resolveEmployee(camera, face) : null;
        String code = employee != null ? employee.getEmployeeId() : blankToNull(face.certificateNumber);
        String personName = blankToNull(face.name);
        if (personName == null && employee != null) {
            personName = employee.getFullName();
        }
        String shortHash = sha256Hex(sourceKey).substring(0, 10);

        String snapPath = CameraPhotoService.relativePath(captureTime, camera.getId(), face.known, code, shortHash, null);
        long size = write(snapPath, snap.get());

        String facePath = null;
        if (face.known && face.facePicUrl != null && !face.facePicUrl.isBlank()) {
            try {
                Optional<byte[]> enrolled = isapiClient.downloadPicture(camera, face.facePicUrl)
                        .map(HikvisionIsapiClient::extractImage)
                        .filter(HikvisionIsapiClient::isImage);
                if (enrolled.isPresent()) {
                    String path = CameraPhotoService.relativePath(captureTime, camera.getId(), true, code,
                            shortHash, "_face");
                    write(path, enrolled.get());
                    facePath = path;
                }
            } catch (StorageException e) {
                throw e;
            } catch (Exception e) {
                log.debug("Enrolled picture of {} not archived: {}", face.name, e.getMessage());
            }
        }

        CameraPhoto photo = CameraPhoto.builder()
                .cameraId(camera.getId())
                .cameraName(camera.getCameraName())
                .directionRole((camera.getDirectionRole() != null ? camera.getDirectionRole()
                        : CameraConfig.CameraDirection.AUTO).name())
                .captureTime(captureTime)
                .known(face.known)
                .employee(employee)
                .personName(personName)
                .employeeCode(code)
                .similarity(face.similarity)
                .snapPath(snapPath)
                .facePath(facePath)
                .sourceKey(sourceKey)
                .fileSize(size)
                .build();
        try {
            photoRepository.save(photo);
        } catch (DataIntegrityViolationException e) {
            return Outcome.SKIPPED; // same capture stored concurrently
        }
        existing.add(sourceKey);
        return Outcome.DOWNLOADED;
    }

    /** Same resolution as the match pipeline: ID number = Employee.employeeId, then the camera PID link. */
    private Employee resolveEmployee(CameraConfig camera, HikvisionIsapiClient.FaceComparison face) {
        try {
            if (face.certificateNumber != null && !face.certificateNumber.isBlank()) {
                Optional<Employee> byCode = employeeRepository.findByEmployeeId(face.certificateNumber.trim());
                if (byCode.isPresent()) {
                    return byCode.get();
                }
            }
            if (face.pid != null && !face.pid.isBlank()) {
                return targetRepository.findFirstByCameraIdAndPid(camera.getId(), face.pid.trim())
                        .map(t -> t.getEmployee().getId())
                        .flatMap(employeeRepository::findById)
                        .orElse(null);
            }
        } catch (Exception e) {
            log.debug("Employee lookup failed for {}: {}", face.certificateNumber, e.getMessage());
        }
        return null;
    }

    /** {@code cameraId|snapTime|pid-or-cert-or-snapUrl}; SHA-256 hex when longer than 255 chars. */
    static String sourceKey(Long cameraId, HikvisionIsapiClient.FaceComparison face) {
        String id = firstNonBlank(face.pid, face.certificateNumber, face.snapPicUrl);
        String key = cameraId + "|" + face.snapTime + "|" + (id != null ? id.trim() : "");
        return key.length() > 255 ? sha256Hex(key) : key;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
