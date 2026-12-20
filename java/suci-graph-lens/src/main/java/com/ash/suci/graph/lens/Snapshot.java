// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.lens;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * An immutable copy of the object edges (Sprint 10, §4), off-heap:
 * <ul>
 *   <li><b>Vertices</b> are the IRIs, numbered in code-point order of their text (as SQL's {@code ORDER BY} sorts IRIs), so comparing two
 *       vertex numbers is comparing the IRIs. Predicates are vertices too: the predicate dictionary is the same numbering.</li>
 *   <li><b>Graphs</b> are numbered by place then id, so each subtree of the Directory is one run of graph numbers.</li>
 *   <li><b>Forward and reverse adjacency, grouped by graph</b> ({@link Csr}): each vertex's edges are cut into one run per graph, the runs
 *       in graph order, each run sorted by (predicate, other end). A reader finds the runs of the graphs it may read by binary search and
 *       never touches a run of a graph it may not, so what a vertex costs to read does not grow with its edges in hidden graphs.</li>
 * </ul>
 * {@code rdf:type} and the label predicates are not in it (the Lens answers only the explorer's drawn edges, which leave them out).
 */
final class Snapshot implements AutoCloseable {

    /**
     * One direction. Vertex {@code v}'s runs are entries [{@code gOff[v]}, {@code gOff[v+1]}); entry {@code k} is graph {@code gId[k]}
     * with edges [{@code gStart[k]}, {@code gStart[k+1]}) of {@code pred} and {@code end}.
     */
    static final class Csr {
        final MemorySegment gOff, gId, gStart, pred, end;

        Csr(MemorySegment gOff, MemorySegment gId, MemorySegment gStart, MemorySegment pred, MemorySegment end) {
            this.gOff = gOff;
            this.gId = gId;
            this.gStart = gStart;
            this.pred = pred;
            this.end = end;
        }

        long first(int v) {
            return Mem.l(gOff, v);
        }

        long last(int v) {
            return Mem.l(gOff, v + 1);
        }

        int graph(long k) {
            return Mem.i(gId, k);
        }

        long from(long k) {
            return Mem.l(gStart, k);
        }

        long to(long k) {
            return Mem.l(gStart, k + 1);
        }

        /** The first entry in [lo, hi) whose graph is at least {@code g} (hi when none). */
        long seek(long lo, long hi, int g) {
            while (lo < hi) {
                long mid = (lo + hi) >>> 1;
                if (Mem.i(gId, mid) < g) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            return lo;
        }
    }

    final long generation;
    final long bulkEpoch;
    final int vertices;
    final long edges;
    final GraphInfo[] graphs;
    final Map<String, Integer> graphByIri;
    final MemorySegment lex, lexOff, table;
    final int tableMask;
    final Csr fwd, rev;
    private final Mem mem;

    private Snapshot(long generation, long bulkEpoch, Mem mem, int vertices, long edges, GraphInfo[] graphs, MemorySegment lex, MemorySegment lexOff,
            MemorySegment table, int tableMask, Csr fwd, Csr rev) {
        this.generation = generation;
        this.bulkEpoch = bulkEpoch;
        this.mem = mem;
        this.vertices = vertices;
        this.edges = edges;
        this.graphs = graphs;
        this.graphByIri = new HashMap<>(graphs.length * 2);
        for (int k = 0; k < graphs.length; k++) {
            graphByIri.put(graphs[k].iri(), k);
        }
        this.lex = lex;
        this.lexOff = lexOff;
        this.table = table;
        this.tableMask = tableMask;
        this.fwd = fwd;
        this.rev = rev;
    }

    /** Off-heap bytes held. */
    long bytes() {
        return mem.allocated();
    }

    /** Frees the memory. Only once no reader can be inside it (the Lens holds the write lock, or the snapshot was never published). */
    @Override
    public void close() {
        mem.close();
    }

    /** The IRI of vertex {@code v}. */
    String iri(int v) {
        return new String(bytes(v), StandardCharsets.UTF_8);
    }

    byte[] bytes(int v) {
        long a = Mem.l(lexOff, v), b = Mem.l(lexOff, v + 1);
        byte[] out = new byte[(int) (b - a)];
        MemorySegment.copy(lex, Mem.BYTE, a, out, 0, out.length);
        return out;
    }

    /** The vertex of an IRI, or -1. */
    int vertex(byte[] utf8) {
        MemorySegment key = MemorySegment.ofArray(utf8);
        long h = Mem.hash(utf8);
        for (long slot = h & tableMask; ; slot = (slot + 1) & tableMask) {
            int v = Mem.i(table, slot) - 1;
            if (v < 0) {
                return -1;
            }
            long a = Mem.l(lexOff, v), len = Mem.l(lexOff, v + 1) - a;
            if (len == utf8.length && MemorySegment.mismatch(lex, a, a + len, key, 0, len) < 0) {
                return v;
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------- build

    static Snapshot build(long generation, long bulkEpoch, Staging st) {
        return build(generation, bulkEpoch, st, Mem.Budget.unlimited());
    }

    /**
     * Builds a snapshot from {@code st}: numbers the IRIs and graphs in their orders and lays out both directions. Every allocation is
     * charged to {@code budget} first; when one would pass it, {@link Mem.Exceeded} is thrown and what was allocated is freed.
     */
    static Snapshot build(long generation, long bulkEpoch, Staging st, Mem.Budget budget) {
        st.releaseReservation();
        Mem mem = new Mem(budget);
        try {
            int n = st.vertexCount();
            MemorySegment sl = st.lex();
            int[] order = Sorts.permutation(n, (a, b) -> Mem.compare(sl, st.lexStart(a), st.lexLength(a), sl, st.lexStart(b), st.lexLength(b)));
            int[] rank = new int[n];
            MemorySegment lex = mem.bytes(st.lexBytes());
            MemorySegment lexOff = mem.longs(n + 1L);
            long at = 0;
            int kept = 0;
            for (int k = 0; k < n; k++) {
                int v = order[k];
                if (k > 0 && Mem.compare(sl, st.lexStart(order[k - 1]), st.lexLength(order[k - 1]), sl, st.lexStart(v), st.lexLength(v)) == 0) {
                    rank[v] = kept - 1;                 // the same IRI twice (a compaction's input never has it; a build's dictionary neither)
                    continue;
                }
                rank[v] = kept;
                Mem.l(lexOff, kept, at);
                MemorySegment.copy(sl, st.lexStart(v), lex, at, st.lexLength(v));
                at += st.lexLength(v);
                kept++;
            }
            Mem.l(lexOff, kept, at);
            int vertices = kept;

            GraphInfo[] graphs = st.graphs.toArray(GraphInfo[]::new);
            Integer[] gorder = new Integer[graphs.length];
            for (int k = 0; k < graphs.length; k++) {
                gorder[k] = k;
            }
            Arrays.sort(gorder, (a, b) -> GraphInfo.ORDER.compare(graphs[a], graphs[b]));
            int[] grank = new int[graphs.length];
            GraphInfo[] sorted = new GraphInfo[graphs.length];
            for (int k = 0; k < graphs.length; k++) {
                grank[gorder[k]] = k;
                sorted[k] = graphs[gorder[k]];
            }

            long edges = st.edgeCount();
            Csr fwd = csr(mem, budget, st, vertices, edges, rank, grank, 1, 3);
            Csr rev = csr(mem, budget, st, vertices, edges, rank, grank, 3, 1);

            int cap = Integer.highestOneBit(Math.max(4, vertices * 2 - 1)) << 1;
            MemorySegment table = mem.ints(cap);
            table.fill((byte) 0);
            int mask = cap - 1;
            for (int v = 0; v < vertices; v++) {
                long a = Mem.l(lexOff, v);
                long slot = Mem.hash(lex, a, Mem.l(lexOff, v + 1) - a) & mask;
                while (Mem.i(table, slot) != 0) {
                    slot = (slot + 1) & mask;
                }
                Mem.i(table, slot, v + 1);
            }
            return new Snapshot(generation, bulkEpoch, mem, vertices, edges, sorted, lex, lexOff, table, mask, fwd, rev);
        } catch (RuntimeException e) {
            mem.close();
            throw e;
        }
    }

    /** One direction: runs keyed by field {@code key}, cut by graph, each run (predicate, field {@code other}) sorted. */
    private static Csr csr(Mem mem, Mem.Budget budget, Staging st, int vertices, long edges, int[] rank, int[] grank, int key, int other) {
        try (Mem tmp = new Mem(budget)) {
            MemorySegment off = tmp.longs(vertices + 1L), fill = tmp.longs(vertices + 1L);
            off.fill((byte) 0);
            for (Staging.Edges e : st.edges) {
                for (long k = 0; k < e.size(); k++) {
                    int v = rank[e.get(k, key)];
                    Mem.l(off, v + 1, Mem.l(off, v + 1) + 1);
                }
            }
            for (int v = 0; v < vertices; v++) {
                Mem.l(off, v + 1, Mem.l(off, v + 1) + Mem.l(off, v));
            }
            MemorySegment.copy(off, 0, fill, 0, off.byteSize());
            MemorySegment graph = tmp.ints(edges);
            MemorySegment pred = mem.ints(edges), end = mem.ints(edges);
            for (Staging.Edges e : st.edges) {
                for (long k = 0; k < e.size(); k++) {
                    int v = rank[e.get(k, key)];
                    long pos = Mem.l(fill, v);
                    Mem.l(fill, v, pos + 1);
                    Mem.i(graph, pos, grank[e.get(k, 0)]);
                    Mem.i(pred, pos, rank[e.get(k, 2)]);
                    Mem.i(end, pos, rank[e.get(k, other)]);
                }
            }
            long groups = 0;
            for (int v = 0; v < vertices; v++) {
                long a = Mem.l(off, v), b = Mem.l(off, v + 1);
                if (b - a > 1) {
                    Sorts.triples(graph, pred, end, a, b);
                }
                for (long k = a; k < b; k++) {
                    if (k == a || Mem.i(graph, k) != Mem.i(graph, k - 1)) {
                        groups++;
                    }
                }
            }
            MemorySegment gOff = mem.longs(vertices + 1L), gId = mem.ints(groups), gStart = mem.longs(groups + 1);
            long g = 0;
            for (int v = 0; v < vertices; v++) {
                Mem.l(gOff, v, g);
                long a = Mem.l(off, v), b = Mem.l(off, v + 1);
                for (long k = a; k < b; k++) {
                    if (k == a || Mem.i(graph, k) != Mem.i(graph, k - 1)) {
                        Mem.i(gId, g, Mem.i(graph, k));
                        Mem.l(gStart, g, k);
                        g++;
                    }
                }
            }
            Mem.l(gOff, vertices, g);
            Mem.l(gStart, g, edges);
            return new Csr(gOff, gId, gStart, pred, end);
        }
    }
}
