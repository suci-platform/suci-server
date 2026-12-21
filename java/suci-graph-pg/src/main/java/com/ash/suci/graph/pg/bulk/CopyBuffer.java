// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import java.util.Arrays;
import org.postgresql.copy.CopyIn;
import java.sql.SQLException;

/**
 * PostgreSQL's binary COPY format, written by hand: an 11-byte signature, a 32-bit flags word and a 32-bit header-extension length;
 * then per row a 16-bit field count and, per field, a 32-bit length (-1 for NULL) and the bytes, all big-endian; and a 16-bit -1 trailer.
 * Rows go to the server in blocks, so memory stays flat however large the input is.
 */
final class CopyBuffer {

    private static final byte[] SIGNATURE = {'P', 'G', 'C', 'O', 'P', 'Y', '\n', (byte) 0xFF, '\r', '\n', 0};
    private static final int FLUSH_AT = 192 * 1024;
    /** Microseconds from 1970-01-01 to PostgreSQL's epoch, 2000-01-01. */
    static final long PG_EPOCH_MICROS = 946_684_800_000_000L;

    private final CopyIn sink;
    private byte[] b = new byte[FLUSH_AT + 64 * 1024];
    private int n;

    CopyBuffer(CopyIn sink) {
        this.sink = sink;
        put(SIGNATURE, SIGNATURE.length);
        i4(0);
        i4(0);
    }

    /** Ends a COPY that did not finish, so its connection can be rolled back and closed. Does nothing after {@link #finish}. */
    void cancelIfOpen() {
        try {
            if (sink.isActive()) {
                sink.cancelCopy();
            }
        } catch (java.sql.SQLException ignored) {
            // the failure that stopped the COPY is the one to report
        }
    }

    void row(int fields) {
        ensure(2);
        b[n++] = (byte) (fields >> 8);
        b[n++] = (byte) fields;
    }

    void int2(int v) {
        ensure(6);
        i4(2);
        b[n++] = (byte) (v >> 8);
        b[n++] = (byte) v;
    }

    void int8(long v) {
        ensure(12);
        i4(8);
        for (int s = 56; s >= 0; s -= 8) {
            b[n++] = (byte) (v >> s);
        }
    }

    /** A timestamptz: microseconds since the Unix epoch, written as PostgreSQL's (since 2000-01-01). */
    void timestamp(long epochMicros) {
        int8(epochMicros - PG_EPOCH_MICROS);
    }

    void nul() {
        ensure(4);
        i4(-1);
    }

    void bytea(byte[] v) {
        ensure(4 + v.length);
        i4(v.length);
        System.arraycopy(v, 0, b, n, v.length);
        n += v.length;
    }

    /** UTF-8 text. PostgreSQL text cannot hold NUL, so a term with one is refused here, not half-way through a COPY. */
    void text(String s) {
        int len = s.length();
        ensure(4 + len * 3);
        int lenAt = n;
        n += 4;
        int start = n;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c == 0) {
                throw new IllegalArgumentException("a term contains a NUL character, which PostgreSQL text cannot hold");
            }
            if (c < 0x80) {
                b[n++] = (byte) c;
            } else if (c < 0x800) {
                b[n++] = (byte) (0xC0 | c >> 6);
                b[n++] = (byte) (0x80 | c & 0x3F);
            } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                int cp = Character.toCodePoint(c, s.charAt(++i));
                b[n++] = (byte) (0xF0 | cp >> 18);
                b[n++] = (byte) (0x80 | cp >> 12 & 0x3F);
                b[n++] = (byte) (0x80 | cp >> 6 & 0x3F);
                b[n++] = (byte) (0x80 | cp & 0x3F);
            } else if (Character.isSurrogate(c)) {
                throw new IllegalArgumentException("a term has a lone surrogate, which is not valid Unicode");
            } else {
                b[n++] = (byte) (0xE0 | c >> 12);
                b[n++] = (byte) (0x80 | c >> 6 & 0x3F);
                b[n++] = (byte) (0x80 | c & 0x3F);
            }
        }
        int bytes = n - start;
        b[lenAt] = (byte) (bytes >> 24);
        b[lenAt + 1] = (byte) (bytes >> 16);
        b[lenAt + 2] = (byte) (bytes >> 8);
        b[lenAt + 3] = (byte) bytes;
    }

    /** Sends the block if it is big enough; call between rows. */
    void flushIfFull() throws SQLException {
        if (n >= FLUSH_AT) {
            flush();
        }
    }

    void flush() throws SQLException {
        if (n > 0) {
            sink.writeToCopy(b, 0, n);
            n = 0;
        }
    }

    /** Writes the trailer and ends the COPY; returns the rows the server stored. */
    long finish() throws SQLException {
        ensure(2);
        b[n++] = (byte) -1;
        b[n++] = (byte) -1;
        flush();
        return sink.endCopy();
    }

    private void i4(int v) {
        b[n++] = (byte) (v >> 24);
        b[n++] = (byte) (v >> 16);
        b[n++] = (byte) (v >> 8);
        b[n++] = (byte) v;
    }

    private void put(byte[] src, int len) {
        System.arraycopy(src, 0, b, n, len);
        n += len;
    }

    private void ensure(int more) {
        if (n + more > b.length) {
            b = Arrays.copyOf(b, Math.max(b.length * 2, n + more));
        }
    }

}
