// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.eval.leakage.LeakageV6;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Leakage v6 timing, as the S11 search gate has it: two doors (or two worlds) timed back to back, the order swapped each sample, so load on
 * the shared machine falls on both alike; the gate is the order-balanced paired shift of the medians, two-sided, within max(0.5 ms, 2% of the
 * median); K-S D and p, and the self-control (one side's alternate samples against each other), are reported beside it.
 */
public final class V6Timing {

    public static final double MAX_SHIFT_MILLIS = 0.5, MAX_SHIFT_SHARE = 0.02;

    /** One timed call; returns its nanoseconds. */
    @FunctionalInterface
    public interface Call {
        long run() throws Exception;
    }

    /** Two sides timed interleaved, with what the gate makes of them. */
    public record Result(String what, int samples, double medianA, double medianB, double pairedShiftMillis, double gateMillis, double ksD, double ksP,
            double selfD) {

        public boolean withinGate() {
            return Math.abs(pairedShiftMillis) <= gateMillis;
        }

        public Map<String, Object> figures() {
            return LeakageV6.figures("samples", samples, "medianAMillis", round(medianA / 1e6), "medianBMillis", round(medianB / 1e6), "pairedShiftMillis",
                    round(pairedShiftMillis), "gateMillis", round(gateMillis), "ksD", round(ksD), "ksP", round(ksP), "selfControlD", round(selfD));
        }

        @Override
        public String toString() {
            return what + ": n = " + samples + " a side, medians " + round(medianA / 1e6) + " ms and " + round(medianB / 1e6) + " ms, paired shift "
                    + round(pairedShiftMillis) + " ms (gate " + round(gateMillis) + " ms), K-S D = " + round(ksD) + ", p = " + round(ksP)
                    + ", self-control D = " + round(selfD);
        }
    }

    private V6Timing() {
    }

    /** Times {@code a} and {@code b} back to back {@code samples} times after {@code warmUp}, {@code a} first in even samples and second in odd. */
    public static Result measure(String what, int warmUp, int samples, Call a, Call b) throws Exception {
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
        double ma = median(t[0]), mb = median(t[1]);
        double paired = paired(t) / 1e6;
        double gate = Math.max(MAX_SHIFT_MILLIS, MAX_SHIFT_SHARE * ma / 1e6);
        Result r = new Result(what, samples, ma, mb, paired, gate, ksD(t[0], t[1]), ksP(t[0], t[1]), self(t[0]));
        System.out.println("Leakage v6 timing " + r);
        return r;
    }

    /** The order-balanced paired shift (b less a): the median difference of each order's half, averaged, so the order effect cancels. */
    static double paired(double[][] t) {
        int n = t[0].length;
        double[] aFirst = new double[(n + 1) / 2], bFirst = new double[n / 2];
        for (int i = 0; i < n; i++) {
            (i % 2 == 0 ? aFirst : bFirst)[i / 2] = t[1][i] - t[0][i];
        }
        return (median(aFirst) + median(bFirst)) / 2;
    }

    static double self(double[] t) {
        List<Double> x = new ArrayList<>(), y = new ArrayList<>();
        for (int i = 0; i < t.length; i++) {
            (i % 2 == 0 ? x : y).add(t[i]);
        }
        return ksD(x.stream().mapToDouble(d -> d).toArray(), y.stream().mapToDouble(d -> d).toArray());
    }

    public static double median(double[] t) {
        double[] s = t.clone();
        Arrays.sort(s);
        return s.length == 0 ? 0 : s[s.length / 2];
    }

    /** The two-sample Kolmogorov-Smirnov statistic D. */
    public static double ksD(double[] x, double[] y) {
        double[] a = x.clone(), b = y.clone();
        Arrays.sort(a);
        Arrays.sort(b);
        int i = 0, j = 0;
        double d = 0;
        while (i < a.length && j < b.length) {
            double v = Math.min(a[i], b[j]);
            while (i < a.length && a[i] <= v) {
                i++;
            }
            while (j < b.length && b[j] <= v) {
                j++;
            }
            d = Math.max(d, Math.abs((double) i / a.length - (double) j / b.length));
        }
        return d;
    }

    /** Its p-value (the asymptotic distribution, with Stephens' correction). */
    public static double ksP(double[] x, double[] y) {
        double d = ksD(x, y);
        double en = Math.sqrt((double) x.length * y.length / (x.length + y.length));
        double lambda = (en + 0.12 + 0.11 / en) * d;
        if (lambda < 0.2) {
            return 1;                                            // the series does not converge there, and p is 1 to many places
        }
        double sum = 0;
        for (int k = 1; k <= 100; k++) {
            sum += (k % 2 == 1 ? 2 : -2) * Math.exp(-2.0 * k * k * lambda * lambda);
        }
        return Math.max(0, Math.min(1, sum));
    }

    static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }
}
