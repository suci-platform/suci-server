// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

/**
 * A longest common subsequence of two sequences of symbols (Myers' O(ND) algorithm, in linear space by bisection), used for the passage
 * hashes of two Editions and for the words of a changed passage pair.
 *
 * <p>Bounded: the work is counted in steps and stops at a fixed budget. The budget is part of the algorithm, not a setting, so the same input
 * always takes the same path. Past it the alignment falls back to anchors (symbols that occur once in each sequence, kept in order by a
 * longest increasing subsequence), which is a common subsequence but not always the longest; the caller then calls the diff {@code coarse}.
 *
 * <p>Pure: no state outside one call.
 */
final class Lcs {

    /** The matched pairs, in order, and whether the budget ran out and the anchors were used instead. */
    record Result(int[] a, int[] b, boolean anchored) {
        int size() {
            return a.length;
        }
    }

    private Lcs() {
    }

    /** A common subsequence of {@code x} and {@code y}: the longest one unless {@code budget} steps were not enough. */
    static Result of(int[] x, int[] y, long budget) {
        Run run = new Run(x, y, budget);
        try {
            run.diff(0, x.length, 0, y.length);
            return run.result(false);
        } catch (OutOfSteps e) {
            return anchors(x, y);
        }
    }

    /**
     * Stops a diff whose caller gave up on it (a request past {@link Caps#ANSWER_WITHIN} interrupts its thread and queues a job instead).
     * It changes no result: a diff either finishes, the same as ever, or gives nothing.
     */
    static void stopIfAsked() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("The diff was stopped.");
        }
    }

    /** Symbols as small whole numbers, the same symbol the same number, numbered in order of first appearance in {@code x} then {@code y}. */
    static <T> int[][] symbols(List<T> x, List<T> y) {
        Map<T, Integer> ids = new HashMap<>();
        int[] a = new int[x.size()], b = new int[y.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = ids.computeIfAbsent(x.get(i), k -> ids.size());
        }
        for (int j = 0; j < b.length; j++) {
            b[j] = ids.computeIfAbsent(y.get(j), k -> ids.size());
        }
        return new int[][] {a, b};
    }

    private static final class OutOfSteps extends RuntimeException {
        OutOfSteps() {
            super(null, null, false, false);
        }
    }

    /** One computation's state: the sequences, the pairs found so far and the steps left. */
    private static final class Run {
        final int[] x, y;
        final List<int[]> pairs = new ArrayList<>();
        long left;

        Run(int[] x, int[] y, long budget) {
            this.x = x;
            this.y = y;
            this.left = budget;
        }

        Result result(boolean anchored) {
            pairs.sort((p, q) -> Integer.compare(p[0], q[0]));
            int[] a = new int[pairs.size()], b = new int[pairs.size()];
            for (int k = 0; k < a.length; k++) {
                a[k] = pairs.get(k)[0];
                b[k] = pairs.get(k)[1];
            }
            return new Result(a, b, anchored);
        }

        void spend(long n) {
            left -= n;
            if (left < 0) {
                throw new OutOfSteps();
            }
            stopIfAsked();
        }

        /** The pairs of [aLo, aHi) x [bLo, bHi). */
        void diff(int aLo, int aHi, int bLo, int bHi) {
            while (aLo < aHi && bLo < bHi && x[aLo] == y[bLo]) {          // common start
                pairs.add(new int[] {aLo++, bLo++});
            }
            int ae = aHi, be = bHi;
            while (ae > aLo && be > bLo && x[ae - 1] == y[be - 1]) {       // common end
                ae--;
                be--;
            }
            for (int k = 0; k < aHi - ae; k++) {
                pairs.add(new int[] {ae + k, be + k});
            }
            if (aLo == ae || bLo == be) {
                return;                                                     // only insertions or only deletions are left
            }
            spend((long) (ae - aLo) + (be - bLo));
            int[] split = bisect(aLo, ae, bLo, be);
            if (split == null) {
                return;                                                     // nothing in common
            }
            diff(aLo, split[0], bLo, split[1]);
            diff(split[0], ae, split[1], be);
        }

        /**
         * The middle of an optimal path through [aLo, aHi) x [bLo, bHi), where the forward and the reverse searches meet (Myers 1986, §4b,
         * in the form of Fraser's bisection); null when the two have nothing in common. Both parts it leaves are smaller than the whole,
         * because the ends were trimmed and so at least two edits are needed.
         */
        int[] bisect(int aLo, int aHi, int bLo, int bHi) {
            int n = aHi - aLo, m = bHi - bLo;
            int maxD = (n + m + 1) / 2;
            int off = maxD, len = 2 * maxD + 2;
            int[] v1 = new int[len], v2 = new int[len];
            Arrays.fill(v1, -1);
            Arrays.fill(v2, -1);
            v1[off + 1] = 0;
            v2[off + 1] = 0;
            int delta = n - m;
            boolean front = (delta & 1) != 0;
            int k1start = 0, k1end = 0, k2start = 0, k2end = 0;
            for (int d = 0; d < maxD; d++) {
                spend(2L * d + 1);
                for (int k1 = -d + k1start; k1 <= d - k1end; k1 += 2) {
                    int i1 = off + k1;
                    int x1 = (k1 == -d || (k1 != d && v1[i1 - 1] < v1[i1 + 1])) ? v1[i1 + 1] : v1[i1 - 1] + 1;
                    int y1 = x1 - k1;
                    int start = x1;
                    while (x1 < n && y1 < m && x[aLo + x1] == y[bLo + y1]) {
                        x1++;
                        y1++;
                    }
                    if (x1 > start) {
                        spend(x1 - start);
                    }
                    v1[i1] = x1;
                    if (x1 > n) {
                        k1end += 2;
                    } else if (y1 > m) {
                        k1start += 2;
                    } else if (front) {
                        int i2 = off + delta - k1;
                        if (i2 >= 0 && i2 < len && v2[i2] != -1 && x1 >= n - v2[i2]) {
                            return new int[] {aLo + x1, bLo + y1};
                        }
                    }
                }
                for (int k2 = -d + k2start; k2 <= d - k2end; k2 += 2) {
                    int i2 = off + k2;
                    int x2 = (k2 == -d || (k2 != d && v2[i2 - 1] < v2[i2 + 1])) ? v2[i2 + 1] : v2[i2 - 1] + 1;
                    int y2 = x2 - k2;
                    int start = x2;
                    while (x2 < n && y2 < m && x[aLo + n - x2 - 1] == y[bLo + m - y2 - 1]) {
                        x2++;
                        y2++;
                    }
                    if (x2 > start) {
                        spend(x2 - start);
                    }
                    v2[i2] = x2;
                    if (x2 > n) {
                        k2end += 2;
                    } else if (y2 > m) {
                        k2start += 2;
                    } else if (!front) {
                        int i1 = off + delta - k2;
                        if (i1 >= 0 && i1 < len && v1[i1] != -1) {
                            int x1 = v1[i1];
                            int y1 = off + x1 - i1;
                            if (x1 >= n - x2) {
                                return new int[] {aLo + x1, bLo + y1};
                            }
                        }
                    }
                }
            }
            return null;
        }
    }

    /**
     * The fallback past the budget: symbols that occur exactly once in each sequence, paired, and of those the longest run in order in both
     * (patience sorting). O(n log n) and deterministic.
     */
    static Result anchors(int[] x, int[] y) {
        Map<Integer, int[]> seen = new HashMap<>();       // symbol -> {count in x, place in x, count in y, place in y}
        for (int i = 0; i < x.length; i++) {
            int[] s = seen.computeIfAbsent(x[i], k -> new int[] {0, -1, 0, -1});
            s[0]++;
            s[1] = i;
        }
        for (int j = 0; j < y.length; j++) {
            int[] s = seen.get(y[j]);
            if (s != null) {
                s[2]++;
                s[3] = j;
            }
        }
        List<int[]> unique = new ArrayList<>();
        for (int i = 0; i < x.length; i++) {
            int[] s = seen.get(x[i]);
            if (s[0] == 1 && s[2] == 1) {
                unique.add(new int[] {i, s[3]});
            }
        }
        // the longest increasing subsequence of the y places, in x order
        int n = unique.size();
        int[] tails = new int[n], prev = new int[n];
        int size = 0;
        for (int k = 0; k < n; k++) {
            int yj = unique.get(k)[1];
            int lo = 0, hi = size;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (unique.get(tails[mid])[1] < yj) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            prev[k] = lo > 0 ? tails[lo - 1] : -1;
            tails[lo] = k;
            if (lo == size) {
                size++;
            }
        }
        int[] a = new int[size], b = new int[size];
        for (int k = size - 1, at = size > 0 ? tails[size - 1] : -1; k >= 0; k--, at = prev[at]) {
            a[k] = unique.get(at)[0];
            b[k] = unique.get(at)[1];
        }
        return new Result(a, b, true);
    }
}
