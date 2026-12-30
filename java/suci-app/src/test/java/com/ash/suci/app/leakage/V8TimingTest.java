// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The v8 timing gate's judgement on sides of known cost (no database): equal sides are never a finding, a shift far past the gate is never clean,
 * the gate is K-S at p ≤ 0.01 with D ≥ 0.1, an overloaded machine is SHARED, one-sided SHARED probes are marked, and the planted shift is
 * twice the v7 gate.
 */
class V8TimingTest {

    /** A measurement of known figures: K-S D and p, the bootstrap interval of D, and the paired shift (its sign says which side is slower). */
    static V8Timing.Attempt attempt(double d, double p, double dLow, double dHigh, double shift) {
        return new V8Timing.Attempt(600, 1, 1 + shift, shift, shift - 0.1, shift + 0.1, d, p, dLow, dHigh, 0.03, 1, 8);
    }

    @Test
    void theGateIsKsAtP001WithD01() {
        assertTrue(attempt(0.10, 0.01, 0.08, 0.12, 0.2).fails(), "p = 0.01 and D = 0.1 fail");
        assertFalse(attempt(0.099, 0.001, 0.08, 0.12, 0.2).fails(), "D under 0.1 passes, whatever p");
        assertFalse(attempt(0.2, 0.011, 0.15, 0.25, 0.2).fails(), "p above 0.01 passes, whatever D");
        assertTrue(attempt(0.2, 0.0001, 0.15, 0.25, 0.2).surelyFails());
        assertFalse(attempt(0.11, 0.002, 0.07, 0.15, 0.2).surelyFails(), "an interval reaching under 0.1 is undecided");
        assertTrue(attempt(0.05, 0.4, 0.03, 0.09, 0.0).clearlyPasses());
        assertFalse(attempt(0.09, 0.02, 0.06, 0.12, 0.0).clearlyPasses(), "passing, but not clearly: p under 0.05");
    }

    @Test
    void equalSidesAreNotAFinding() throws Exception {
        V8Timing.Result r = V8Timing.judge("equal", 10, 200, 3, () -> V8Timing.spin(200_000), () -> V8Timing.spin(200_000), Double.POSITIVE_INFINITY);
        assertNotEquals(V8Timing.Verdict.FINDING, r.verdict(), r.toString());
    }

    @Test
    void aShiftFarPastTheGateIsAFinding() throws Exception {
        V8Timing.Result r = V8Timing.judge("shifted", 10, 200, 3, () -> V8Timing.spin(200_000), () -> V8Timing.spin(3_200_000), Double.POSITIVE_INFINITY);
        assertEquals(V8Timing.Verdict.FINDING, r.verdict(), r.toString());
    }

    @Test
    void onAnOverloadedMachineAShiftIsSharedAndOneSided() throws Exception {
        V8Timing.Result r = V8Timing.judge("shifted, loaded", 10, 200, 2, () -> V8Timing.spin(200_000), () -> V8Timing.spin(3_200_000), -1);
        assertEquals(V8Timing.Verdict.SHARED, r.verdict(), r.toString());
        assertTrue(r.oneSided(), "every measurement past the gate with the second side slower: " + r);
        assertEquals(true, r.figures().get("oneSided"));
    }

    @Test
    void aSharedProbeIsAbortedOneSidedOrNotAndAFindingFails() {
        V8Timing.Attempt above = attempt(0.11, 0.002, 0.07, 0.15, 0.3);
        V8Timing.Attempt below = attempt(0.11, 0.002, 0.07, 0.15, -0.3);
        V8Timing.Attempt within = attempt(0.05, 0.3, 0.03, 0.09, 0.1);
        V8Timing.Result one = new V8Timing.Result("one", V8Timing.Verdict.SHARED, List.of(above, above, above));
        V8Timing.Result flipped = new V8Timing.Result("flipped", V8Timing.Verdict.SHARED, List.of(above, below, above));
        V8Timing.Result mixed = new V8Timing.Result("mixed", V8Timing.Verdict.SHARED, List.of(above, within, above));
        assertTrue(one.oneSided());
        assertFalse(flipped.oneSided(), "the slower side changed");
        assertFalse(mixed.oneSided());
        LeakageV8Recorder.outsideTheResult(V8TimingTest.class, () -> {
            if (!V8Timing.gate()) {
                V8Shared s = assertThrows(V8Shared.class, () -> V8Timing.require("timing", one));
                assertTrue(s.oneSided());
                assertFalse(assertThrows(V8Shared.class, () -> V8Timing.require("timing", mixed)).oneSided());
            }
            assertThrows(AssertionError.class, () -> V8Timing.require("timing", new V8Timing.Result("leak", V8Timing.Verdict.FINDING, List.of(above))));
        });
    }

    @Test
    void thePlantedShiftIsTwiceTheV7Gate() {
        assertEquals(1_000_000L, V8Timing.plantNanos(2.0), "a 2 ms call: twice 0.5 ms");
        assertEquals(4_000_000L, V8Timing.plantNanos(100.0), "a 100 ms call: twice 2%");
    }

    @Test
    void thePlantedShiftOnACheapCallIsFound() throws Exception {
        // a 0.5 ms call and the same call with the 1 ms plant: K-S must find it, as the run's own control must
        V8Timing.Result r = V8Timing.judge("planted", 10, 200, 3, () -> V8Timing.spin(500_000), () -> V8Timing.spin(500_000) + V8Timing.spin(V8Timing.plantNanos(0.5)),
                Double.POSITIVE_INFINITY);
        assertEquals(V8Timing.Verdict.FINDING, r.verdict(), r.toString());
    }

    @Test
    void theLoadLimitIsThePhysicalCoresUnlessOverridden() {
        if (V8Timing.loadOverride() == null && !V8Timing.gate()) {
            assertEquals(V7Timing.physicalCores(), V8Timing.maxLoad());
        }
    }
}
