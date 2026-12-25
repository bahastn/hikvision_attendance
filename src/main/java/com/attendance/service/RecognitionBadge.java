package com.attendance.service;

import java.util.Locale;

/**
 * Canonical mapping from a stored recognizer source to the badge shown on capture cards and in the
 * attendance list ("Camera 87%", "InsightFace 72%", "Manual", "Review"). Pure and unit-tested; the
 * page's JavaScript mirrors the same CSS classes, label keys and show-score rule.
 *
 * <p>A null or unknown source maps to {@link Kind#CAMERA}: historical rows and the plain camera path
 * leave the source unset, and those faces came from the camera. InsightFace gets its own colour.
 */
public final class RecognitionBadge {

    private RecognitionBadge() {
    }

    public enum Kind {CAMERA, INSIGHTFACE, MANUAL, REVIEW}

    /**
     * @param kind      the recognizer
     * @param cssClass  CSS class for the badge pill
     * @param labelKey  messages*.properties key for the badge text
     * @param showScore whether a similarity score accompanies the label (Manual has none)
     */
    public record Badge(Kind kind, String cssClass, String labelKey, boolean showScore) {
    }

    public static Badge of(String source) {
        String s = source == null ? "CAMERA" : source.trim().toUpperCase(Locale.ROOT);
        return switch (s) {
            case "INSIGHTFACE" -> new Badge(Kind.INSIGHTFACE, "badge-insightface", "badge.recognizer.insightface", true);
            case "MANUAL" -> new Badge(Kind.MANUAL, "badge-manual", "badge.recognizer.manual", false);
            case "REVIEW" -> new Badge(Kind.REVIEW, "badge-review", "badge.recognizer.review", true);
            default -> new Badge(Kind.CAMERA, "badge-camera", "badge.recognizer.camera", true);
        };
    }
}
