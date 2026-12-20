// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.lens;

import java.lang.foreign.MemorySegment;

/** Sorting without boxing: a permutation by a comparator, and runs of three parallel off-heap int arrays. */
final class Sorts {

    @FunctionalInterface
    interface IntComparator {
        int compare(int a, int b);
    }

    private Sorts() {
    }

    /** The indices 0..n-1 in {@code cmp} order (a merge sort; already sorted input costs one pass). */
    static int[] permutation(int n, IntComparator cmp) {
        int[] a = new int[n];
        for (int k = 0; k < n; k++) {
            a[k] = k;
        }
        boolean sorted = true;
        for (int k = 1; k < n && sorted; k++) {
            sorted = cmp.compare(k - 1, k) <= 0;
        }
        if (sorted) {
            return a;
        }
        int[] b = new int[n];
        for (int width = 1; width < n; width *= 2) {
            for (int lo = 0; lo < n; lo += 2 * width) {
                int mid = Math.min(lo + width, n), hi = Math.min(lo + 2 * width, n);
                int i = lo, j = mid, k = lo;
                while (i < mid && j < hi) {
                    b[k++] = cmp.compare(a[i], a[j]) <= 0 ? a[i++] : a[j++];
                }
                while (i < mid) {
                    b[k++] = a[i++];
                }
                while (j < hi) {
                    b[k++] = a[j++];
                }
            }
            int[] t = a;
            a = b;
            b = t;
        }
        return a;
    }

    /** Sorts positions [from, to) of three parallel int arrays by (x, y, z). */
    static void triples(MemorySegment x, MemorySegment y, MemorySegment z, long from, long to) {
        while (to - from > 16) {
            long mid = from + (to - from) / 2;
            // median of three as the pivot
            if (cmp(x, y, z, mid, from) < 0) {
                swap(x, y, z, mid, from);
            }
            if (cmp(x, y, z, to - 1, from) < 0) {
                swap(x, y, z, to - 1, from);
            }
            if (cmp(x, y, z, to - 1, mid) < 0) {
                swap(x, y, z, to - 1, mid);
            }
            int px = Mem.i(x, mid), py = Mem.i(y, mid), pz = Mem.i(z, mid);
            long i = from, j = to - 1;
            while (i <= j) {
                while (cmpTo(x, y, z, i, px, py, pz) < 0) {
                    i++;
                }
                while (cmpTo(x, y, z, j, px, py, pz) > 0) {
                    j--;
                }
                if (i <= j) {
                    swap(x, y, z, i, j);
                    i++;
                    j--;
                }
            }
            // recurse into the smaller side, loop on the larger: the stack stays logarithmic
            if (j - from < to - i) {
                triples(x, y, z, from, j + 1);
                from = i;
            } else {
                triples(x, y, z, i, to);
                to = j + 1;
            }
        }
        for (long i = from + 1; i < to; i++) {
            for (long j = i; j > from && cmp(x, y, z, j, j - 1) < 0; j--) {
                swap(x, y, z, j, j - 1);
            }
        }
    }

    private static int cmp(MemorySegment x, MemorySegment y, MemorySegment z, long a, long b) {
        return cmpTo(x, y, z, a, Mem.i(x, b), Mem.i(y, b), Mem.i(z, b));
    }

    private static int cmpTo(MemorySegment x, MemorySegment y, MemorySegment z, long a, int bx, int by, int bz) {
        int c = Integer.compare(Mem.i(x, a), bx);
        if (c != 0) {
            return c;
        }
        c = Integer.compare(Mem.i(y, a), by);
        return c != 0 ? c : Integer.compare(Mem.i(z, a), bz);
    }

    private static void swap(MemorySegment x, MemorySegment y, MemorySegment z, long a, long b) {
        swap(x, a, b);
        swap(y, a, b);
        swap(z, a, b);
    }

    private static void swap(MemorySegment s, long a, long b) {
        int t = Mem.i(s, a);
        Mem.i(s, a, Mem.i(s, b));
        Mem.i(s, b, t);
    }
}
