// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.lens;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * What a snapshot is built from, in any order: IRIs (by input index), graphs (by input index) and edges between them. Filled from
 * PostgreSQL by a build, or from the Lens itself by a compaction. Off-heap, freed when closed.
 */
final class Staging implements AutoCloseable {

    /** Edges as (graph, subject, predicate, object) input indices, in chunks; one buffer per writer thread. */
    static final class Edges {
        private static final int CHUNK = 1 << 18;
        private final Arena arena;
        private final List<MemorySegment> chunks = new ArrayList<>();
        private long size;

        Edges(Arena arena) {
            this.arena = arena;
        }

        void add(int g, int s, int p, int o) {
            int at = (int) (size % CHUNK);
            if (at == 0) {
                chunks.add(arena.allocate(Mem.INT, 4L * CHUNK));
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

    final Arena arena = Arena.ofShared();
    final List<GraphInfo> graphs = new ArrayList<>();
    final List<Edges> edges = new ArrayList<>();
    private MemorySegment lex;
    private MemorySegment lexOff;
    private long lexUsed;
    private int vertices;

    /** Room for {@code n} IRIs of {@code bytes} UTF-8 bytes in all. */
    void vertices(long n, long bytes) {
        if (n >= Integer.MAX_VALUE - 1) {
            throw new IllegalStateException("the Lens holds at most " + (Integer.MAX_VALUE - 2) + " IRIs");
        }
        lex = arena.allocate(Math.max(1, bytes));
        lexOff = arena.allocate(Mem.LONG, n + 1);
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
        Edges e = new Edges(arena);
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
        arena.close();
    }
}
