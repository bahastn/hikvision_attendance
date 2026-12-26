package com.attendance.service.insightface;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * At startup: migrates old single embeddings into face samples, then (when enabled) kicks off the
 * enrollment-sample backfill. Kept separate from
 * {@link InsightFaceBackfillService} so the {@code @Async} service stays a plain CGLIB-proxied bean
 * (injectable by its concrete type), while this runner is the interface bean Spring Boot invokes.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class InsightFaceBackfillRunner implements ApplicationRunner {

    private final InsightFaceService insightFaceService;
    private final InsightFaceBackfillService backfillService;
    private final FaceSampleService sampleService;
    private final InsightFaceGallery gallery;

    @Value("${insightface.backfill-on-startup:true}")
    private boolean backfillOnStartup;

    /** Wait this long after boot before starting the backfill, so it never competes with the surge
     * of camera events right after a restart (and the CPU stays free for live recognition). */
    @Value("${insightface.backfill-startup-delay-ms:120000}")
    private long backfillStartupDelayMs;

    @Override
    public void run(ApplicationArguments args) {
        if (!insightFaceService.isEnabled()) {
            return;
        }
        // Move embeddings from the old one-per-employee table into face samples (no-op once done).
        try {
            if (sampleService.migrateLegacyEmbeddings() > 0) {
                gallery.reloadAll();
            }
        } catch (Exception e) {
            log.warn("Migrating legacy InsightFace embeddings failed: {}", e.getMessage());
        }
        if (!backfillOnStartup) {
            return;
        }
        // Do NOT block startup: wait on a daemon thread, then kick off the (BULK-priority) backfill.
        long delay = Math.max(0, backfillStartupDelayMs);
        log.info("InsightFace backfill-on-startup enabled; starting in {}s (background)", delay / 1000);
        Thread t = new Thread(() -> {
            try {
                if (delay > 0) {
                    Thread.sleep(delay);
                }
                backfillService.backfillAsync();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "insightface-backfill-startup");
        t.setDaemon(true);
        t.start();
    }
}
