package com.attendance.service.insightface;

/**
 * Pure rules for rotating an employee's face samples when a new system-added (learned / manual)
 * sample arrives. The enrollment photo and uploaded photos are never counted here: only the
 * learned/manual pool rotates, and only it is ever evicted.
 *
 * <p>Two caps apply: at most {@code maxLearned} learned/manual samples, and at most {@code maxTotal}
 * samples overall. The oldest learned/manual samples are dropped to make room for one more; if even
 * dropping all of them cannot get the total below {@code maxTotal} (because uploaded/enrollment
 * photos already fill it), there is no room.
 */
public final class SampleRotation {

    private SampleRotation() {
    }

    /**
     * How many of the oldest learned/manual samples must be removed before adding one more.
     *
     * @param learnedCount current number of learned/manual samples
     * @param total        current number of samples of all sources
     * @param maxLearned   cap on learned/manual samples
     * @param maxTotal     cap on all samples
     */
    public static int evictionCount(int learnedCount, long total, int maxLearned, int maxTotal) {
        int remove = 0;
        while (remove < learnedCount
                && (learnedCount - remove >= maxLearned || total - remove >= maxTotal)) {
            remove++;
        }
        return remove;
    }

    /** Whether adding one sample after removing {@code evictionCount} keeps the total within the cap. */
    public static boolean hasRoom(long total, int evictionCount, int maxTotal) {
        return total - evictionCount < maxTotal;
    }
}
