// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.eval.leakage.LeakageV7;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * The S13 timing gate (§3, §8), as S11 ended: two sides (two copied worlds, or two doors) timed back to back, the order swapped each sample, so
 * load on the shared machine falls on both alike; the gate is the order-balanced paired shift of the medians, two-sided, within max(0.5 ms, 2%
 * of the median). K-S D and p (pooled, 600 a side) and the self-control are reported beside it and decide nothing.
 *
 * <p>On a shared machine one measurement can stray past the gate on noise alone (Tier C's search probes flipped a different probe on each
 * loaded run), so the judgement is made robust without moving the gate:
 * <ul>
 * <li>a first measurement within the gate is CLEAN, exactly as before;</li>
 * <li>a measurement whose whole bootstrap 95% interval of the paired shift lies beyond the gate is a FINDING: the shift is real on this machine's
 * own noise;</li>
 * <li>a measurement past the gate whose interval reaches back inside it is undecided: it is measured again, and from then on only a measurement
 * whose whole interval lies inside the gate counts as CLEAN (so measuring again can never wash a real shift out);</li>
 * <li>still undecided after {@link #ATTEMPTS} measurements, the probe refuses to judge: SHARED ({@link MachineShared}), which never passes.</li>
 * </ul>
 * A measurement taken while the machine is overloaded (the one-minute load average above {@link #maxLoad()}, by default the cores) never makes
 * a FINDING: an overloaded scheduler and a shared buffer cache can stretch one world's calls more than the other's, so the probe is measured
 * again and, if no quieter measurement settles it, refuses to judge (SHARED) rather than fail. It can still be CLEAN, by the rules above. A
 * planted leak's control is judged without this rule: its shift is far past the gate, and the control is there to show the gate can see one.
 */
public final class V7Timing {

    /** The gate, unchanged from S11 and the S13 contract. */
    public static final double MAX_SHIFT_MILLIS = 0.5, MAX_SHIFT_SHARE = 0.02;
    /**
     * K-S is reported pooled over 600 a side (§8). 100 pairs first warm both worlds' pools and caches: with 30, the first probe's first
     * measurement came out 4 ms apart and its next two within the gate.
     */
    public static final int SAMPLES = 600, WARM_UP = 100, ATTEMPTS = 3, BOOTSTRAP = 400;

    /** One timed call; returns its nanoseconds. */
    @FunctionalInterface
    public interface Call {
        long run() throws Exception;
    }

    public enum Verdict {
        CLEAN, FINDING, SHARED
    }

    /** One measurement of the two sides. Times in milliseconds. */
    public record Attempt(int samples, double medianA, double medianB, double pairedShift, double low, double high, double gate, double ksD, double ksP,
            double selfD, double load, int cores) {

        boolean within() {
            return Math.abs(pairedShift) <= gate;
        }

        boolean surelyOut() {
            return low > gate || high < -gate;
        }

        boolean surelyIn() {
            return low >= -gate && high <= gate;
        }

        Map<String, Object> figures() {
            return LeakageV7.figures("samples", samples, "medianAMillis", round(medianA), "medianBMillis", round(medianB), "pairedShiftMillis",
                    round(pairedShift), "interval95Millis", List.of(round(low), round(high)), "gateMillis", round(gate), "ksD", round(ksD), "ksP", round(ksP),
                    "selfControlD", round(selfD), "loadAverage", load, "cores", cores);
        }

        @Override
        public String toString() {
            return "n = " + samples + " a side, medians " + round(medianA) + " ms and " + round(medianB) + " ms, paired shift " + round(pairedShift)
                    + " ms (95% " + round(low) + " to " + round(high) + "; gate " + round(gate) + " ms), K-S D = " + round(ksD) + ", p = " + round(ksP)
                    + ", self-control D = " + round(selfD) + ", load " + load + " on " + cores + " cores";
        }
    }

    /** What the gate made of a probe, with every measurement it took. */
    public record Result(String what, Verdict verdict, List<Attempt> attempts) {

        public Attempt last() {
            return attempts.getLast();
        }

        public Map<String, Object> figures() {
            Map<String, Object> m = new LinkedHashMap<>(last().figures());
            m.put("verdict", verdict.name());
            m.put("maxLoadForAFinding", maxLoad());
            m.put("measurements", attempts.size());
            if (attempts.size() > 1) {
                m.put("pairedShiftsMillis", attempts.stream().map(a -> round(a.pairedShift())).toList());
            }
            return m;
        }

        @Override
        public String toString() {
            return what + ": " + verdict + " after " + attempts.size() + " measurement(s); last " + last();
        }
    }

    private V7Timing() {
    }

    /** {@link #judge(String, int, int, int, Call, Call)} with the contract's sample size. */
    public static Result judge(String what, Call a, Call b) throws Exception {
        return judge(what, WARM_UP, SAMPLES, ATTEMPTS, a, b);
    }

    /** A planted leak's control: the contract's sample size, and a shift surely past the gate is a FINDING however loaded the machine. */
    public static Result judgeControl(String what, Call a, Call b) throws Exception {
        return judge(what, WARM_UP, SAMPLES, ATTEMPTS, a, b, Double.POSITIVE_INFINITY);
    }

    /** Measures {@code a} against {@code b} until the gate can decide, at most {@code attempts} times (see the class comment). */
    public static Result judge(String what, int warmUp, int samples, int attempts, Call a, Call b) throws Exception {
        return judge(what, warmUp, samples, attempts, a, b, maxLoad());
    }

    static Result judge(String what, int warmUp, int samples, int attempts, Call a, Call b, double maxLoad) throws Exception {
        List<Attempt> seen = new ArrayList<>();
        boolean doubted = false;
        for (int k = 0; k < attempts; k++) {
            Attempt t = measure(warmUp, samples, a, b, what.hashCode() * 31L + k);
            seen.add(t);
            System.out.println("Leakage v7 timing " + what + " (measurement " + (k + 1) + "): " + t);
            if (doubted ? t.surelyIn() : t.within()) {
                return new Result(what, Verdict.CLEAN, seen);
            }
            if (t.surelyOut() && !(t.load() > maxLoad)) {
                return new Result(what, Verdict.FINDING, seen);
            }
            doubted = true;
        }
        return new Result(what, Verdict.SHARED, seen);
    }

    /** The load above which a measurement cannot make a FINDING: {@code -Dsuci.leakage.v7.max-load}, else the cores. */
    public static double maxLoad() {
        String v = System.getProperty("suci.leakage.v7.max-load", System.getenv("SUCI_LEAKAGE_V7_MAX_LOAD"));
        return v == null || v.isBlank() ? Runtime.getRuntime().availableProcessors() : Double.parseDouble(v.strip());
    }

    /**
     * Records the figures beside the gate and turns the verdict into the test's outcome: CLEAN passes, FINDING fails (an assertion: a finding,
     * or a control that fired when the caller expects one), SHARED aborts with {@link MachineShared}.
     */
    public static void require(String family, Result r) {
        LeakageV7Recorder.measured(family, r.what(), "the order-balanced paired shift and its interval decide; K-S is reported beside it", r.figures());
        switch (r.verdict()) {
            case CLEAN -> {
            }
            case FINDING -> throw new AssertionError("the time follows hidden data: " + r);
            case SHARED -> throw new MachineShared("The machine was too loaded to judge " + r.what() + ": repeat the run on a quieter machine (" + r + ").");
        }
    }

    /** A planted leak's control: it must be a FINDING; SHARED aborts as above, CLEAN means the probe is blind. */
    public static void requireFinding(String family, Result r) {
        LeakageV7Recorder.measured(family, r.what(), "the planted leak, which the gate must find", r.figures());
        switch (r.verdict()) {
            case FINDING -> {
            }
            case CLEAN -> throw new AssertionError("the planted leak went unseen: " + r);
            case SHARED -> throw new MachineShared("The machine was too loaded to judge the planted leak " + r.what() + " (" + r + ").");
        }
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
        double[] boot = new double[BOOTSTRAP];
        for (int k = 0; k < BOOTSTRAP; k++) {
            boot[k] = (median(resample(aFirst, r)) + median(resample(bFirst, r))) / 2 / 1e6;
        }
        Arrays.sort(boot);
        double ma = median(t[0]) / 1e6, mb = median(t[1]) / 1e6;
        double gate = Math.max(MAX_SHIFT_MILLIS, MAX_SHIFT_SHARE * ma);
        double[] load = load();
        return new Attempt(samples, ma, mb, shift, boot[(int) (BOOTSTRAP * 0.025)], boot[(int) Math.ceil(BOOTSTRAP * 0.975) - 1], gate,
                V6Timing.ksD(t[0], t[1]), V6Timing.ksP(t[0], t[1]), self(t[0]), load[0], (int) load[1]);
    }

    static double[] resample(double[] x, SplittableRandom r) {
        double[] out = new double[x.length];
        for (int i = 0; i < x.length; i++) {
            out[i] = x[r.nextInt(x.length)];
        }
        return out;
    }

    /** The one-minute load average and the cores (Linux; -1 elsewhere), for the record. */
    static double[] load() {
        int cores = Runtime.getRuntime().availableProcessors();
        try {
            Path p = Path.of("/proc/loadavg");
            if (Files.isReadable(p)) {
                return new double[] {Double.parseDouble(Files.readString(p).trim().split("\\s+")[0]), cores};
            }
        } catch (Exception ignored) {
            // the load is only reported
        }
        return new double[] {-1, cores};
    }

    static double self(double[] t) {
        double[] x = new double[(t.length + 1) / 2], y = new double[t.length / 2];
        for (int i = 0; i < t.length; i++) {
            (i % 2 == 0 ? x : y)[i / 2] = t[i];
        }
        return V6Timing.ksD(x, y);
    }

    public static double median(double[] t) {
        double[] s = t.clone();
        Arrays.sort(s);
        return s.length == 0 ? 0 : s[s.length / 2];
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
