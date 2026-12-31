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
 * A measurement taken while the machine is overloaded (the one-minute load average above {@link #maxLoad()}, by default the physical cores) never makes
 * a FINDING: an overloaded scheduler and a shared buffer cache can stretch one world's calls more than the other's, so the probe is measured
 * again and, if no quieter measurement settles it, refuses to judge (SHARED) rather than fail. It can still be CLEAN, by the rules above. A
 * planted leak's control is judged without this rule: its shift is far past the gate, and the control is there to show the gate can see one.
 * A SHARED probe whose every measurement lay past the gate on the same side is reported "one-sided": a shift the load only kept from being
 * judged, which a quiet run must settle.
 *
 * <p>Gate mode ({@code -Dsuci.leakage.v7.gate=true} or {@code SUCI_LEAKAGE_V7_GATE=true}, {@code leakage-v7.sh --gate}) is the quiet run
 * due before the pilot bank (S18): every measurement must start and end with the one-minute load at most {@link #GATE_LOAD} (it waits for that, and
 * measures again if the load rose meanwhile), and SHARED is not allowed: a probe still undecided fails.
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

    /** Gate mode's one sentence where the load cannot be read (off Linux): the run cannot be called quiet. */
    static final String UNKNOWN_LOAD = "Gate mode cannot read this machine's load, so it cannot know the machine is quiet: run the quiet run on Linux.";

    /** The most one-minute load a gate-mode measurement may start or end with. */
    public static final double GATE_LOAD = 3.0;
    /** How long gate mode waits for the load to fall before it gives up on the run. */
    static final long GATE_WAIT_MILLIS = 60 * 60_000L;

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

        /** Which side of the gate the shift lies: 1 above, -1 below, 0 within. */
        int side() {
            return pairedShift > gate ? 1 : pairedShift < -gate ? -1 : 0;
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

        /** A SHARED probe whose every measurement lay past the gate on the same side. */
        public boolean oneSided() {
            int side = attempts.getFirst().side();
            return verdict == Verdict.SHARED && side != 0 && attempts.stream().allMatch(a -> a.side() == side);
        }

        public Map<String, Object> figures() {
            Map<String, Object> m = new LinkedHashMap<>(last().figures());
            // not "verdict": that is the run's own key; the scripts read leakage-v7.verdict, never this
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
                m.put("pairedShiftsMillis", attempts.stream().map(a -> round(a.pairedShift())).toList());
            }
            return m;
        }

        @Override
        public String toString() {
            return what + ": " + verdict + (oneSided() ? " (one-sided: every measurement past the gate on the same side)" : "") + " after "
                    + attempts.size() + " measurement(s); last " + last() + (loadOverride() != null ? "; max-load override " + loadOverride() : "");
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
        boolean gate = gate();
        if (gate && load()[0] < 0) {
            // S13 review item 4: a machine whose load cannot be read would pass as quiet at once; gate mode refuses it instead
            throw new IllegalStateException(UNKNOWN_LOAD);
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
                    System.out.println("Leakage v7 timing " + what + ": the load rose to " + t.load() + " during the measurement; measuring again");
                }
            } while (gate && t.load() > GATE_LOAD && tries < 10);
            if (gate && t.load() > GATE_LOAD) {
                throw new AssertionError("Gate mode: the load did not stay at " + GATE_LOAD + " or less through a measurement of " + what + ".");
            }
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

    /** The load above which a measurement cannot make a FINDING: {@code -Dsuci.leakage.v7.max-load}, else the physical cores; the gate load in gate mode. */
    public static double maxLoad() {
        if (gate()) {
            return GATE_LOAD;
        }
        Double v = loadOverride();
        return v != null ? v : physicalCores();
    }

    /** The max-load override, if one was given (it is printed with every timing figure). */
    public static Double loadOverride() {
        String v = System.getProperty("suci.leakage.v7.max-load", System.getenv("SUCI_LEAKAGE_V7_MAX_LOAD"));
        return v == null || v.isBlank() ? null : Double.valueOf(v.strip());
    }

    /** Whether this is a gate-mode run. */
    public static boolean gate() {
        return Boolean.parseBoolean(System.getProperty("suci.leakage.v7.gate", System.getenv().getOrDefault("SUCI_LEAKAGE_V7_GATE", "false")).strip());
    }

    /** The physical cores (distinct core and package pairs on Linux; hyperthreads are not cores to a timing judgement), else the processors. */
    public static int physicalCores() {
        try {
            java.util.Set<String> cores = new java.util.HashSet<>();
            try (var cpus = Files.newDirectoryStream(Path.of("/sys/devices/system/cpu"), "cpu[0-9]*")) {
                for (Path cpu : cpus) {
                    Path core = cpu.resolve("topology/core_id"), pkg = cpu.resolve("topology/physical_package_id");
                    if (Files.isReadable(core) && Files.isReadable(pkg)) {
                        cores.add(Files.readString(pkg).trim() + ":" + Files.readString(core).trim());
                    }
                }
            }
            if (!cores.isEmpty()) {
                return cores.size();
            }
        } catch (Exception ignored) {
            // not Linux, or no topology: the processors stand in
        }
        return Runtime.getRuntime().availableProcessors();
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
     * Records the figures beside the gate and turns the verdict into the test's outcome: CLEAN passes, FINDING fails (an assertion: a finding,
     * or a control that fired when the caller expects one), SHARED aborts with {@link MachineShared}.
     */
    public static void require(String family, Result r) {
        LeakageV7Recorder.measured(family, r.what(), "the order-balanced paired shift and its interval decide; K-S is reported beside it", r.figures());
        switch (r.verdict()) {
            case CLEAN -> {
            }
            case FINDING -> throw new AssertionError("the time follows hidden data: " + r);
            case SHARED -> {
                if (gate()) {
                    throw new AssertionError("Gate mode allows no undecided probe: " + r);
                }
                throw new MachineShared("The machine was too loaded to judge " + r.what() + ": repeat the run on a quieter machine (" + r + ").",
                        r.oneSided());
            }
        }
    }

    /**
     * The planted shift of twice the gate on a real door (S13 review item 3): {@code b} followed by a spin of max(1 ms, 4% of {@code a}'s median),
     * against {@code a}, judged without the load rule. It must be a FINDING. Not found, the probe is SHARED (the run is then VOID at best) and
     * gate mode fails: a shift far past the gate shows the gate works, this one shows a 1 ms leak could be seen on this machine today.
     */
    public static Result judgeTwiceGate(String what, Call a, Call b) throws Exception {
        double[] warm = new double[WARM_UP];
        for (int i = 0; i < WARM_UP; i++) {
            warm[i] = a.run();
        }
        long plant = plantNanos(median(warm) / 1e6);
        return judge(what + " (planted " + round(plant / 1e6) + " ms)", WARM_UP, SAMPLES, ATTEMPTS, a, () -> b.run() + spin(plant), Double.POSITIVE_INFINITY);
    }

    /** Twice the gate for a call of this median: max(1 ms, 4% of it), in nanoseconds. */
    public static long plantNanos(double medianMillis) {
        return Math.round(2 * Math.max(MAX_SHIFT_MILLIS, MAX_SHIFT_SHARE * medianMillis) * 1e6);
    }

    /** Spins (wall time, as a slower call would take) for at least {@code nanos}; returns the nanoseconds spent. */
    static long spin(long nanos) {
        long t = System.nanoTime();
        while (System.nanoTime() - t < nanos) {
            Thread.onSpinWait();
        }
        return System.nanoTime() - t;
    }

    /** The planted shift of twice the gate must be a FINDING; unseen it is SHARED (VOID at best), and gate mode fails. */
    public static void requireTwiceGate(String family, Result r) {
        LeakageV7Recorder.measured(family, r.what(), "the planted shift of twice the gate, which the gate must find in the same run", r.figures());
        if (r.verdict() == Verdict.FINDING) {
            return;
        }
        if (gate()) {
            throw new AssertionError("Gate mode: the planted shift of twice the gate went unseen: " + r);
        }
        throw new MachineShared("The planted shift of twice the gate went unseen, so this run cannot count (" + r + ").");
    }

    /** A planted leak's control: it must be a FINDING; SHARED aborts as above, CLEAN means the probe is blind. */
    public static void requireFinding(String family, Result r) {
        LeakageV7Recorder.measured(family, r.what(), "the planted leak, which the gate must find", r.figures());
        switch (r.verdict()) {
            case FINDING -> {
            }
            case CLEAN -> throw new AssertionError("the planted leak went unseen: " + r);
            case SHARED -> {
                if (gate()) {
                    throw new AssertionError("Gate mode allows no undecided control: " + r);
                }
                throw new MachineShared("The machine was too loaded to judge the planted leak " + r.what() + " (" + r + ").");
            }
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

    /** The one-minute load average (Linux; -1 elsewhere) and the physical cores, for the record. */
    static double[] load() {
        int cores = physicalCores();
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
