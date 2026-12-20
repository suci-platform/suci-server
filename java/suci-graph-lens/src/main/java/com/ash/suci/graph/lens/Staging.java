// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.lens;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * What a snapshot is built from, in any order: IRIs (by input index), graphs (by input index) and edges between them. Filled from
 * PostgreSQL by a build, or from the Lens itself by a compaction. Off-heap, charged to the work's {@link Mem.Budget}, freed when closed.
 *
 * <p>Each chunk of edges is charged twice: once for itself and once for the room the snapshot will need for the same edges. So a copy
 * that would leave no room for the snapshot it is for stops while it is copying, not after. The reservation is given back
 * ({@link #releaseReservation()}) when the snapshot starts allocating its own.
 */
final class Staging implements AutoCloseable {

    /** Bytes the snapshot needs per edge: predicate and other end, in both directions. */
    static final long SNAPSHOT_BYTES_PER_EDGE = 16;

    /** Edges as (graph, subject, predicate, object) input indices, in chunks; one buffer per writer thread. */
    static final class Edges {
        private static final int CHUNK = 1 << 18;
        private final Staging owner;
        private final List<MemorySegment> chunks = new ArrayList<>();
        private long size;

        Edges(Staging owner) {
            this.owner = owner;
        }

        void add(int g, int s, int p, int o) {
            int at = (int) (size % CHUNK);
            if (at == 0) {
                owner.reserve((long) CHUNK * SNAPSHOT_BYTES_PER_EDGE);
                chunks.add(owner.mem.ints(4L * CHUNK));
            }
            MemorySegment c = chunks.getLast();
            Mem.i(c, 4L * at, g);
            Mem.i(c, 4L * at + 1, s);
            Mem.i(c, 4L * at + 2, p);
            Mem.i(c, 4L * at + 3, o);
            size++;
        }

        long size() {
            return size;
        }

        /** Field {@code f} (0 graph, 1 subject, 2 predicate, 3 object) of edge {@code k}. */
        int get(long k, int f) {
            return Mem.i(chunks.get((int) (k / CHUNK)), 4L * (k % CHUNK) + f);
        }
    }

    final Mem.Budget budget;
    final Mem mem;
    final List<GraphInfo> graphs = new ArrayList<>();
    final List<Edges> edges = new ArrayList<>();
    private MemorySegment lex;
    private MemorySegment lexOff;
    private long lexUsed;
    private int vertices;
    private long reserved;

    Staging(Mem.Budget budget) {
        this.budget = budget;
        this.mem = new Mem(budget);
    }

    Staging() {
        this(Mem.Budget.unlimited());
    }

    private synchronized void reserve(long n) {
        budget.charge(n);
        reserved += n;
    }

    /** Gives back the room reserved for the snapshot's edges: called when the snapshot allocates them. */
    synchronized void releaseReservation() {
        budget.release(reserved);
        reserved = 0;
    }

    /** Room for {@code n} IRIs of {@code bytes} UTF-8 bytes in all. */
    void vertices(long n, long bytes) {
        if (n >= Integer.MAX_VALUE - 1) {
            throw new IllegalStateException("the Lens holds at most " + (Integer.MAX_VALUE - 2) + " IRIs");
        }
        lex = mem.bytes(Math.max(1, bytes));
        lexOff = mem.longs(n + 1);
    }

    /** Adds an IRI; its input index is the number added before it. */
    int vertex(byte[] utf8) {
        MemorySegment.copy(MemorySegment.ofArray(utf8), 0, lex, lexUsed, utf8.length);
        Mem.l(lexOff, vertices, lexUsed);
        lexUsed += utf8.length;
        Mem.l(lexOff, vertices + 1, lexUsed);
        return vertices++;
    }

    int vertexCount() {
        return vertices;
    }

    MemorySegment lex() {
        return lex;
    }

    long lexStart(int v) {
        return Mem.l(lexOff, v);
    }

    long lexLength(int v) {
        return Mem.l(lexOff, v + 1) - Mem.l(lexOff, v);
    }

    long lexBytes() {
        return lexUsed;
    }

    Edges newEdges() {
        Edges e = new Edges(this);
        synchronized (edges) {
            edges.add(e);
        }
        return e;
    }

    long edgeCount() {
        long n = 0;
        for (Edges e : edges) {
            n += e.size();
        }
        return n;
    }

    @Override
    public void close() {
        releaseReservation();
        mem.close();
    }
}
