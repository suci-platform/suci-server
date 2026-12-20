// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.lens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.QueryPlan;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** The snapshot's layout without a database: the orders it relies on, the subtree runs, the lookup and the one plan it answers. */
class SnapshotTest {

    /** Code-point order (what PostgreSQL's COLLATE "C" gives for UTF-8), which is not Java's UTF-16 order. */
    static final Comparator<String> CODE_POINTS = (a, b) -> {
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            int x = a.codePointAt(i), y = b.codePointAt(j);
            if (x != y) {
                return Integer.compare(x, y);
            }
            i += Character.charCount(x);
            j += Character.charCount(y);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    };

    @Test
    void verticesAreNumberedInCodePointOrderAndFoundByText() {
        Random r = new Random(7);
        String[] marks = {"", "é", "ﬀ", "😀", "Z", "a", "~"};
        Set<String> iris = new HashSet<>();
        while (iris.size() < 2_000) {
            iris.add("urn:t:" + marks[r.nextInt(marks.length)] + Integer.toString(r.nextInt(100_000), 36) + marks[r.nextInt(marks.length)]);
        }
        List<String> input = new ArrayList<>(iris);
        try (Staging st = new Staging()) {
            long bytes = input.stream().mapToLong(s -> s.getBytes(StandardCharsets.UTF_8).length).sum();
            st.vertices(input.size(), bytes);
            input.forEach(s -> st.vertex(s.getBytes(StandardCharsets.UTF_8)));
            for (int g = 0; g < 7; g++) {
                st.graphs.add(new GraphInfo(g + 1, "urn:g:" + g, GraphTier.DOMAIN, -1, "urn:kg:x", new String[] {"Bank", "W" + (g % 3)}));
            }
            Staging.Edges e = st.newEdges();
            for (int k = 0; k < 5_000; k++) {
                e.add(r.nextInt(7), r.nextInt(input.size()), r.nextInt(input.size()), r.nextInt(input.size()));
            }
            Snapshot s = Snapshot.build(1, 1, st);
            List<String> expected = new ArrayList<>(new TreeSet<>(input));
            expected.sort(CODE_POINTS);
            for (int v = 0; v < s.vertices; v++) {
                assertEquals(expected.get(v), s.iri(v));
                assertEquals(v, s.vertex(expected.get(v).getBytes(StandardCharsets.UTF_8)));
            }
            assertEquals(-1, s.vertex("urn:t:none".getBytes(StandardCharsets.UTF_8)));
            // each vertex's runs in graph order, one per graph, each sorted by (predicate, other end); both directions hold every edge
            for (Snapshot.Csr cs : List.of(s.fwd, s.rev)) {
                long seen = 0;
                for (int v = 0; v < s.vertices; v++) {
                    for (long k = cs.first(v); k < cs.last(v); k++) {
                        assertTrue(cs.from(k) < cs.to(k), "no empty run");
                        if (k > cs.first(v)) {
                            assertTrue(cs.graph(k - 1) < cs.graph(k), "runs in graph order, one per graph");
                        }
                        for (long j = cs.from(k) + 1; j < cs.to(k); j++) {
                            long a = ((long) Mem.i(cs.pred, j - 1) << 32) | Mem.i(cs.end, j - 1), b = ((long) Mem.i(cs.pred, j) << 32) | Mem.i(cs.end, j);
                            assertTrue(a <= b);
                        }
                        seen += cs.to(k) - cs.from(k);
                        // the binary search lands on the run of its graph, or past where it would be
                        assertEquals(k, cs.seek(cs.first(v), cs.last(v), cs.graph(k)));
                    }
                }
                assertEquals(5_000, seen);
            }
            s.close();
        }
    }

    /** A build that would pass its budget stops before the allocation that would, and frees what it took. */
    @Test
    void aBuildStopsAtItsBudget() {
        Mem.Budget budget = new Mem.Budget(64 * 1024, 0);
        try (Staging st = new Staging(budget)) {
            st.vertices(100, 1_000);
            for (int k = 0; k < 100; k++) {
                st.vertex(("urn:b:" + k).getBytes(StandardCharsets.UTF_8));
            }
            st.graphs.add(new GraphInfo(1, "urn:g:b", GraphTier.DOMAIN, -1, null, new String[] {"Bank"}));
            Staging.Edges e = st.newEdges();
            org.junit.jupiter.api.Assertions.assertThrows(Mem.Exceeded.class, () -> e.add(0, 1, 2, 3), "a chunk and its snapshot room are past 64 KB");
        }
        assertEquals(0, budget.used(), "everything given back");
    }

