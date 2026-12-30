// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.eval.leakage.LeakageV8;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * The S14 timing gate (§7, "K-S, pooled, 600 per side, failing at p ≤ 0.01 with D ≥ 0.1"): two sides timed back to back, the order swapped
 * each sample, so load on the shared machine falls on both alike; the two sides' 600 times each are compared by the two-sample
 * Kolmogorov-Smirnov test, and a probe fails when p ≤ 0.01 and D ≥ 0.1. The order-balanced paired shift of the medians and its bootstrap
 * interval (S11's gate, v7's) are reported beside it and decide nothing.
 *
 * <p>On a shared machine one measurement can stray past the gate on noise alone, so the judgement is made robust without moving the gate (as
 * v7 did for its gate):
 * <ul>
 * <li>a first measurement that K-S does not fail is CLEAN;</li>
 * <li>a measurement K-S fails whose bootstrap 95% interval of D lies wholly at or past 0.1 is a FINDING: the difference is real on this
 * machine's own noise;</li>
 * <li>a measurement K-S fails whose interval reaches back under 0.1 is undecided: it is measured again, and from then on only a measurement K-S
 * clearly passes (p above 0.05) counts as CLEAN, so measuring again can never wash a real difference out;</li>
 * <li>still undecided after {@link #ATTEMPTS} measurements, the probe refuses to judge: SHARED ({@link V8Shared}), which never passes.</li>
 * </ul>
 * A measurement taken while the machine is overloaded (the one-minute load above {@link #maxLoad()}, by default the physical cores) never makes a
 * FINDING. A SHARED probe whose every measurement K-S failed with the slower side the same is "one-sided", and needs its own LIMITS line
 * (S16 ruling 6).
 *
 * <p>The planted shift of twice the gate (S16 ruling 6; S13 review item 3): the gate a v7 run allowed was a paired shift of max(0.5 ms, 2% of
 * the median), so the plant is max(1 ms, 4% of the median), spun on one side of a real door's call, and K-S must find it in the same run
 * ({@link #judgeTwiceGate}); not found, the probe is SHARED and the run cannot be more than VOID.
 *
 * <p>Gate mode ({@code -Dsuci.leakage.v8.gate=true} or {@code SUCI_LEAKAGE_V8_GATE=true}, {@code leakage-v8.sh --gate}) is the quiet run due
 * before the pilot bank (S18): every measurement must start and end with the one-minute load at most {@link #GATE_LOAD} (it waits for that),
 * no probe may end SHARED, and a machine whose load cannot be read is refused.
 */
public final class V8Timing {

    /** The gate (S14 §7). */
    public static final double KS_P = 0.01, KS_D = 0.1;
    /** A K-S result clearly inside the gate, which a measurement after a doubtful one must reach to count as CLEAN. */
    public static final double CLEAR_P = 0.05;
    /** The paired-shift gate of v7, reported beside K-S and used to size the planted shift (twice it). */
    public static final double V7_SHIFT_MILLIS = 0.5, V7_SHIFT_SHARE = 0.02;
    /** 600 a side (§7); 100 pairs first warm both sides' pools and caches. */
    public static final int SAMPLES = 600, WARM_UP = 100, ATTEMPTS = 3, BOOTSTRAP = 400;
    /** The most one-minute load a gate-mode measurement may start or end with. */
    public static final double GATE_LOAD = 3.0;
    /** How long gate mode waits for the load to fall before it gives up on the run. */
    static final long GATE_WAIT_MILLIS = 60 * 60_000L;

    /** One timed call; returns its nanoseconds. */
    @FunctionalInterface
    public interface Call {
        long run() throws Exception;
    }

    public enum Verdict {
        CLEAN, FINDING, SHARED
    }

    /** One measurement of the two sides. Times in milliseconds. */
    public record Attempt(int samples, double medianA, double medianB, double pairedShift, double shiftLow, double shiftHigh, double ksD, double ksP,
            double dLow, double dHigh, double selfD, double load, int cores) {

        /** K-S fails: p ≤ 0.01 with D ≥ 0.1. */
        public boolean fails() {
            return ksP <= KS_P && ksD >= KS_D;
        }

        /** K-S fails and the whole bootstrap interval of D lies at or past the gate. */
        public boolean surelyFails() {
            return fails() && dLow >= KS_D;
        }

        /** K-S clearly passes: p above {@link #CLEAR_P} and D under the gate. */
        public boolean clearlyPasses() {
            return !fails() && ksP > CLEAR_P && ksD < KS_D;
        }

        /** Which side is slower when K-S fails: 1 the second, -1 the first; 0 when K-S does not fail. */
        public int side() {
            return !fails() ? 0 : pairedShift >= 0 ? 1 : -1;
        }

        Map<String, Object> figures() {
            return LeakageV8.figures("samples", samples, "medianAMillis", round(medianA), "medianBMillis", round(medianB), "ksD", round(ksD), "ksP",
                    round(ksP), "ksDInterval95", List.of(round(dLow), round(dHigh)), "gate", "p <= " + KS_P + " with D >= " + KS_D, "pairedShiftMillis",
                    round(pairedShift), "pairedShiftInterval95Millis", List.of(round(shiftLow), round(shiftHigh)), "selfControlD", round(selfD),
                    "loadAverage", load, "cores", cores);
        }

        @Override
        public String toString() {
            return "n = " + samples + " a side, medians " + round(medianA) + " ms and " + round(medianB) + " ms, K-S D = " + round(ksD) + " (95% "
                    + round(dLow) + " to " + round(dHigh) + "), p = " + round(ksP) + " (gate: p <= " + KS_P + " with D >= " + KS_D + "), paired shift "
                    + round(pairedShift) + " ms, self-control D = " + round(selfD) + ", load " + load + " on " + cores + " cores";
        }
    }

    /** What the gate made of a probe, with every measurement it took. */
    public record Result(String what, Verdict verdict, List<Attempt> attempts) {

        public Attempt last() {
            return attempts.getLast();
        }

        /** A SHARED probe whose every measurement K-S failed with the same side slower. */
        public boolean oneSided() {
            int side = attempts.getFirst().side();
            return verdict == Verdict.SHARED && side != 0 && attempts.stream().allMatch(a -> a.side() == side);
        }

        public Map<String, Object> figures() {
            Map<String, Object> m = new LinkedHashMap<>(last().figures());
            // not "verdict": that is the run's own key; the scripts read leakage-v8.verdict, never this
            m.put("probeVerdict", verdict.name());
            m.put("maxLoadForAFinding", maxLoad());
            if (loadOverride() != null) {
                m.put("maxLoadOverride", loadOverride());
            }
            m.put("gateMode", gate());
            if (oneSided()) {
                m.put("oneSided", true);
            }
            m.put("measurements", attempts.size());
            if (attempts.size() > 1) {
                m.put("ksDs", attempts.stream().map(a -> round(a.ksD())).toList());
                m.put("ksPs", attempts.stream().map(a -> round(a.ksP())).toList());
            }
            return m;
        }

        @Override
        public String toString() {
            return what + ": " + verdict + (oneSided() ? " (one-sided: K-S failed every measurement with the same side slower)" : "") + " after "
                    + attempts.size() + " measurement(s); last " + last() + (loadOverride() != null ? "; max-load override " + loadOverride() : "");
        }
    }

    private V8Timing() {
    }

    /** {@link #judge(String, int, int, int, Call, Call, double)} with the contract's sample size and the load rule. */
    public static Result judge(String what, Call a, Call b) throws Exception {
        return judge(what, WARM_UP, SAMPLES, ATTEMPTS, a, b, maxLoad());
    }

    /** Measures {@code a} against {@code b} until the gate can decide, at most {@code attempts} times (see the class comment). */
    static Result judge(String what, int warmUp, int samples, int attempts, Call a, Call b, double maxLoad) throws Exception {
        List<Attempt> seen = new ArrayList<>();
        boolean doubted = false;
        boolean gate = gate();
        if (gate && load()[0] < 0) {
            throw new IllegalStateException("Gate mode needs the machine's one-minute load, and this machine does not give it.");
        }
        for (int k = 0; k < attempts; k++) {
            Attempt t;
            int tries = 0;
            do {
                if (gate) {
                    awaitQuiet(what);
                }
                t = measure(warmUp, samples, a, b, what.hashCode() * 31L + k + 1000L * tries++);
                if (gate && t.load() > GATE_LOAD) {
                    System.out.println("Leakage v8 timing " + what + ": the load rose to " + t.load() + " during the measurement; measuring again");
                }
            } while (gate && t.load() > GATE_LOAD && tries < 10);
            if (gate && t.load() > GATE_LOAD) {
                throw new AssertionError("Gate mode: the load did not stay at " + GATE_LOAD + " or less through a measurement of " + what + ".");
            }
            seen.add(t);
            System.out.println("Leakage v8 timing " + what + " (measurement " + (k + 1) + "): " + t);
            if (doubted ? t.clearlyPasses() : !t.fails()) {
                return new Result(what, Verdict.CLEAN, seen);
            }
            if (t.surelyFails() && !(t.load() > maxLoad)) {
                return new Result(what, Verdict.FINDING, seen);
            }
            doubted = true;
        }
        return new Result(what, Verdict.SHARED, seen);
    }

    /**
     * The planted shift of twice the gate on a real door: {@code b} with a spin of max(1 ms, 4% of {@code a}'s median) after it, against
     * {@code a}. The plant is sized from a first warm-up of {@code a} alone; it is judged by K-S as every probe is, with the load rule left out
     * (a known shift is the control, so a loaded machine may still find it).
     */
    public static Result judgeTwiceGate(String what, Call a, Call b) throws Exception {
        double[] warm = new double[WARM_UP];
        for (int i = 0; i < WARM_UP; i++) {
            warm[i] = a.run();
        }
        long plant = plantNanos(median(warm) / 1e6);
        System.out.println("Leakage v8 timing " + what + ": the planted shift is " + round(plant / 1e6) + " ms");
        return judge(what + " (planted " + round(plant / 1e6) + " ms)", WARM_UP, SAMPLES, ATTEMPTS, a, () -> b.run() + spin(plant), Double.POSITIVE_INFINITY);
    }

    /** Twice the v7 gate for a call of this median: max(1 ms, 4% of it), in nanoseconds. */
    public static long plantNanos(double medianMillis) {
        return Math.round(2 * Math.max(V7_SHIFT_MILLIS, V7_SHIFT_SHARE * medianMillis) * 1e6);
    }

    /** Spins (wall time, as a slower call would take) for at least {@code nanos}; returns the nanoseconds spent. */
    public static long spin(long nanos) {
        long t = System.nanoTime();
        while (System.nanoTime() - t < nanos) {
            Thread.onSpinWait();
        }
        return System.nanoTime() - t;
    }

    /** The load above which a measurement cannot make a FINDING: {@code -Dsuci.leakage.v8.max-load}, else the physical cores; the gate load in gate mode. */
    public static double maxLoad() {
        if (gate()) {
            return GATE_LOAD;
        }
        Double v = loadOverride();
        return v != null ? v : V7Timing.physicalCores();
    }

    /** The max-load override, if one was given (it is printed with every timing figure). */
    public static Double loadOverride() {
        String v = System.getProperty("suci.leakage.v8.max-load", System.getenv("SUCI_LEAKAGE_V8_MAX_LOAD"));
        return v == null || v.isBlank() ? null : Double.valueOf(v.strip());
    }

    /** Whether this is a gate-mode run. */
    public static boolean gate() {
        return Boolean.parseBoolean(System.getProperty("suci.leakage.v8.gate", System.getenv().getOrDefault("SUCI_LEAKAGE_V8_GATE", "false")).strip());
    }

    /** Gate mode: waits until the one-minute load is at most {@link #GATE_LOAD}, or fails the run after {@link #GATE_WAIT_MILLIS}. */
    static void awaitQuiet(String what) throws InterruptedException {
        long until = System.currentTimeMillis() + GATE_WAIT_MILLIS;
        double l;
        while ((l = load()[0]) > GATE_LOAD) {
            if (System.currentTimeMillis() > until) {
                throw new AssertionError("Gate mode: the machine's load stayed above " + GATE_LOAD + " (" + l + ") for an hour before " + what + ".");
            }
            Thread.sleep(10_000);
        }
    }

    /**
     * Records the figures beside the gate and turns the verdict into the test's outcome: CLEAN passes, FINDING fails (an assertion), SHARED
     * aborts with {@link V8Shared} (gate mode: fails).
     */
    public static void require(String family, Result r) {
        LeakageV8Recorder.measured(family, r.what(), "K-S decides (p <= 0.01 with D >= 0.1); the paired shift is reported beside it", r.figures());
        switch (r.verdict()) {
            case CLEAN -> {
            }
            case FINDING -> throw new AssertionError("the time follows hidden data: " + r);
            case SHARED -> {
                if (gate()) {
                    throw new AssertionError("Gate mode allows no undecided probe: " + r);
                }
                throw new V8Shared("The machine was too loaded to judge " + r.what() + ": repeat the run on a quieter machine (" + r + ").", r.oneSided());
            }
        }
    }

    /** The planted shift of twice the gate: it must be a FINDING. Not found, it is SHARED (the run is then VOID at best); gate mode fails. */
    public static void requireTwiceGate(String family, Result r) {
        LeakageV8Recorder.measured(family, r.what(), "the planted shift of twice the gate, which K-S must find in the same run (S16 ruling 6)", r.figures());
        if (r.verdict() == Verdict.FINDING) {
            return;
        }
        if (gate()) {
            throw new AssertionError("Gate mode: the planted shift of twice the gate went unseen: " + r);
        }
        throw new V8Shared("The planted shift of twice the gate went unseen, so this run cannot count (" + r + ").", false);
    }

    /** Times {@code a} and {@code b} back to back {@code samples} times after {@code warmUp}, {@code a} first in even samples and second in odd. */
    static Attempt measure(int warmUp, int samples, Call a, Call b, long seed) throws Exception {
        double[][] t = new double[2][samples];
        for (int i = -warmUp; i < samples; i++) {
            boolean aFirst = Math.floorMod(i, 2) == 0;
            long first = aFirst ? a.run() : b.run();
            long second = aFirst ? b.run() : a.run();
            if (i >= 0) {
                t[0][i] = aFirst ? first : second;
                t[1][i] = aFirst ? second : first;
            }
        }
        double[] aFirst = new double[(samples + 1) / 2], bFirst = new double[samples / 2];
        for (int i = 0; i < samples; i++) {
            (i % 2 == 0 ? aFirst : bFirst)[i / 2] = t[1][i] - t[0][i];
        }
        double shift = (median(aFirst) + median(bFirst)) / 2 / 1e6;
        SplittableRandom r = new SplittableRandom(seed);
        double[] bootShift = new double[BOOTSTRAP], bootD = new double[BOOTSTRAP];
        double[] x = new double[samples], y = new double[samples];
        for (int k = 0; k < BOOTSTRAP; k++) {
            bootShift[k] = (median(V7Timing.resample(aFirst, r)) + median(V7Timing.resample(bFirst, r))) / 2 / 1e6;
            for (int i = 0; i < samples; i++) {
                int j = r.nextInt(samples);                   // pairs resampled whole, so the interleaving is kept
                x[i] = t[0][j];
                y[i] = t[1][j];
            }
            bootD[k] = V6Timing.ksD(x, y);
        }
        Arrays.sort(bootShift);
        Arrays.sort(bootD);
        int lo = (int) (BOOTSTRAP * 0.025), hi = (int) Math.ceil(BOOTSTRAP * 0.975) - 1;
        double ma = median(t[0]) / 1e6, mb = median(t[1]) / 1e6;
        double[] load = load();
        return new Attempt(samples, ma, mb, shift, bootShift[lo], bootShift[hi], V6Timing.ksD(t[0], t[1]), V6Timing.ksP(t[0], t[1]), bootD[lo], bootD[hi],
                V7Timing.self(t[0]), load[0], (int) load[1]);
    }

    /** The one-minute load average (Linux; -1 elsewhere) and the physical cores, for the record. */
    static double[] load() {
        return V7Timing.load();
    }

    public static double median(double[] t) {
        return V7Timing.median(t);
    }

    static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    /** Times one call. */
    public static long time(Runnable r) {
        long t = System.nanoTime();
        r.run();
        return System.nanoTime() - t;
    }
}
