package com.attendance.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * At startup, removes excluded people who have no photos — orphans left behind by the old
 * "create person, then reject the photo" bug. Best-effort and idempotent; never blocks startup.
 */
@Component
@Order(100)
@RequiredArgsConstructor
@Slf4j
public class FaceExclusionCleanupRunner implements ApplicationRunner {

    private final FaceExclusionService exclusionService;

    @Override
    public void run(ApplicationArguments args) {
        try {
            int removed = exclusionService.deleteEmptyPersons();
            if (removed > 0) {
                log.info("Startup cleanup removed {} empty excluded person(s)", removed);
            }
        } catch (Exception e) {
            log.warn("Startup cleanup of empty excluded people failed: {}", e.getMessage());
        }
    }
}