    @Test
    void eachSubtreeIsOneRunOfGraphNumbers() {
        Random r = new Random(11);
        String[][] labels = {{"Bank"}, {"Bank", "W0"}, {"Bank", "W0", "S0"}, {"Bank", "W0", "S0", "V0"}, {"Bank", "W0", "S00"}, {"Bank", "W1"},
            {"Bank", "W1", "S0"}, {"Bank", "W10"}, {"Other"}, null};
        List<GraphInfo> graphs = new ArrayList<>();
        for (int k = 0; k < 300; k++) {
            graphs.add(new GraphInfo(k + 1, "urn:g:" + k, GraphTier.EDITION, k, null, labels[r.nextInt(labels.length)]));
        }
        GraphInfo[] sorted = graphs.toArray(GraphInfo[]::new);
        java.util.Arrays.sort(sorted, GraphInfo.ORDER);
        for (String[] node : labels) {
            if (node == null) {
                continue;
            }
            int[] run = GraphLens.range(sorted, node);
            for (int k = 0; k < sorted.length; k++) {
                assertEquals(sorted[k].under(node), k >= run[0] && k < run[1], "graph " + k + " under " + String.join(".", node));
            }
        }
    }

    @Test
    void theLensRecognisesOnlyTheExplorersEdgePlan() {
        List<Term.Iri> nodes = List.of(new Term.Iri("urn:a"), new Term.Iri("urn:b"));
        QueryPlan plan = LensPlans.edges(nodes, true, 5001);
        LensPlans.Edges e = LensPlans.match(plan).orElseThrow();
        assertEquals(nodes, e.nodes());
        assertTrue(e.out());
        assertEquals(5001, e.limit());
        assertTrue(LensPlans.match(LensPlans.edges(nodes, false, 10)).map(x -> !x.out()).orElse(false));
        // anything else, however close, is SQL's
        QueryPlan.Slice s = (QueryPlan.Slice) plan;
        assertTrue(LensPlans.match(((QueryPlan.Distinct) s.input()).input()).isEmpty());
        QueryPlan.Project p = (QueryPlan.Project) ((QueryPlan.Distinct) s.input()).input();
        QueryPlan.OrderBy o = (QueryPlan.OrderBy) p.input();
        QueryPlan.Filter f = (QueryPlan.Filter) o.input();
        QueryPlan noFilter = new QueryPlan.Slice(new QueryPlan.Distinct(new QueryPlan.Project(new QueryPlan.OrderBy(f.input(), o.keys(), o.ascending()),
                p.vars())), 0, 5001);
        assertTrue(LensPlans.match(noFilter).isEmpty());
    }

    @Test
    void sortsAgreeWithTheJdk() {
        Random r = new Random(3);
        int[] values = new int[10_000];
        for (int k = 0; k < values.length; k++) {
            values[k] = r.nextInt(500);
        }
        int[] perm = Sorts.permutation(values.length, (a, b) -> Integer.compare(values[a], values[b]));
        for (int k = 1; k < perm.length; k++) {
            assertTrue(values[perm[k - 1]] <= values[perm[k]]);
        }
        try (Staging st = new Staging()) {
            var x = st.mem.ints(3_000);
            var y = st.mem.ints(3_000);
            var z = st.mem.ints(3_000);
            List<long[]> ref = new ArrayList<>();
            for (int k = 0; k < 3_000; k++) {
                int a = r.nextInt(20), b = r.nextInt(20), c = r.nextInt(20);
                Mem.i(x, k, a);
                Mem.i(y, k, b);
                Mem.i(z, k, c);
                ref.add(new long[] {a, b, c});
            }
            Sorts.triples(x, y, z, 0, 3_000);
            ref.sort(Comparator.<long[]>comparingLong(t -> t[0]).thenComparingLong(t -> t[1]).thenComparingLong(t -> t[2]));
            for (int k = 0; k < 3_000; k++) {
                assertEquals(ref.get(k)[0], Mem.i(x, k));
                assertEquals(ref.get(k)[1], Mem.i(y, k));
                assertEquals(ref.get(k)[2], Mem.i(z, k));
            }
        }
    }
}
