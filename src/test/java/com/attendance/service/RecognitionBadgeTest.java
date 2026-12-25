package com.attendance.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Recognizer badge mapping (Camera / InsightFace / Manual / Review). */
class RecognitionBadgeTest {

    @Test
    void camera() {
        RecognitionBadge.Badge b = RecognitionBadge.of("CAMERA");
        assertEquals(RecognitionBadge.Kind.CAMERA, b.kind());
        assertEquals("badge-camera", b.cssClass());
        assertEquals("badge.recognizer.camera", b.labelKey());
        assertTrue(b.showScore());
    }

    @Test
    void insightface() {
        RecognitionBadge.Badge b = RecognitionBadge.of("INSIGHTFACE");
        assertEquals(RecognitionBadge.Kind.INSIGHTFACE, b.kind());
        assertEquals("badge-insightface", b.cssClass());
        assertTrue(b.showScore());
    }

    @Test
    void manualHasNoScore() {
        RecognitionBadge.Badge b = RecognitionBadge.of("MANUAL");
        assertEquals(RecognitionBadge.Kind.MANUAL, b.kind());
        assertEquals("badge-manual", b.cssClass());
        assertFalse(b.showScore());
    }

    @Test
    void review() {
        assertEquals(RecognitionBadge.Kind.REVIEW, RecognitionBadge.of("REVIEW").kind());
    }

    @Test
    void nullAndUnknownFallBackToCamera() {
        assertEquals(RecognitionBadge.Kind.CAMERA, RecognitionBadge.of(null).kind());
        assertEquals(RecognitionBadge.Kind.CAMERA, RecognitionBadge.of("something-else").kind());
    }

    @Test
    void caseAndWhitespaceInsensitive() {
        assertEquals(RecognitionBadge.Kind.INSIGHTFACE, RecognitionBadge.of("  insightface ").kind());
    }
}
