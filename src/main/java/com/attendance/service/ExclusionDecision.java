package com.attendance.service;

/**
 * Pure rule for dropping a captured face as an excluded person (a guard or other worker standing in
 * front of the cameras). A face is excluded only when the best exclusion-gallery score both clears
 * the exclusion threshold <em>and</em> beats InsightFace's best employee score by at least the match
 * margin. The margin stops a face that looks almost equally like an employee and an excluded person
 * from being silently dropped — that face goes to review instead.
 */
public final class ExclusionDecision {

    private ExclusionDecision() {
    }

    /**
     * @param exclusionScore   best cosine score against the excluded people's photos
     * @param employeeBestScore InsightFace's best employee score for the same face (0 if none)
     * @param threshold        {@code insightface.exclusion.threshold}
     * @param minMargin        {@code insightface.match.min-margin}
     */
    public static boolean shouldExclude(double exclusionScore, double employeeBestScore,
                                        double threshold, double minMargin) {
        return exclusionScore >= threshold
                && exclusionScore >= employeeBestScore + minMargin;
    }
}
