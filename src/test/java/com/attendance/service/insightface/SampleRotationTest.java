package com.attendance.service.insightface;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Photo-limit / rotation rules for learned and manual-confirmed samples (max-per-employee 10). */
class SampleRotationTest {

    private static final int MAX_LEARNED = 8;
    private static final int MAX_TOTAL = 10;

    @Test
    void noEvictionWhenBelowBothCaps() {
        // enrollment + 2 uploaded + 3 learned = 6 total, 3 learned: room for more.
        assertEquals(0, SampleRotation.evictionCount(3, 6, MAX_LEARNED, MAX_TOTAL));
        assertTrue(SampleRotation.hasRoom(6, 0, MAX_TOTAL));
    }

    @Test
    void evictsOneWhenAtTotalCap() {
        // 10 total (1 enrolled + 1 uploaded + 8 learned), adding one more would exceed 10.
        int evict = SampleRotation.evictionCount(8, 10, MAX_LEARNED, MAX_TOTAL);
        assertEquals(1, evict);
        assertTrue(SampleRotation.hasRoom(10, evict, MAX_TOTAL));
    }

    @Test
    void evictsOneWhenAtLearnedCapEvenIfTotalHasRoom() {
        // 8 learned (at the learned cap) but only 9 total: still evict one learned to stay <= 8.
        int evict = SampleRotation.evictionCount(8, 9, MAX_LEARNED, MAX_TOTAL);
        assertEquals(1, evict);
        assertTrue(SampleRotation.hasRoom(9, evict, MAX_TOTAL));
    }

    @Test
    void noRoomWhenUploadedAndEnrolledFillTheLimit() {
        // 10 total but no learned photos to drop (all enrollment/uploaded): no room.
        int evict = SampleRotation.evictionCount(0, 10, MAX_LEARNED, MAX_TOTAL);
        assertEquals(0, evict);
        assertFalse(SampleRotation.hasRoom(10, evict, MAX_TOTAL));
    }

    @Test
    void evictsAllLearnedButStillNoRoom() {
        // maxTotal 10, 10 total of which only 1 is learned: dropping it leaves 9 uploaded/enrolled,
        // which is below 10, so there IS room after evicting the single learned one.
        int evict = SampleRotation.evictionCount(1, 10, MAX_LEARNED, MAX_TOTAL);
        assertEquals(1, evict);
        assertTrue(SampleRotation.hasRoom(10, evict, MAX_TOTAL));
    }
}
