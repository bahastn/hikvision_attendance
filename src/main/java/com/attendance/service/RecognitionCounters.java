package com.attendance.service;

import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Live, in-memory tally of what the recognition pipeline did <em>today</em>: how many captured faces
 * were matched by the camera, matched by the InsightFace fallback, or sent to the review queue. Used
 * for the Camera Photos header; the authoritative "excluded today" figure comes from the persistent
 * {@code face_exclusion_hits} table instead.
 *
 * <p>These counters reset when the app restarts and roll over at midnight (server time); they are a
 * running indicator, not an audited total.
 */
@Component
public class RecognitionCounters {

    private volatile LocalDate day = LocalDate.now();
    private final AtomicLong cameraMatched = new AtomicLong();
    private final AtomicLong insightfaceMatched = new AtomicLong();
    private final AtomicLong sentToReview = new AtomicLong();

    private synchronized void rolloverIfNeeded() {
        LocalDate today = LocalDate.now();
        if (!today.equals(day)) {
            day = today;
            cameraMatched.set(0);
            insightfaceMatched.set(0);
            sentToReview.set(0);
        }
    }

    public void incrementCameraMatched() {
        rolloverIfNeeded();
        cameraMatched.incrementAndGet();
    }

    public void incrementInsightFaceMatched() {
        rolloverIfNeeded();
        insightfaceMatched.incrementAndGet();
    }

    public void incrementSentToReview() {
        rolloverIfNeeded();
        sentToReview.incrementAndGet();
    }

    /** Today's counters as a map (camera, insightface, review). Excluded is added by the caller. */
    public Map<String, Object> snapshotToday() {
        rolloverIfNeeded();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cameraMatched", cameraMatched.get());
        out.put("insightfaceMatched", insightfaceMatched.get());
        out.put("sentToReview", sentToReview.get());
        return out;
    }
}
