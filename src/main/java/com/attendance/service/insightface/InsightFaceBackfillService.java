package com.attendance.service.insightface;

import com.attendance.entity.Employee;
import com.attendance.repository.EmployeeRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Builds InsightFace enrollment embeddings for active employees that have no sample yet. For each
 * one it finds a photo from (in order) the enrolled file on disk, the employee's {@code faceImageUrl},
 * or the photo still stored on a camera (see {@link InsightFacePhotoResolver}) — so employees
 * imported from the cameras, who never had an {@code enrolled/employee_{id}.jpg}, are covered too.
 *
 * <p>Runs at startup (when {@code insightface.backfill-on-startup=true}) and nightly, and on demand
 * from the "Rebuild InsightFace photos" button. Idempotent and best-effort: failures are logged,
 * never thrown, and never block startup (the work runs asynchronously).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class InsightFaceBackfillService {

    private final InsightFaceService insightFaceService;
    private final InsightFaceGallery gallery;
    private final EmployeeRepository employeeRepository;
    private final FaceSampleService sampleService;
    private final InsightFacePhotoResolver photoResolver;

    /** Names are capped per bucket so one huge run cannot bloat the response/log. */
    private static final int MAX_NAMES = 100;

    /** Counts of what happened, with the names behind the three problem buckets. */
    public record BackfillSummary(int total, int built, int alreadyHad, int noPhoto, int noFace, int failed,
                                  List<String> noPhotoNames, List<String> noFaceNames, List<String> failedNames) {
        static BackfillSummary empty() {
            return new BackfillSummary(0, 0, 0, 0, 0, 0, List.of(), List.of(), List.of());
        }
    }

    public record Progress(boolean running, int total, int done, int gallerySize, int gallerySamples,
                           BackfillSummary summary) {
    }

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile int progressTotal;
    private volatile int progressDone;
    private volatile BackfillSummary lastSummary;

    public Progress progress() {
        return new Progress(running.get(), progressTotal, progressDone,
                gallery.size(), gallery.sampleCount(), lastSummary);
    }

    public boolean isRunning() {
        return running.get();
    }

    /** Run the backfill off the calling thread (startup, nightly, or the admin button). */
    @Async
    public void backfillAsync() {
        if (!running.compareAndSet(false, true)) {
            log.info("InsightFace backfill already running; ignoring the new request");
            return;
        }
        try {
            lastSummary = backfill();
        } catch (Exception e) {
            log.warn("InsightFace backfill failed: {}", e.getMessage());
        } finally {
            running.set(false);
        }
    }

    /** Nightly top-up (02:30) so employees imported during the day get an embedding. */
    @Scheduled(cron = "${insightface.backfill-cron:0 30 2 * * *}")
    public void nightlyBackfill() {
        if (insightFaceService.isEnabled()) {
            backfillAsync();
        }
    }

    /**
     * Create enrollment samples for active employees that have no sample yet, trying every photo
     * source. Returns a summary. Safe to run repeatedly.
     */
    public BackfillSummary backfill() {
        if (!insightFaceService.isEnabled()) {
            return BackfillSummary.empty();
        }
        List<Employee> employees = employeeRepository.findByIsActiveTrue();
        progressTotal = employees.size();
        progressDone = 0;

        int built = 0, alreadyHad = 0, noPhoto = 0, noFace = 0, failed = 0;
        List<String> noPhotoNames = new ArrayList<>();
        List<String> noFaceNames = new ArrayList<>();
        List<String> failedNames = new ArrayList<>();

        for (Employee employee : employees) {
            try {
                if (employee.getId() == null) {
                    continue;
                }
                if (sampleService.hasEnrolledSample(employee.getId())) {
                    alreadyHad++;
                    continue;
                }
                byte[] jpeg = photoResolver.resolve(employee);
                if (jpeg == null) {
                    noPhoto++;
                    addName(noPhotoNames, employee);
                } else if (insightFaceService.embedAndStore(employee, jpeg)) {
                    built++;
                } else {
                    noFace++;
                    addName(noFaceNames, employee);
                }
            } catch (Exception e) {
                failed++;
                addName(failedNames, employee);
                log.debug("Backfill failed for employee {}: {}", employee.getEmployeeId(), e.getMessage());
            } finally {
                progressDone++;
                if (progressDone % 50 == 0) {
                    log.info("InsightFace backfill progress: {}/{} ({} built, {} already had, {} no photo, "
                                    + "{} no face, {} failed)",
                            progressDone, progressTotal, built, alreadyHad, noPhoto, noFace, failed);
                }
            }
        }

        BackfillSummary summary = new BackfillSummary(employees.size(), built, alreadyHad, noPhoto, noFace, failed,
                List.copyOf(noPhotoNames), List.copyOf(noFaceNames), List.copyOf(failedNames));
        log.info("InsightFace gallery: {} employees, {} photos; {} employee(s) have no usable photo "
                        + "(built {}, no face {}, failed {} this run)",
                gallery.size(), gallery.sampleCount(), noPhoto, built, noFace, failed);
        return summary;
    }

    private static void addName(List<String> names, Employee employee) {
        if (names.size() >= MAX_NAMES) {
            return;
        }
        String name = employee.getFullName() != null && !employee.getFullName().isBlank()
                ? employee.getFullName() : employee.getEmployeeId();
        names.add(name + " (" + employee.getEmployeeId() + ")");
    }
}
