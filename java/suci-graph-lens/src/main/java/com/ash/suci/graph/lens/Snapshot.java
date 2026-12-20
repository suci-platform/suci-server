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
 *   <li><b>Forward and reverse CSR</b>: {@code off}, then per edge the predicate, the other end and the graph, each vertex's run sorted by
 *       (predicate, other end, graph).</li>
 * </ul>
 */
final class Snapshot {

    final long generation;
    final long bulkEpoch;
    final int vertices;
    final long edges;
    final GraphInfo[] graphs;
    final Map<String, Integer> graphByIri;
    final MemorySegment lex, lexOff, table;
    final int tableMask;
    final MemorySegment fOff, fPred, fDst, fGraph;
    final MemorySegment rOff, rPred, rSrc, rGraph;
    private final Mem mem;

    private Snapshot(long generation, long bulkEpoch, Mem mem, int vertices, long edges, GraphInfo[] graphs, MemorySegment lex, MemorySegment lexOff,
            MemorySegment table, int tableMask, MemorySegment[] fwd, MemorySegment[] rev) {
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
        this.fOff = fwd[0];
        this.fPred = fwd[1];
        this.fDst = fwd[2];
        this.fGraph = fwd[3];
        this.rOff = rev[0];
        this.rPred = rev[1];
        this.rSrc = rev[2];
        this.rGraph = rev[3];
    }

    /** Off-heap bytes held. */
    long bytes() {
        return mem.allocated();
    }

    /** The IRI of vertex {@code v}. */
    String iri(int v) {
        long a = Mem.l(lexOff, v), b = Mem.l(lexOff, v + 1);
        byte[] out = new byte[(int) (b - a)];
        MemorySegment.copy(lex, Mem.BYTE, a, out, 0, out.length);
        return new String(out, StandardCharsets.UTF_8);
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

    /** Builds a snapshot from {@code st}: numbers the IRIs and graphs in their orders and lays out both CSRs. */
    static Snapshot build(long generation, long bulkEpoch, Staging st) {
        Mem mem = new Mem();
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
        MemorySegment[] fwd = csr(mem, st, vertices, edges, rank, grank, 1, 3);
        MemorySegment[] rev = csr(mem, st, vertices, edges, rank, grank, 3, 1);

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
    }

    /** One CSR: runs keyed by field {@code key}, each entry (predicate, field {@code other}, graph), sorted. */
    private static MemorySegment[] csr(Mem mem, Staging st, int vertices, long edges, int[] rank, int[] grank, int key, int other) {
        MemorySegment off = mem.longs(vertices + 1L);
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
        MemorySegment pred = mem.ints(edges), end = mem.ints(edges), graph = mem.ints(edges);
        long[] fill = new long[vertices];
        for (Staging.Edges e : st.edges) {
            for (long k = 0; k < e.size(); k++) {
                int v = rank[e.get(k, key)];
                long pos = Mem.l(off, v) + fill[v]++;
                Mem.i(pred, pos, rank[e.get(k, 2)]);
                Mem.i(end, pos, rank[e.get(k, other)]);
                Mem.i(graph, pos, grank[e.get(k, 0)]);
            }
        }
        for (int v = 0; v < vertices; v++) {
            long a = Mem.l(off, v), b = Mem.l(off, v + 1);
            if (b - a > 1) {
                Sorts.triples(pred, end, graph, a, b);
            }
        }
        return new MemorySegment[] {off, pred, end, graph};
    }
}
