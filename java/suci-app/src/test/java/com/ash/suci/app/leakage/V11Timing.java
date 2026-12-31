// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The S17 timing gate (design §7: "judged by V11Timing exactly as V10Timing"), which is S16's (§6, "judged as S13's v7 does"): two sides
 * timed interleaved, the order swapped each sample, so load on the shared machine falls on both alike; the gate is the order-balanced paired shift of the medians, two-sided, within max(0.5 ms, 2% of the median).
 * K-S D and p (pooled, 600 a side) and the self-control are reported beside it and decide nothing. One measurement is {@link V7Timing#measure},
 * unchanged, so v11 measures exactly as v7 and v10 did; what is new here is v11's own gate mode, load setting and recorder, and the planted shift.
 *
 * <p>The judgement is v7's, robust without moving the gate:
 * <ul>
 * <li>a first measurement within the gate is CLEAN;</li>
 * <li>a measurement whose whole bootstrap 95% interval of the paired shift lies beyond the gate is a FINDING;</li>
 * <li>a measurement past the gate whose interval reaches back inside it is undecided: it is measured again, and from then on only a measurement
 * whose whole interval lies inside the gate counts as CLEAN, so measuring again can never wash a real shift out;</li>
 * <li>still undecided after {@link #ATTEMPTS} measurements, the probe refuses to judge: SHARED ({@link V11Shared}), which never passes.</li>
 * </ul>
 * A measurement taken while the one-minute load is above {@link #maxLoad()} (by default the physical cores) never makes a FINDING. A SHARED
 * probe whose every measurement lay past the gate on the same side is "one-sided" and needs its own LIMITS line, {@code leakage-v11:<key>}
 * (S16 ruling 6).
 *
 * <p>The planted shift of twice the gate (S16 ruling 6): a spin of max(1 ms, 4% of the median) on one side of a real door, which the gate must
 * find as a FINDING in the same run ({@link #judgeTwiceGate}); not found, the probe is SHARED and the run cannot be more than VOID.
 *
 * <p>Gate mode ({@code -Dsuci.leakage.v11.gate=true} or {@code SUCI_LEAKAGE_V11_GATE=true}, {@code leakage-v11.sh --gate}) is the quiet run due
 * before the pilot bank (S18): every measurement must start and end with the one-minute load at most {@link #GATE_LOAD} (it waits for that),
 * no probe may end SHARED, and a machine whose load cannot be read is refused.
 */
public final class V11Timing {

    /** The gate (S11, S13, S15 §7, S16 §6). */
    public static final double MAX_SHIFT_MILLIS = V7Timing.MAX_SHIFT_MILLIS, MAX_SHIFT_SHARE = V7Timing.MAX_SHIFT_SHARE;
    /** 600 a side (§7); 100 pairs first warm both sides' pools and caches. */
    public static final int SAMPLES = 600, WARM_UP = 100, ATTEMPTS = 3;
    /** The most one-minute load a gate-mode measurement may start or end with. */
    public static final double GATE_LOAD = 3.0;
    /** How long gate mode waits for the load to fall before it gives up on the run. */
    static final long GATE_WAIT_MILLIS = 60 * 60_000L;

    public enum Verdict {
        CLEAN, FINDING, SHARED
    }

    /** What the gate made of a probe, with every measurement it took (v7's measurements: paired shift, interval, gate, K-S beside). */
    public record Result(String what, Verdict verdict, List<V7Timing.Attempt> attempts, boolean ownLoad) {

        public Result(String what, Verdict verdict, List<V7Timing.Attempt> attempts) {
            this(what, verdict, attempts, false);
        }

        public V7Timing.Attempt last() {
            return attempts.getLast();
        }

        /** A SHARED probe whose every measurement lay past the gate on the same side. */
        public boolean oneSided() {
            int side = attempts.getFirst().side();
            return verdict == Verdict.SHARED && side != 0 && attempts.stream().allMatch(a -> a.side() == side);
        }

        public Map<String, Object> figures() {
            Map<String, Object> m = new LinkedHashMap<>(last().figures());
            // not "verdict": that is the run's own key; the scripts read leakage-v11.verdict, never this
            m.put("probeVerdict", verdict.name());
            m.put("gate", "paired shift within max(" + MAX_SHIFT_MILLIS + " ms, " + (int) (MAX_SHIFT_SHARE * 100) + "% of the median), two-sided");
            m.put("maxLoadForAFinding", maxLoad());
            if (loadOverride() != null) {
                m.put("maxLoadOverride", loadOverride());
            }
            m.put("gateMode", gate());
            if (ownLoad) {
                m.put("ownLoad", true);   // gate mode: quiet once before its own work, no load rule in the measurement; otherwise the ordinary max-load rule
            }
            if (oneSided()) {
                m.put("oneSided", true);
            }
            m.put("measurements", attempts.size());
            if (attempts.size() > 1) {
                m.put("pairedShiftsMillis", attempts.stream().map(a -> V7Timing.round(a.pairedShift())).toList());
                m.put("ksDs", attempts.stream().map(a -> V7Timing.round(a.ksD())).toList());
            }
            return m;
        }

        @Override
        public String toString() {
            return what + ": " + verdict + (oneSided() ? " (one-sided: every measurement past the gate on the same side)" : "") + " after "
                    + attempts.size() + " measurement(s); last " + last() + (loadOverride() != null ? "; max-load override " + loadOverride() : "");
        }
    }

    private V11Timing() {
    }

    /** {@link #judge(String, int, int, int, V7Timing.Call, V7Timing.Call, double)} with the contract's sample size and the load rule. */
    public static Result judge(String what, V7Timing.Call a, V7Timing.Call b) throws Exception {
        return judge(what, WARM_UP, SAMPLES, ATTEMPTS, a, b, maxLoad());
    }

    /** Measures {@code a} against {@code b} until the gate can decide, at most {@code attempts} times (see the class comment). */
    static Result judge(String what, int warmUp, int samples, int attempts, V7Timing.Call a, V7Timing.Call b, double maxLoad) throws Exception {
        return judge(what, warmUp, samples, attempts, a, b, maxLoad, false);
    }

    /**
     * A probe whose own work is part of the machine's load (as leakage v9's t1, review B4), its figures marked {@code ownLoad}. Gate mode:
     * quiet once before its own work ({@link #awaitQuietBeforeOwnLoad}), no load rule in the measurement; otherwise the ordinary max-load rule
     * (the S15 ruling: a loaded shared machine ends SHARED, not FINDING).
     */
    public static Result judgeOwnLoad(String what, V7Timing.Call a, V7Timing.Call b) throws Exception {
        return judge(what, WARM_UP, SAMPLES, ATTEMPTS, a, b, gate() ? Double.POSITIVE_INFINITY : maxLoad(), true);
    }

    /** Gate mode: waits once for a quiet machine before a probe starts its own load (no-op otherwise). */
    public static void awaitQuietBeforeOwnLoad(String what) throws InterruptedException {
        if (gate()) {
            if (V7Timing.load()[0] < 0) {
                throw new IllegalStateException("Gate mode needs the machine's one-minute load, and this machine does not give it.");
            }
            awaitQuiet(what);
        }
    }

    static Result judge(String what, int warmUp, int samples, int attempts, V7Timing.Call a, V7Timing.Call b, double maxLoad, boolean ownLoad)
            throws Exception {
        List<V7Timing.Attempt> seen = new ArrayList<>();
        boolean doubted = false;
        boolean gate = gate() && !ownLoad;
        if (gate && V7Timing.load()[0] < 0) {
            throw new IllegalStateException("Gate mode needs the machine's one-minute load, and this machine does not give it.");
        }
        for (int k = 0; k < attempts; k++) {
            V7Timing.Attempt t;
            int tries = 0;
            do {
                if (gate) {
                    awaitQuiet(what);
                }
                t = V7Timing.measure(warmUp, samples, a, b, what.hashCode() * 31L + k + 1000L * tries++);
                if (gate && t.load() > GATE_LOAD) {
                    System.out.println("Leakage v11 timing " + what + ": the load rose to " + t.load() + " during the measurement; measuring again");
                }
            } while (gate && t.load() > GATE_LOAD && tries < 10);
            if (gate && t.load() > GATE_LOAD) {
                throw new AssertionError("Gate mode: the load did not stay at " + GATE_LOAD + " or less through a measurement of " + what + ".");
            }
            seen.add(t);
            System.out.println("Leakage v11 timing " + what + " (measurement " + (k + 1) + "): " + t);
            if (doubted ? t.surelyIn() : t.within()) {
                return new Result(what, Verdict.CLEAN, seen, ownLoad);
            }
            if (t.surelyOut() && !(t.load() > maxLoad)) {
                return new Result(what, Verdict.FINDING, seen, ownLoad);
            }
            doubted = true;
        }
        return new Result(what, Verdict.SHARED, seen, ownLoad);
    }

    /**
     * The planted shift of twice the gate on a real door: {@code b} with a spin of max(1 ms, 4% of {@code a}'s median) after it, against
     * {@code a}. The plant is sized from a warm-up of {@code a} alone; it is judged by the gate as every probe is, with the load rule left out
     * (a known shift is the control, so a loaded machine may still find it).
     */
    public static Result judgeTwiceGate(String what, V7Timing.Call a, V7Timing.Call b) throws Exception {
        double[] warm = new double[WARM_UP];
        for (int i = 0; i < WARM_UP; i++) {
            warm[i] = a.run();
        }
        long plant = plantNanos(V7Timing.median(warm) / 1e6);
        System.out.println("Leakage v11 timing " + what + ": the planted shift is " + V7Timing.round(plant / 1e6) + " ms");
        return judge(what + " (planted " + V7Timing.round(plant / 1e6) + " ms)", WARM_UP, SAMPLES, ATTEMPTS, a, () -> b.run() + spin(plant),
                Double.POSITIVE_INFINITY);
    }

    /** Twice the gate for a call of this median: max(1 ms, 4% of it), in nanoseconds. */
    public static long plantNanos(double medianMillis) {
        return Math.round(2 * Math.max(MAX_SHIFT_MILLIS, MAX_SHIFT_SHARE * medianMillis) * 1e6);
    }

    /** Spins (wall time, as a slower call would take) for at least {@code nanos}; returns the nanoseconds spent. */
    public static long spin(long nanos) {
        long t = System.nanoTime();
        while (System.nanoTime() - t < nanos) {
            Thread.onSpinWait();
        }
        return System.nanoTime() - t;
    }

    /** The load above which a measurement cannot make a FINDING: {@code -Dsuci.leakage.v11.max-load}, else the physical cores; the gate load in gate mode. */
    public static double maxLoad() {
        if (gate()) {
            return GATE_LOAD;
        }
        Double v = loadOverride();
        return v != null ? v : V7Timing.physicalCores();
    }

    /** The max-load override, if one was given (it is printed with every timing figure). */
    public static Double loadOverride() {
        String v = System.getProperty("suci.leakage.v11.max-load", System.getenv("SUCI_LEAKAGE_V11_MAX_LOAD"));
        return v == null || v.isBlank() ? null : Double.valueOf(v.strip());
    }

    /** Whether this is a gate-mode run. */
    public static boolean gate() {
        return Boolean.parseBoolean(System.getProperty("suci.leakage.v11.gate", System.getenv().getOrDefault("SUCI_LEAKAGE_V11_GATE", "false")).strip());
    }

    /** Gate mode: waits until the one-minute load is at most {@link #GATE_LOAD}, or fails the run after {@link #GATE_WAIT_MILLIS}. */
    static void awaitQuiet(String what) throws InterruptedException {
        long until = System.currentTimeMillis() + GATE_WAIT_MILLIS;
        double l;
        while ((l = V7Timing.load()[0]) > GATE_LOAD) {
            if (System.currentTimeMillis() > until) {
                throw new AssertionError("Gate mode: the machine's load stayed above " + GATE_LOAD + " (" + l + ") for an hour before " + what + ".");
            }
            Thread.sleep(10_000);
        }
    }

    /**
     * Records the figures beside the gate and turns the verdict into the test's outcome: CLEAN passes, FINDING fails (an assertion), SHARED
     * aborts with {@link V11Shared} (gate mode: fails).
     */
    public static void require(String family, Result r) {
        if (LeakageV11Recorder.active()) {
            LeakageV11Recorder.measured(family, r.what(), "the order-balanced paired shift and its interval decide; K-S is reported beside it", r.figures());
        }
        switch (r.verdict()) {
            case CLEAN -> {
            }
            case FINDING -> throw new AssertionError("the time follows hidden data: " + r);
            case SHARED -> {
                if (gate()) {
                    throw new AssertionError("Gate mode allows no undecided probe: " + r);
                }
                throw new V11Shared("The machine was too loaded to judge " + r.what() + ": repeat the run on a quieter machine (" + r + ").", r.oneSided());
            }
        }
    }

    /** The planted shift of twice the gate: it must be a FINDING. Not found, it is SHARED (the run is then VOID at best); gate mode fails. */
    public static void requireTwiceGate(String family, Result r) {
        if (LeakageV11Recorder.active()) {
            LeakageV11Recorder.measured(family, r.what(), "the planted shift of twice the gate, which the gate must find in the same run (S16 ruling 6)",
                    r.figures());
        }
        if (r.verdict() == Verdict.FINDING) {
            return;
        }
        if (gate()) {
            throw new AssertionError("Gate mode: the planted shift of twice the gate went unseen: " + r);
        }
        throw new V11Shared("The planted shift of twice the gate went unseen, so this run cannot count (" + r + ").", false);
    }

    /** Times one call. */
    public static long time(Runnable r) {
        long t = System.nanoTime();
        r.run();
        return System.nanoTime() - t;
    }
}
