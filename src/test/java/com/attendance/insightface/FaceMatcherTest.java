package com.attendance.insightface;

import com.attendance.service.insightface.FaceMatcher;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class FaceMatcherTest {

    @Test
    void cosineOfIdenticalVectorsIsOne() {
        float[] v = {1f, 2f, 3f};
        assertEquals(1.0, FaceMatcher.cosine(v, v), 1e-9);
    }

    @Test
    void cosineOfOrthogonalVectorsIsZero() {
        assertEquals(0.0, FaceMatcher.cosine(new float[]{1f, 0f}, new float[]{0f, 1f}), 1e-9);
    }

    @Test
    void cosineHandlesNullEmptyAndMismatchedLength() {
        assertEquals(0.0, FaceMatcher.cosine(null, new float[]{1f}), 0);
        assertEquals(0.0, FaceMatcher.cosine(new float[0], new float[0]), 0);
        assertEquals(0.0, FaceMatcher.cosine(new float[]{1f}, new float[]{1f, 2f}), 0);
        assertEquals(0.0, FaceMatcher.cosine(new float[]{0f, 0f}, new float[]{1f, 1f}), 0);
    }

    @Test
    void bestMatchPicksHighestScore() {
        Map<Long, float[]> gallery = new HashMap<>();
        gallery.put(1L, new float[]{1f, 0f});
        gallery.put(2L, new float[]{0f, 1f});
        gallery.put(3L, new float[]{1f, 1f});

        Optional<FaceMatcher.Candidate> best = FaceMatcher.bestMatch(new float[]{1f, 0.1f}, gallery);
        assertTrue(best.isPresent());
        assertEquals(1L, best.get().employeeDbId());
    }

    @Test
    void bestMatchEmptyWhenGalleryOrProbeEmpty() {
        assertTrue(FaceMatcher.bestMatch(new float[]{1f}, Map.of()).isEmpty());
        assertTrue(FaceMatcher.bestMatch(new float[0], Map.of(1L, new float[]{1f})).isEmpty());
    }

    @Test
    void bandMapsScoreToConfidence() {
        double low = 0.40;
        double high = 0.60;
        assertEquals(FaceMatcher.Band.HIGH, FaceMatcher.band(0.90, low, high));
        assertEquals(FaceMatcher.Band.HIGH, FaceMatcher.band(0.60, low, high)); // boundary is HIGH
        assertEquals(FaceMatcher.Band.UNCERTAIN, FaceMatcher.band(0.50, low, high));
        assertEquals(FaceMatcher.Band.UNCERTAIN, FaceMatcher.band(0.40, low, high)); // boundary is UNCERTAIN
        assertEquals(FaceMatcher.Band.NO_MATCH, FaceMatcher.band(0.39, low, high));
        assertEquals(FaceMatcher.Band.NO_MATCH, FaceMatcher.band(0.0, low, high));
    }
}
