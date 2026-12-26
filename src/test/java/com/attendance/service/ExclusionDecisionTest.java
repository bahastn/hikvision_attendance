package com.attendance.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The exclusion drop rule: threshold AND a margin over the best employee score. */
class ExclusionDecisionTest {

    private static final double THRESHOLD = 0.55;
    private static final double MARGIN = 0.06;

    @Test
    void employeeNarrowlyAheadGoesToReviewNotExcluded() {
        // Employee 0.57, guard 0.56: clears the 0.55 threshold but does not beat the employee by the
        // margin, so the face must NOT be excluded (it should go to review).
        assertFalse(ExclusionDecision.shouldExclude(0.56, 0.57, THRESHOLD, MARGIN));
    }

    @Test
    void clearGuardWithNoEmployeeCompetitionIsExcluded() {
        assertTrue(ExclusionDecision.shouldExclude(0.70, 0.40, THRESHOLD, MARGIN));
    }

    @Test
    void guardBeatingEmployeeByTheMarginIsExcluded() {
        // 0.63 >= 0.57 + 0.06 exactly.
        assertTrue(ExclusionDecision.shouldExclude(0.63, 0.57, THRESHOLD, MARGIN));
    }

    @Test
    void belowThresholdIsNeverExcluded() {
        assertFalse(ExclusionDecision.shouldExclude(0.54, 0.0, THRESHOLD, MARGIN));
    }

    @Test
    void guardJustUnderTheMarginGoesToReview() {
        // 0.62 < 0.57 + 0.06.
        assertFalse(ExclusionDecision.shouldExclude(0.62, 0.57, THRESHOLD, MARGIN));
    }
}
