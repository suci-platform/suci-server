// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The triples section of {@code semantic-diff-1} (S16 §1): a set difference over (subject, predicate, object), within each class of graph
 * ({@link Terms#graphClass}), terms compared by value (one id per value), blank nodes after canonical labelling.
 *
 * <p><b>Blank nodes.</b> Each graph's blank nodes are labelled canonically: colours refined from their statements until stable, and where
 * colours stay tied, each member of the first tied class individualised in turn and the smallest resulting graph kept. Two graphs that are
 * the same up to blank node names get the same labels. The work is counted, {@link Caps#BLANK_NODE_STEPS} steps a graph; past it, the
 * statements with blank nodes of that class of graph are reported as replaced (removed on side a, added on side b) and the diff is coarse.
 * The labels decide only which statements are equal; the items hold each side's own term ids.
 *
 * <p><b>CHANGED.</b> A predicate the ontology limits to one value ({@link Terms#singleValued}) whose one object on side a became one other
 * object on side b; otherwise a removal and an addition. Items are grouped by subject. Pure.
 */
final class TripleDiff {

    /** A statement as compared: its class of graph, and subject and object as a term id or a blank node's canonical label. */
    record Key(String cls, boolean sBlank, long s, long p, boolean oBlank, long o) {
    }

    /** A triples item before its ordinal. */
    record Pending(ItemKind kind, Ref.Quad a, Ref.Quad b) {
    }

    record Result(List<Pending> items, boolean coarse) {
    }

    private static final Comparator<Key> ORDER = Comparator.comparing(Key::cls).thenComparing(Key::sBlank).thenComparingLong(Key::s)
            .thenComparingLong(Key::p).thenComparing(Key::oBlank).thenComparingLong(Key::o);

    private TripleDiff() {
    }

    static Result diff(List<Ref.Quad> qa, List<Ref.Quad> qb, Terms terms) {
        Map<String, List<Ref.Quad>> ca = byClass(qa, terms), cb = byClass(qb, terms);
        java.util.TreeSet<String> classes = new java.util.TreeSet<>(ca.keySet());
        classes.addAll(cb.keySet());
        boolean coarse = false;
        List<Object[]> rows = new ArrayList<>();                         // {Key for order, rank, Pending}
        for (String cls : classes) {
            List<Ref.Quad> xa = ca.getOrDefault(cls, List.of()), xb = cb.getOrDefault(cls, List.of());
            Map<Long, Long> la = Labeller.labels(xa, terms), lb = Labeller.labels(xb, terms);
            boolean replaced = la == null || lb == null;
            coarse |= replaced;
            Map<Key, Ref.Quad> ka = keyed(cls, xa, terms, la, replaced), kb = keyed(cls, xb, terms, lb, replaced);
            List<Ref.Quad> blankA = replaced ? blanks(xa, terms) : List.of(), blankB = replaced ? blanks(xb, terms) : List.of();
            Map<Key, Ref.Quad> removed = new TreeMap<>(ORDER), added = new TreeMap<>(ORDER);
            ka.forEach((k, q) -> {
                if (!kb.containsKey(k)) {
                    removed.put(k, q);
                }
            });
            kb.forEach((k, q) -> {
                if (!ka.containsKey(k)) {
                    added.put(k, q);
                }
            });
            // a single-valued predicate with one object on each side: CHANGED
            Map<List<Object>, List<Key>> remBy = new LinkedHashMap<>(), addBy = new LinkedHashMap<>();
            removed.keySet().forEach(k -> {
                if (terms.singleValued(k.p())) {
                    remBy.computeIfAbsent(List.of(k.sBlank(), k.s(), k.p()), x -> new ArrayList<>()).add(k);
                }
            });
            added.keySet().forEach(k -> {
                if (terms.singleValued(k.p())) {
                    addBy.computeIfAbsent(List.of(k.sBlank(), k.s(), k.p()), x -> new ArrayList<>()).add(k);
                }
            });
            for (Map.Entry<List<Object>, List<Key>> e : remBy.entrySet()) {
                List<Key> other = addBy.get(e.getKey());
                if (e.getValue().size() == 1 && other != null && other.size() == 1) {
                    Key ka1 = e.getValue().getFirst(), kb1 = other.getFirst();
                    rows.add(new Object[] {ka1, 0, new Pending(ItemKind.CHANGED, removed.remove(ka1), added.remove(kb1))});
                }
            }
            removed.forEach((k, q) -> rows.add(new Object[] {k, 1, new Pending(ItemKind.REMOVED, q, null)}));
            added.forEach((k, q) -> rows.add(new Object[] {k, 2, new Pending(ItemKind.ADDED, null, q)}));
            // past the labelling bound: the blank-node statements of this class, replaced whole
            for (Ref.Quad q : blankA) {
                rows.add(new Object[] {rawKey(cls, q, terms), 1, new Pending(ItemKind.REMOVED, q, null)});
            }
            for (Ref.Quad q : blankB) {
                rows.add(new Object[] {rawKey(cls, q, terms), 2, new Pending(ItemKind.ADDED, null, q)});
            }
        }
        rows.sort((x, y) -> {
            Key kx = (Key) x[0], ky = (Key) y[0];
            int c = Comparator.comparing(Key::cls).thenComparing(Key::sBlank).thenComparingLong(Key::s).thenComparingLong(Key::p).compare(kx, ky);
            if (c == 0) {
                c = Integer.compare((Integer) x[1], (Integer) y[1]);
            }
            if (c == 0) {
                c = ORDER.compare(kx, ky);
            }
            if (c == 0) {                                                  // replaced blank statements: by their own ids
                c = Comparator.comparingLong(Ref.Quad::graph).thenComparingLong(Ref.Quad::subject).thenComparingLong(Ref.Quad::predicate)
                        .thenComparingLong(Ref.Quad::object).compare(side((Pending) x[2]), side((Pending) y[2]));
            }
            return c;
        });
        List<Pending> out = new ArrayList<>(rows.size());
        rows.forEach(r -> out.add((Pending) r[2]));
        return new Result(List.copyOf(out), coarse);
    }

    private static Ref.Quad side(Pending p) {
        return p.a() != null ? p.a() : p.b();
    }

    private static Map<String, List<Ref.Quad>> byClass(List<Ref.Quad> quads, Terms terms) {
        Map<String, List<Ref.Quad>> out = new TreeMap<>();
        List<Ref.Quad> sorted = new ArrayList<>(quads);
        sorted.sort(Comparator.comparingLong(Ref.Quad::graph).thenComparingLong(Ref.Quad::subject).thenComparingLong(Ref.Quad::predicate)
                .thenComparingLong(Ref.Quad::object));
        for (Ref.Quad q : sorted) {
            out.computeIfAbsent(terms.graphClass(q.graph()), k -> new ArrayList<>()).add(q);
        }
        return out;
    }

    /** Each statement of the class by its key; the first quad (by ids) stands for a statement stated twice. Blank statements left out when replaced. */
    private static Map<Key, Ref.Quad> keyed(String cls, List<Ref.Quad> quads, Terms terms, Map<Long, Long> labels, boolean replaced) {
        Map<Key, Ref.Quad> out = new HashMap<>();
        for (Ref.Quad q : quads) {
            boolean sb = terms.blank(q.subject()), ob = terms.blank(q.object());
            if ((sb || ob) && replaced) {
                continue;
            }
            Key k = new Key(cls, sb, sb ? labels.get(q.subject()) : q.subject(), q.predicate(), ob, ob ? labels.get(q.object()) : q.object());
            out.putIfAbsent(k, q);
        }
        return out;
    }

    private static List<Ref.Quad> blanks(List<Ref.Quad> quads, Terms terms) {
        List<Ref.Quad> out = new ArrayList<>();
        for (Ref.Quad q : quads) {
            if (terms.blank(q.subject()) || terms.blank(q.object())) {
                out.add(q);
            }
        }
        return out;
    }

    private static Key rawKey(String cls, Ref.Quad q, Terms terms) {
        return new Key(cls, terms.blank(q.subject()), q.subject(), q.predicate(), terms.blank(q.object()), q.object());
    }

    /** Canonical labels of one graph's blank nodes, within {@link Caps#BLANK_NODE_STEPS} steps. */
    static final class Labeller {
        private static final long SEED = 0x5DEECE66DL, MARK = 0x9E3779B97F4A7C15L;

        private final List<Ref.Quad> quads;
        private final Terms terms;
        private final long[] blanks;                                       // sorted term ids
        private final Map<Long, Integer> index = new HashMap<>();
        private final long[][] edges;                                      // per blank: {dir, p, other, otherBlankIndex or -1} flattened
        private final long[] steps;                                        // shared by every component of one graph: the bound is per graph

        private static final class OutOfSteps extends RuntimeException {
            OutOfSteps() {
                super(null, null, false, false);
            }
        }

        private Labeller(List<Ref.Quad> quads, Terms terms, long[] steps) {
            this.quads = quads;
            this.terms = terms;
            this.steps = steps;
            java.util.TreeSet<Long> b = new java.util.TreeSet<>();
            for (Ref.Quad q : quads) {
                if (terms.blank(q.subject())) {
                    b.add(q.subject());
                }
                if (terms.blank(q.object())) {
                    b.add(q.object());
                }
            }
            blanks = b.stream().mapToLong(Long::longValue).toArray();
            for (int i = 0; i < blanks.length; i++) {
                index.put(blanks[i], i);
            }
            List<List<long[]>> per = new ArrayList<>();
            for (int i = 0; i < blanks.length; i++) {
                per.add(new ArrayList<>());
            }
            for (Ref.Quad q : quads) {
                Integer si = index.get(q.subject()), oi = index.get(q.object());
                if (si != null) {
                    per.get(si).add(new long[] {0, q.predicate(), q.object(), oi == null ? -1 : oi});
                }
                if (oi != null) {
                    per.get(oi).add(new long[] {1, q.predicate(), q.subject(), si == null ? -1 : si});
                }
            }
            edges = new long[blanks.length][];
            for (int i = 0; i < blanks.length; i++) {
                long[] flat = new long[per.get(i).size() * 4];
                for (int k = 0; k < per.get(i).size(); k++) {
                    System.arraycopy(per.get(i).get(k), 0, flat, 4 * k, 4);
                }
                edges[i] = flat;
            }
        }

        /**
         * The labels (blank term id to label), empty when the graph has no blank node, or null past the bound. Each connected blank-node
         * component is labelled alone, so a component nobody touched keeps its labels whatever is added elsewhere (refinement rounds and
         * individualisation stay inside it). A label carries its component's canonical form, and identical components are numbered, so two
         * copies of one component are two, and a third added shows as one addition.
         */
        static Map<Long, Long> labels(List<Ref.Quad> quads, Terms terms) {
            long[] steps = new long[1];
            Labeller whole = new Labeller(quads, terms, steps);
            int n = whole.blanks.length;
            if (n == 0) {
                return Map.of();
            }
            int[] parent = new int[n];
            for (int i = 0; i < n; i++) {
                parent[i] = i;
            }
            for (int i = 0; i < n; i++) {
                long[] e = whole.edges[i];
                for (int k = 0; k < e.length / 4; k++) {
                    if (e[4 * k + 3] >= 0) {
                        int x = root(parent, i), y = root(parent, (int) e[4 * k + 3]);
                        if (x != y) {
                            parent[Math.max(x, y)] = Math.min(x, y);      // the root is the component's smallest index
                        }
                    }
                }
            }
            Map<Integer, List<Ref.Quad>> parts = new TreeMap<>();
            for (Ref.Quad q : quads) {
                Integer si = whole.index.get(q.subject()), oi = whole.index.get(q.object());
                if (si == null && oi == null) {
                    continue;                                             // a statement without a blank node is in no component
                }
                parts.computeIfAbsent(root(parent, si != null ? si : oi), k -> new ArrayList<>()).add(q);
            }
            try {
                Map<Long, Long> out = new HashMap<>();
                Map<Long, Integer> copies = new HashMap<>();
                for (List<Ref.Quad> part : parts.values()) {
                    Labeller l = new Labeller(part, terms, steps);
                    long[] colour = new long[l.blanks.length];
                    Arrays.fill(colour, SEED);
                    long[] canon = l.canon(colour);
                    long form = SEED;
                    for (long[] row : l.graph(canon)) {
                        for (long v : row) {
                            form = mix(form, v);
                        }
                    }
                    int copy = copies.merge(form, 1, Integer::sum);
                    for (int i = 0; i < canon.length; i++) {
                        out.put(l.blanks[i], mix(mix(form, copy), canon[i]));
                    }
                }
                return out;
            } catch (OutOfSteps e) {
                return null;
            }
        }

        private static int root(int[] parent, int i) {
            while (parent[i] != i) {
                parent[i] = parent[parent[i]];
                i = parent[i];
            }
            return i;
        }

        private void spend(long n) {
            steps[0] += n;
            if (steps[0] > Caps.BLANK_NODE_STEPS) {
                throw new OutOfSteps();
            }
            Lcs.stopIfAsked();
        }

        /** Colours refined until no class splits. */
        private long[] refine(long[] colour) {
            long[] c = colour.clone();
            int classes = distinct(c);
            while (true) {
                long[] next = new long[c.length];
                for (int i = 0; i < c.length; i++) {
                    long[] e = edges[i];
                    spend(1 + e.length / 4);
                    long[] sig = new long[e.length / 4];
                    for (int k = 0; k < sig.length; k++) {
                        long other = e[4 * k + 3] >= 0 ? mix(MARK, c[(int) e[4 * k + 3]]) : mix(e[4 * k + 2], 0);
                        sig[k] = mix(mix(e[4 * k], e[4 * k + 1]), other);
                    }
                    Arrays.sort(sig);
                    long h = c[i];
                    for (long s : sig) {
                        h = mix(h, s);
                    }
                    next[i] = h;
                }
                int now = distinct(next);
                c = next;
                if (now == classes) {
                    return c;
                }
                classes = now;
            }
        }

        /** Canonical colours: refined, then the first tied class individualised member by member, the smallest graph kept. */
        private long[] canon(long[] colour) {
            long[] c = refine(colour);
            Map<Long, List<Integer>> classes = new TreeMap<>();
            for (int i = 0; i < c.length; i++) {
                classes.computeIfAbsent(c[i], k -> new ArrayList<>()).add(i);
            }
            List<Integer> target = null;
            for (List<Integer> members : classes.values()) {
                if (members.size() > 1 && (target == null || members.size() < target.size())) {
                    target = members;
                }
            }
            if (target == null) {
                return c;
            }
            long[] best = null;
            long[][] bestGraph = null;
            for (int m : target) {
                long[] t = c.clone();
                t[m] = mix(t[m], MARK);
                long[] r = canon(t);
                long[][] g = graph(r);
                if (best == null || compare(g, bestGraph) < 0) {
                    best = r;
                    bestGraph = g;
                }
            }
            return best;
        }

        /** The graph under these colours: its statements as sorted rows, for comparing two labellings. */
        private long[][] graph(long[] colour) {
            spend(quads.size());
            long[][] rows = new long[quads.size()][];
            for (int k = 0; k < quads.size(); k++) {
                Ref.Quad q = quads.get(k);
                Integer si = index.get(q.subject()), oi = index.get(q.object());
                rows[k] = new long[] {si == null ? 0 : 1, si == null ? q.subject() : colour[si], q.predicate(), oi == null ? 0 : 1,
                        oi == null ? q.object() : colour[oi]};
            }
            Arrays.sort(rows, Labeller::compareRow);
            return rows;
        }

        private static int compareRow(long[] x, long[] y) {
            for (int i = 0; i < x.length; i++) {
                int c = Long.compare(x[i], y[i]);
                if (c != 0) {
                    return c;
                }
            }
            return 0;
        }

        private static int compare(long[][] x, long[][] y) {
            for (int i = 0; i < Math.min(x.length, y.length); i++) {
                int c = compareRow(x[i], y[i]);
                if (c != 0) {
                    return c;
                }
            }
            return Integer.compare(x.length, y.length);
        }

        private static int distinct(long[] c) {
            return (int) Arrays.stream(c).distinct().count();
        }

        /** A fixed 64-bit mix of two values (SplitMix64's finaliser over their combination): the same on every node and every run. */
        static long mix(long h, long v) {
            long z = h * 0x9E3779B97F4A7C15L + v + 0x632BE59BD9B4E019L;
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            return z ^ (z >>> 31);
        }
    }
}
