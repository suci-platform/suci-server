// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence.epoch;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import java.time.Instant;
import java.util.Arrays;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The cache does not tell a hidden node from a missing one by time: asking for one's rights at a node that exists but is out of one's scope
 * costs what asking at a node that does not exist costs, once cached and while epochs move. One pooled sample of 600 a side, interleaved;
 * it fails only at p ≤ 0.01 with K-S D ≥ 0.1.
 */
@Tag("timing")
class NowAccessTimingTest {

    static final int TIMED = 600;
    static final int WARM_UP = 100;
    static final double MAX_D = 0.1;

    @Test
    void aHiddenNodeAndAMissingOneCostTheSame() throws Exception {
        try (EpochWorld world = new EpochWorld()) {
            EpochWorld.Node n = world.node("timing", true);
            assertTrue(n.clock.awaitListening(10_000));
            world.direct.grant(AclEntry.of(world.wings.getFirst(), "u0", Permission.READ, Effect.ALLOW, Instant.now(), "root", "timing"));
            CallNumber hidden = world.stacks.get(1);                    // under the second wing
            CallNumber missing = CallNumber.parse("ou=Nowhere," + hidden.parent());
            double[] h = new double[TIMED], m = new double[TIMED];
            for (int i = -WARM_UP; i < TIMED; i++) {
                if (i % 100 == 50) {
                    // epochs move now and then, so both sides are also timed on a miss
                    world.direct.grant(AclEntry.of(world.wings.getLast(), "u5", Permission.READ, Effect.ALLOW, Instant.now(), "root", "timing"));
                }
                boolean hiddenFirst = (i & 1) == 0;
                long x = time(n, "u0", hiddenFirst ? hidden : missing);
                long y = time(n, "u0", hiddenFirst ? missing : hidden);
                if (i >= 0) {
                    h[i] = hiddenFirst ? x : y;
                    m[i] = hiddenFirst ? y : x;
                }
            }
            double d = ksD(h, m), p = ksPValue(h, m);
            double[] hs = h.clone(), ms = m.clone();
            Arrays.sort(hs);
            Arrays.sort(ms);
            String summary = "K-S rights at a hidden node against a missing one: n = " + TIMED + " a side, D = " + d + ", p = " + p + ", medians "
                    + hs[TIMED / 2] / 1e3 + " µs and " + ms[TIMED / 2] / 1e3 + " µs";
            System.out.println(summary);
            assertTrue(p > 0.01 || d < MAX_D, "the two can be told apart by time: " + summary);
        }
    }

    static long time(EpochWorld.Node n, String who, CallNumber node) {
        long t = System.nanoTime();
        boolean may = n.access.permissionsAt(who, node).contains("content.read") || n.access.scope(who, Permission.READ).covers(node);
        long d = System.nanoTime() - t;
        if (may) {
            throw new AssertionError("the probe node is in scope: " + node);
        }
        return d;
    }

    static double ksD(double[] x, double[] y) {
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

    static double ksPValue(double[] x, double[] y) {
        double d = ksD(x, y);
        double en = Math.sqrt((double) x.length * y.length / (x.length + y.length));
        double lambda = (en + 0.12 + 0.11 / en) * d;
        double sum = 0;
        for (int k = 1; k <= 100; k++) {
            sum += (k % 2 == 1 ? 2 : -2) * Math.exp(-2.0 * k * k * lambda * lambda);
        }
        return Math.max(0, Math.min(1, sum));
    }
}
