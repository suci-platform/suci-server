// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The timing gate's judgement on sides of known cost: equal sides are never a finding, a 3 ms shift is never clean, noise is SHARED. */
class V7TimingTest {

    static long spin(long nanos) {
        long t = System.nanoTime();
        while (System.nanoTime() - t < nanos) {
            Thread.onSpinWait();
        }
        return System.nanoTime() - t;
    }

    @Test
    void equalSidesAreNotAFinding() throws Exception {
        V7Timing.Result r = V7Timing.judge("equal", 10, 200, 3, () -> spin(200_000), () -> spin(200_000));
        assertNotEquals(V7Timing.Verdict.FINDING, r.verdict(), r.toString());
    }

    @Test
    void aShiftWellPastTheGateIsAFinding() throws Exception {
        V7Timing.Result r = V7Timing.judge("shifted", 10, 200, 3, () -> spin(200_000), () -> spin(3_200_000), Double.POSITIVE_INFINITY);
        assertEquals(V7Timing.Verdict.FINDING, r.verdict(), r.toString());
    }

    @Test
    void onAnOverloadedMachineAShiftIsSharedNeverAFindingAndNeverClean() throws Exception {
        V7Timing.Result r = V7Timing.judge("shifted, loaded", 10, 200, 2, () -> spin(200_000), () -> spin(3_200_000), -1);
        assertEquals(V7Timing.Verdict.SHARED, r.verdict(), r.toString());
    }

    @Test
    void aMeasurementPastTheGateButInsideItsNoiseIsMeasuredAgainAndThenSharedNotClean() {
        // past the gate (0.5 ms) on every pair, but with an interval reaching back inside it: undecided each time, so SHARED, never CLEAN
        V7Timing.Attempt t = new V7Timing.Attempt(600, 1, 1.6, 0.6, 0.2, 1.0, 0.5, 0.1, 0.5, 0.05, -1, 8);
        assertEquals(false, t.within());
        assertEquals(false, t.surelyOut());
        assertEquals(false, t.surelyIn());
        V7Timing.Result shared = new V7Timing.Result("noisy", V7Timing.Verdict.SHARED, List.of(t, t, t));
        assertEquals(V7Timing.Verdict.SHARED, shared.verdict());
        // S13 review item 7: figures recorded while no v7 class is running would never be written, so they are refused
        assertEquals("Leakage v7 figures were recorded while no v7 test class was running.",
                assertThrows(IllegalStateException.class, () -> V7Timing.require("timing", shared)).getMessage());
    }

    @Test
    void thePlantedShiftOfTwiceTheGateIsFoundOnSidesOfKnownCost() throws Exception {
        assertEquals(1_000_000L, V7Timing.plantNanos(0.2), "twice the 0.5 ms floor");
        assertEquals(2_000_000L, V7Timing.plantNanos(50), "twice 2% of a 50 ms call");
        V7Timing.Result r = V7Timing.judgeTwiceGate("twice the gate", () -> spin(200_000), () -> spin(200_000));
        assertEquals(V7Timing.Verdict.FINDING, r.verdict(), r.toString());
    }

    @Test
    void aMachineSharedCarriesWhetherItWasOneSided() {
        org.junit.jupiter.api.Assertions.assertTrue(new MachineShared("x", true).oneSided());
        org.junit.jupiter.api.Assertions.assertFalse(new MachineShared("x").oneSided());
    }

    @Test
    void aSharedProbePastTheGateOnOneSideEveryTimeIsReportedOneSided() {
        V7Timing.Attempt above = new V7Timing.Attempt(600, 1, 1.6, 0.6, 0.2, 1.0, 0.5, 0.1, 0.5, 0.05, 30, 12);
        V7Timing.Attempt within = new V7Timing.Attempt(600, 1, 1.2, 0.2, -0.3, 0.7, 0.5, 0.1, 0.5, 0.05, 30, 12);
        V7Timing.Result one = new V7Timing.Result("one", V7Timing.Verdict.SHARED, List.of(above, above, above));
        V7Timing.Result mixed = new V7Timing.Result("mixed", V7Timing.Verdict.SHARED, List.of(above, within, above));
        assertEquals(true, one.oneSided());
        assertEquals(true, one.toString().contains("one-sided"));
        assertEquals(true, one.figures().containsKey("oneSided"));
        assertEquals(false, mixed.oneSided());
    }

    @Test
    void theLoadLimitIsThePhysicalCoresUnlessOverridden() {
        if (V7Timing.loadOverride() == null && !V7Timing.gate()) {
            assertEquals(V7Timing.physicalCores(), V7Timing.maxLoad());
        }
        assertEquals(true, V7Timing.physicalCores() >= 1 && V7Timing.physicalCores() <= Runtime.getRuntime().availableProcessors());
    }
}
