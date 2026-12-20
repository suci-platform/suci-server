// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.lens;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Off-heap arrays for the snapshot. Each snapshot owns an automatic arena, freed when the snapshot is no longer reachable: a reader still
 * holding an old snapshot keeps its memory alive, so a swap never frees memory under a running query.
 */
final class Mem {

    static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT;
    static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG;
    static final ValueLayout.OfByte BYTE = ValueLayout.JAVA_BYTE;

    private final Arena arena = Arena.ofAuto();
    private long bytes;

    MemorySegment ints(long n) {
        bytes += Math.max(1, n) * 4;
        return arena.allocate(INT, Math.max(1, n));
    }

    MemorySegment longs(long n) {
        bytes += Math.max(1, n) * 8;
        return arena.allocate(LONG, Math.max(1, n));
    }

    MemorySegment bytes(long n) {
        bytes += Math.max(1, n);
        return arena.allocate(Math.max(1, n));
    }

    long allocated() {
        return bytes;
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
