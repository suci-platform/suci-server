// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.bench;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Percentiles of timings in milliseconds. */
public final class Stats {

    private Stats() {
    }

    /** n, mean, p50, p95, p99 and max of {@code ms} (nearest rank). */
    public static Map<String, Object> of(List<Double> ms) {
        double[] a = ms.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("n", a.length);
        if (a.length == 0) {
            return m;
        }
        m.put("meanMs", round(Arrays.stream(a).average().orElse(0)));
        m.put("p50Ms", round(rank(a, 0.50)));
        m.put("p95Ms", round(rank(a, 0.95)));
        m.put("p99Ms", round(rank(a, 0.99)));
        m.put("maxMs", round(a[a.length - 1]));
        return m;
    }

    static double rank(double[] sorted, double p) {
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(p * sorted.length) - 1 < 0 ? 0 : (int) Math.ceil(p * sorted.length) - 1)];
    }

    static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
