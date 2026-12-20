// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.lens;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Off-heap arrays for a snapshot, in one explicit shared arena. The Lens closes it when the snapshot is retired (a swap, a rebuild, the
 * ceiling), always after taking the write lock, so no reader is inside it. Every allocation is charged to a {@link Budget} first.
 */
final class Mem implements AutoCloseable {

    static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT;
    static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG;
    static final ValueLayout.OfByte BYTE = ValueLayout.JAVA_BYTE;

    /**
     * The ceiling for one build or compaction: what is already held (the snapshot being folded, its overlay) plus everything the work
     * allocates. An allocation is checked before it is made, so the ceiling is never passed, only refused.
     */
    static final class Budget {
        private final long max;
        private final AtomicLong used;

        Budget(long max, long already) {
            this.max = max;
            this.used = new AtomicLong(already);
        }

        static Budget unlimited() {
            return new Budget(Long.MAX_VALUE, 0);
        }

        void charge(long n) {
            long u = used.addAndGet(n);
            if (u > max || u < 0) {
                used.addAndGet(-n);
                throw new Exceeded(u, max);
            }
        }

        void release(long n) {
            used.addAndGet(-n);
        }

        long used() {
            return used.get();
        }

        long max() {
            return max;
        }
    }

    /** An allocation would pass the ceiling; nothing was allocated for it. */
    static final class Exceeded extends RuntimeException {
        final long wanted, max;

        Exceeded(long wanted, long max) {
            super("the Lens would hold " + mb(wanted) + " MB, above the ceiling of " + mb(max) + " MB", null, false, false);
            this.wanted = wanted;
            this.max = max;
        }
    }

    static long mb(long bytes) {
        return (bytes + 1024 * 1024 - 1) / (1024 * 1024);           // rounded up: 1.2 MB is not "1 MB" against a 1 MB ceiling
    }

    private final Arena arena = Arena.ofShared();
    private final Budget budget;
    private long bytes;
    private boolean closed;

    Mem(Budget budget) {
        this.budget = budget;
    }

    MemorySegment ints(long n) {
        return alloc(INT, Math.max(1, n));
    }

    MemorySegment longs(long n) {
        return alloc(LONG, Math.max(1, n));
    }

    MemorySegment bytes(long n) {
        return alloc(BYTE, Math.max(1, n));
    }

    private synchronized MemorySegment alloc(ValueLayout layout, long n) {
        long size = Math.multiplyExact(n, layout.byteSize());
        budget.charge(size);
        bytes += size;
        return arena.allocate(layout, n);
    }

    synchronized long allocated() {
        return bytes;
    }

    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            arena.close();
            budget.release(bytes);
        }
    }

    static int i(MemorySegment s, long k) {
        return s.getAtIndex(INT, k);
    }

    static void i(MemorySegment s, long k, int v) {
        s.setAtIndex(INT, k, v);
    }

    static long l(MemorySegment s, long k) {
        return s.getAtIndex(LONG, k);
    }

    static void l(MemorySegment s, long k, long v) {
        s.setAtIndex(LONG, k, v);
    }

    /** Unsigned byte-wise order of two UTF-8 strings: code-point order, as PostgreSQL's {@code COLLATE "C"} compares them. */
    static int compare(MemorySegment a, long aOff, long aLen, MemorySegment b, long bOff, long bLen) {
        long n = Math.min(aLen, bLen);
        long m = MemorySegment.mismatch(a, aOff, aOff + n, b, bOff, bOff + n);
        if (m >= 0 && m < n) {
            return Integer.compare(Byte.toUnsignedInt(a.get(BYTE, aOff + m)), Byte.toUnsignedInt(b.get(BYTE, bOff + m)));
        }
        return Long.compare(aLen, bLen);
    }

    static int compare(byte[] a, byte[] b) {
        return java.util.Arrays.compareUnsigned(a, b);
    }

    /** A 64-bit hash of bytes (FNV-1a, then mixed): only for the lookup table; equality is always checked on the bytes. */
    static long hash(MemorySegment s, long off, long len) {
        long h = 0xcbf29ce484222325L;
        for (long k = 0; k < len; k++) {
            h ^= s.get(BYTE, off + k) & 0xff;
            h *= 0x100000001b3L;
        }
        return mix(h);
    }

    static long hash(byte[] b) {
        long h = 0xcbf29ce484222325L;
        for (byte x : b) {
            h ^= x & 0xff;
            h *= 0x100000001b3L;
        }
        return mix(h);
    }

    static long mix(long h) {
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        return h;
    }
}
