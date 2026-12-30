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
 * The v10 timing gate's judgement on sides of known cost (no database): equal sides are never a finding, a shift far past the gate is never
 * clean, the gate is the paired shift within max(0.5 ms, 2%) either way, an overloaded machine is SHARED, one-sided SHARED probes are marked,
 * and the planted shift is twice the gate and found on a cheap call.
 */
class V10TimingTest {

    /** A measurement of known figures: the paired shift, its interval, and a gate of 0.5 ms. */
    static V7Timing.Attempt attempt(double shift, double low, double high) {
        return new V7Timing.Attempt(600, 1, 1 + shift, shift, low, high, 0.5, 0.05, 0.5, 0.03, 1, 8);
    }

    @Test
    void theGateIsThePairedShiftWithinHalfAMillisecondEitherWay() {
        assertTrue(attempt(0.5, 0.4, 0.6).within(), "0.5 ms is within");
        assertTrue(attempt(-0.5, -0.6, -0.4).within(), "two-sided");
        assertFalse(attempt(0.51, 0.45, 0.6).within());
        assertFalse(attempt(-0.51, -0.6, -0.45).within(), "a side faster past the gate is outside too");
        assertTrue(attempt(0.9, 0.6, 1.2).surelyOut());
        assertTrue(attempt(-0.9, -1.2, -0.6).surelyOut());
        assertFalse(attempt(0.6, 0.3, 0.9).surelyOut(), "an interval reaching back inside is undecided");
        assertTrue(attempt(0.1, -0.2, 0.3).surelyIn());
        assertFalse(attempt(0.1, -0.2, 0.6).surelyIn());
    }

    @Test
    void equalSidesAreNotAFinding() throws Exception {
        V10Timing.Result r = V10Timing.judge("equal", 10, 200, 3, () -> V10Timing.spin(200_000), () -> V10Timing.spin(200_000), Double.POSITIVE_INFINITY);
        assertNotEquals(V10Timing.Verdict.FINDING, r.verdict(), r.toString());
    }

    @Test
    void aShiftFarPastTheGateIsAFindingEitherWay() throws Exception {
        V10Timing.Result slower = V10Timing.judge("slower", 10, 200, 3, () -> V10Timing.spin(200_000), () -> V10Timing.spin(3_200_000), Double.POSITIVE_INFINITY);
        assertEquals(V10Timing.Verdict.FINDING, slower.verdict(), slower.toString());
        V10Timing.Result faster = V10Timing.judge("faster", 10, 200, 3, () -> V10Timing.spin(3_200_000), () -> V10Timing.spin(200_000), Double.POSITIVE_INFINITY);
        assertEquals(V10Timing.Verdict.FINDING, faster.verdict(), "the gate is two-sided: " + faster);
    }

    @Test
    void onAnOverloadedMachineAShiftIsSharedAndOneSided() throws Exception {
        V10Timing.Result r = V10Timing.judge("shifted, loaded", 10, 200, 2, () -> V10Timing.spin(200_000), () -> V10Timing.spin(3_200_000), -1);
        assertEquals(V10Timing.Verdict.SHARED, r.verdict(), r.toString());
        assertTrue(r.oneSided(), "every measurement past the gate on the same side: " + r);
        assertEquals(true, r.figures().get("oneSided"));
        assertEquals("SHARED", r.figures().get("probeVerdict"));
        assertFalse(r.figures().containsKey("verdict"), "never the run's own key");
    }

    @Test
    void aSharedProbeIsAbortedOneSidedOrNotAndAFindingFails() {
        V7Timing.Attempt above = attempt(0.7, 0.3, 1.1);
        V7Timing.Attempt below = attempt(-0.7, -1.1, -0.3);
        V7Timing.Attempt within = attempt(0.1, -0.2, 0.4);
        V10Timing.Result one = new V10Timing.Result("one", V10Timing.Verdict.SHARED, List.of(above, above, above));
        V10Timing.Result flipped = new V10Timing.Result("flipped", V10Timing.Verdict.SHARED, List.of(above, below, above));
        V10Timing.Result mixed = new V10Timing.Result("mixed", V10Timing.Verdict.SHARED, List.of(above, within, above));
        assertTrue(one.oneSided());
        assertFalse(flipped.oneSided(), "the slower side changed");
        assertFalse(mixed.oneSided());
        if (!V10Timing.gate()) {
            V10Shared s = assertThrows(V10Shared.class, () -> V10Timing.require("timing", one));
            assertTrue(s.oneSided());
            assertFalse(assertThrows(V10Shared.class, () -> V10Timing.require("timing", mixed)).oneSided());
        }
        assertThrows(AssertionError.class, () -> V10Timing.require("timing", new V10Timing.Result("leak", V10Timing.Verdict.FINDING, List.of(above))));
    }

    @Test
    void thePlantedShiftIsTwiceTheGate() {
        assertEquals(1_000_000L, V10Timing.plantNanos(2.0), "a 2 ms call: twice 0.5 ms");
        assertEquals(4_000_000L, V10Timing.plantNanos(100.0), "a 100 ms call: twice 2%");
    }

    @Test
    void thePlantedShiftOnACheapCallIsFound() throws Exception {
        // a 0.5 ms call and the same call with the 1 ms plant: the gate must find it, as the run's own control must
        V10Timing.Result r = V10Timing.judge("planted", 10, 200, 3, () -> V10Timing.spin(500_000),
                () -> V10Timing.spin(500_000) + V10Timing.spin(V10Timing.plantNanos(0.5)), Double.POSITIVE_INFINITY);
        assertEquals(V10Timing.Verdict.FINDING, r.verdict(), r.toString());
    }

    @Test
    void theLoadLimitIsThePhysicalCoresUnlessOverridden() {
        if (V10Timing.loadOverride() == null && !V10Timing.gate()) {
            assertEquals(V7Timing.physicalCores(), V10Timing.maxLoad());
        }
    }
}
