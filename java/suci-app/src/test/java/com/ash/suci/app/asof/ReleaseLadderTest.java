// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.asof;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The release ladder of ticks (Fable's leakage v8 ruling 4): ten steps of 50 ms × 2^k, the smallest at least the work's time. */
class ReleaseLadderTest {

    static final long MS = 1_000_000L;

    @Test
    void theStepsAre50msDoublingTenTimesUpTo25600ms() {
        ReleaseLadder l = new ReleaseLadder(ReleaseLadder.DEFAULT_FIRST_MS);
        List<Long> steps = new ArrayList<>();
        for (long elapsed = 0; elapsed <= l.lastNanos(); elapsed = l.releaseAfterNanos(elapsed) + 1) {
            steps.add(l.releaseAfterNanos(elapsed) / MS);
        }
        assertEquals(List.of(50L, 100L, 200L, 400L, 800L, 1_600L, 3_200L, 6_400L, 12_800L, 25_600L), steps);
        assertTrue(l.lastNanos() > 20_000 * MS, "the last step is above the 20 s statement budget");
    }

    @Test
    void anAnswerIsReleasedAtTheSmallestStepAtLeastItsWork() {
        ReleaseLadder l = new ReleaseLadder(50);
        assertEquals(50 * MS, l.releaseAfterNanos(0));
        assertEquals(50 * MS, l.releaseAfterNanos(1));
        assertEquals(50 * MS, l.releaseAfterNanos(50 * MS), "a step is at least the work, so exactly a step stays on it");
        assertEquals(100 * MS, l.releaseAfterNanos(50 * MS + 1));
        assertEquals(1_600 * MS, l.releaseAfterNanos(801 * MS));
        assertEquals(25_600 * MS, l.releaseAfterNanos(25_600 * MS));
        assertEquals(30_000 * MS, l.releaseAfterNanos(30_000 * MS), "past the last step: released at once");
    }

    @Test
    void theFirstStepIsASettingWithinBounds() {
        ReleaseLadder l = new ReleaseLadder(10);
        assertEquals(10 * MS, l.releaseAfterNanos(3 * MS));
        assertEquals(5_120 * MS, l.lastNanos());
        assertThrows(IllegalArgumentException.class, () -> new ReleaseLadder(0));
        assertThrows(IllegalArgumentException.class, () -> new ReleaseLadder(60_001));
    }

    @Test
    void awaitingReleasesAtTheStepAndNotBefore() {
        ReleaseLadder l = new ReleaseLadder(20);
        long start = System.nanoTime();
        l.awaitRelease(start);
        long took = System.nanoTime() - start;
        assertTrue(took >= 20 * MS, "released at the first step: " + took);
        long later = System.nanoTime() - 25 * MS;       // work that took 25 ms: the 40 ms step
        l.awaitRelease(later);
        assertTrue(System.nanoTime() - later >= 40 * MS);
    }

    @Test
    void anInterruptEndsTheWaitAndKeepsTheFlag() {
        ReleaseLadder l = new ReleaseLadder(10_000);
        Thread.currentThread().interrupt();
        long start = System.nanoTime();
        l.awaitRelease(start);
        assertTrue(System.nanoTime() - start < 5_000 * MS);
        assertTrue(Thread.interrupted(), "the flag is kept (and cleared here)");
        assertFalse(Thread.currentThread().isInterrupted());
    }
}
