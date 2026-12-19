// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.query;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.QueryPlan.Path;
import com.ash.suci.graph.spi.GraphException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * One property path as SQL (Sprint 9). Every relation here has the columns {@code a} (where a match started) and {@code n} (where it has
 * got to), and {@code g} first when the path is evaluated per named graph ({@code GRAPH ?g}).
 *
 * <p><b>Scope at every step.</b> A step is a read of {@code rdf_quads} restricted, there and then, to the scope's graphs and to the
 * statements current at its known time ({@link #step}): the recursive term of a repeat reads the quads itself, so a path can never hop
 * through a graph the reader cannot see, not even to reach one it can.
 *
 * <p><b>Semantics (SPARQL 1.1, as Jena answers).</b> A link, an inverse, a sequence and an alternative keep duplicates (a sequence is a
 * join through a hidden node, an alternative a union); a repeat ({@code * + ?}) answers each pair once. Outside {@code GRAPH} each step
 * reads the union of the scope as a set of triples. A repeat follows at most {@link #MAX_DEPTH} steps; cycles end because the recursion
 * keeps one row per pair and depth.
 *
 * <p><b>Seeds.</b> A relation may start from a seed (a CTE of starting rows) or from anywhere. A path that can match zero steps needs a
 * seed: zero steps from a node is the node itself, and "every node" is not something a reader's query may enumerate.
 */
final class PathSql {

    /** The most steps a repeated path follows. */
    static final int MAX_DEPTH = 8;

    /** How the path's graph is given. */
    enum Mode {
        /** Outside {@code GRAPH}: the union of the scope, a set of triples. */
        DEFAULT,
        /** {@code GRAPH <iri>}: one graph, which may be outside the scope or not exist (then nothing matches). */
        NAMED,
        /** {@code GRAPH ?g}: each graph of the scope on its own; relations carry {@code g}. */
        VAR
    }

    private final Function<Term, Long> ids;
    private final Function<String, String> next;
    private final Mode mode;
    private final long graph;
    private final Instant knownAt;
    private final List<String> ctes = new ArrayList<>();
    private final List<String> depthProbes = new ArrayList<>();
    private boolean recursive;

    PathSql(Function<Term, Long> ids, Function<String, String> next, Mode mode, long graph, Instant knownAt) {
        this.ids = ids;
        this.next = next;
        this.mode = mode;
        this.graph = graph;
        this.knownAt = knownAt;
    }

    // ------------------------------------------------------------------------------------------------------------------- the plan's side

    /** True when the path can match zero steps (it then needs a seed). */
    static boolean nullable(Path p) {
        return switch (p) {
            case Path.Link l -> false;
            case Path.NegatedSet n -> false;
            case Path.Inverse i -> nullable(i.path());
            case Path.Sequence s -> nullable(s.first()) && nullable(s.second());
            case Path.Alternative a -> nullable(a.left()) || nullable(a.right());
            case Path.Repeat r -> r.min() == 0 || nullable(r.path());
        };
    }

    /**
     * The same path with a repeat of a repeat folded into one ({@code (p+)*} is {@code p*}, {@code (p?)+} is {@code p*}): both answer
     * each pair once, so the fold changes nothing but lets the step of every remaining repeat be a path that cannot match zero steps.
     */
    static Path normal(Path p) {
        return switch (p) {
            case Path.Link l -> l;
            case Path.NegatedSet n -> n;
            case Path.Inverse i -> new Path.Inverse(normal(i.path()));
            case Path.Sequence s -> new Path.Sequence(normal(s.first()), normal(s.second()));
            case Path.Alternative a -> new Path.Alternative(normal(a.left()), normal(a.right()));
            case Path.Repeat r -> {
                Path in = normal(r.path());
                if (in instanceof Path.Repeat x && simple(r) && simple(x)) {
                    yield new Path.Repeat(x.path(), r.min() * x.min(), r.max() == -1 || x.max() == -1 ? -1 : 1);
                }
                yield new Path.Repeat(in, r.min(), r.max());
            }
        };
    }

    private static boolean simple(Path.Repeat r) {
        return (r.min() == 0 || r.min() == 1) && (r.max() == 1 || r.max() == -1);
    }

    /** Refuses what this compiler does not answer, before anything runs. {@code path} is normalised. */
    static void check(Path path) {
        switch (path) {
            case Path.Link l -> { }
            case Path.NegatedSet n -> throw unsupported("Negated property sets (!) in property paths are not supported.");
            case Path.Inverse i -> check(i.path());
            case Path.Sequence s -> {
                check(s.first());
                check(s.second());
            }
            case Path.Alternative a -> {
                check(a.left());
                check(a.right());
            }
            case Path.Repeat r -> {
                if (r.max() == 0) {
                    throw new GraphException(GraphException.Kind.INVALID, "A repeated property path repeats at least once.");
                }
                if (r.min() < 0 || (r.max() != -1 && r.max() < r.min())) {
                    throw new GraphException(GraphException.Kind.INVALID, "A repeated property path has a minimum no larger than its maximum.");
                }
                if (r.min() > MAX_DEPTH || r.max() > MAX_DEPTH) {
                    throw unsupported("A property path may repeat at most " + MAX_DEPTH + " steps.");
                }
                check(r.path());
                if (nullable(r.path())) {
                    throw unsupported("A repeated property path whose repeated part can match zero steps is not supported.");
                }
            }
        }
    }

    /** Every predicate the path names. */
    static void predicates(Path p, java.util.Set<Term> out) {
        switch (p) {
            case Path.Link l -> out.add(l.predicate());
            case Path.NegatedSet n -> {
                out.addAll(n.predicates());
                out.addAll(n.inverse());
            }
            case Path.Inverse i -> predicates(i.path(), out);
            case Path.Sequence s -> {
                predicates(s.first(), out);
                predicates(s.second(), out);
            }
            case Path.Alternative a -> {
                predicates(a.left(), out);
                predicates(a.right(), out);
            }
            case Path.Repeat r -> predicates(r.path(), out);
        }
    }

    private static GraphException unsupported(String message) {
        return new GraphException(GraphException.Kind.UNSUPPORTED, message);
    }

    // ------------------------------------------------------------------------------------------------------------------------- seeds

    /** A seed of one constant node: in each graph of the scope ({@code VAR}), in the named graph if the scope has it, or in the union. */
    String constantSeed(long id) {
        String c = id + "::bigint";
        return cte(switch (mode) {
            case DEFAULT -> "SELECT " + c + " AS a, " + c + " AS n";
            case NAMED -> "SELECT " + c + " AS a, " + c + " AS n WHERE " + graph + " IN (SELECT graph_id FROM scope)";
            case VAR -> "SELECT sc.graph_id AS g, " + c + " AS a, " + c + " AS n FROM scope sc";
        });
    }

    /** A seed of the values a variable already has in {@code rel}'s column {@code col} (the left side of a join). */
    String columnSeed(String rel, String col) {
        String v = "l." + col;
        return cte(switch (mode) {
            case DEFAULT -> "SELECT DISTINCT " + v + " AS a, " + v + " AS n FROM " + rel + " l WHERE " + v + " IS NOT NULL";
            case NAMED -> "SELECT DISTINCT " + v + " AS a, " + v + " AS n FROM " + rel + " l WHERE " + v + " IS NOT NULL AND " + graph
                    + " IN (SELECT graph_id FROM scope)";
            case VAR -> "SELECT DISTINCT sc.graph_id AS g, " + v + " AS a, " + v + " AS n FROM " + rel + " l CROSS JOIN scope sc WHERE " + v
                    + " IS NOT NULL";
        });
    }

    /**
     * One statement per unbounded repeat, true when the repeat was stopped by the depth cap: a pair first reached one step beyond it. Each
     * carries this path's CTEs, so it reads the same scoped rows the answer was built from and no other.
     */
    List<String> depthChecks() {
        return depthProbes.stream().map(this::with).toList();
    }

    /** The statement around a relation: its CTEs, then {@code select} (which reads the relation). */
    String with(String select) {
        return ctes.isEmpty() ? select : "WITH " + (recursive ? "RECURSIVE " : "") + String.join(", ", ctes) + " " + select;
    }

    // ---------------------------------------------------------------------------------------------------------------------- relations

    private String g(String alias) {
        return mode == Mode.VAR ? alias + ".g AS g, " : "";
    }

    private String sameGraph(String x, String y) {
        return mode == Mode.VAR ? " AND " + x + ".g = " + y + ".g" : "";
    }

    private String cols(String alias) {
        return (mode == Mode.VAR ? alias + ".g, " : "") + alias + ".a, " + alias + ".n";
    }

    private String cte(String sql) {
        String name = next.apply("pc");
        ctes.add(name + " AS (" + sql + ")");
        return name;
    }

    /**
     * One step's quads as a FROM item of alias {@code q} (columns g, s, p, o): the predicate, the statements current at the known time, read
     * graph by graph from the scope (the named graph, in NAMED mode), never by term first. {@code from}, when not null, is the end the walk
     * comes from ({@code s} or {@code o}) and {@code fromSql} its value; {@code graphSql}, in VAR mode, the graph the walk is in.
     */
    private String quads(String q, long predicate, String from, String fromSql, String graphSql) {
        List<String> conds = new ArrayList<>();
        conds.add(q + ".p = " + ScopeSql.blind(predicate));
        if (from != null) {
            conds.add(q + "." + from + " = " + fromSql);
        }
        if (graphSql != null) {
            // the walk's graph came from the scope already: one range of it, still through the fence
            return "(SELECT " + q + ".g, " + q + ".s, " + q + ".p, " + q + ".o FROM rdf_quads " + q + " WHERE " + q + ".g = " + graphSql + " AND " + q
                    + ".g IN (SELECT graph_id FROM scope) AND " + ScopeSql.current(q, knownAt) + " AND " + String.join(" AND ", conds) + " OFFSET 0) " + q;
        }
        return ScopeSql.scoped(q, mode == Mode.NAMED ? ScopeSql.oneGraph(graph) : "scope", conds, knownAt);
    }

    private long predicate(Path.Link l) {
        return ids.apply(l.predicate());
    }

    /**
     * The matches of {@code p}, forwards or backwards, from {@code seed} (a CTE of rows {@code [g,] a, n}: each continues from n and keeps
     * its a), or from anywhere when {@code seed} is null; a seed row with duplicates gives its matches as many times.
     */
    String eval(Path p, boolean forward, String seed) {
        if (seed == null && nullable(p)) {
            throw unsupported("A property path that can match zero steps needs a constant, or a variable bound before it, at one end.");
        }
        return switch (p) {
            case Path.Link l -> link(predicate(l), forward, seed);
            case Path.Inverse i -> eval(i.path(), !forward, seed);
            case Path.Alternative a -> "SELECT " + cols("x") + " FROM (" + eval(a.left(), forward, seed) + ") x UNION ALL SELECT " + cols("y")
                    + " FROM (" + eval(a.right(), forward, seed) + ") y";
            case Path.Sequence s -> {
                Path first = forward ? s.first() : s.second();
                Path then = forward ? s.second() : s.first();
                if (seed != null || !nullable(first)) {
                    yield eval(then, forward, cte(eval(first, forward, seed)));
                }
                // from anywhere, and the first part can match zero steps: start from the second part, walk the first one back, turn round
                String second = cte(eval(then, forward, null));
                String back = cte("SELECT " + g("z") + "z.n AS a, z.a AS n FROM " + second + " z");
                yield "SELECT " + g("z") + "z.n AS a, z.a AS n FROM (" + eval(first, !forward, back) + ") z";
            }
            case Path.Repeat r -> repeat(r, forward, seed);
            case Path.NegatedSet n -> throw unsupported("Negated property sets (!) in property paths are not supported.");
        };
    }

    private String link(long predicate, boolean forward, String seed) {
        String from = forward ? "s" : "o";
        String to = forward ? "o" : "s";
        String q = next.apply("q");
        String distinct = mode == Mode.DEFAULT ? "DISTINCT " : "";
        if (seed == null) {
            return "SELECT " + distinct + g(q) + q + "." + from + " AS a, " + q + "." + to + " AS n FROM " + quads(q, predicate, null, null, null);
        }
        String s = next.apply("s");
        return "SELECT " + g(s) + s + ".a AS a, t.n AS n FROM " + seed + " " + s + " CROSS JOIN LATERAL (SELECT " + distinct + q + "." + to
                + " AS n FROM " + quads(q, predicate, from, s + ".n", mode == Mode.VAR ? s + ".g" : null) + ") t";
    }

    /**
     * A repeat: a recursive CTE of {@code (a, n, depth)} from the seed's distinct nodes (or from every first step), each round reading the
     * quads again under the scope. Keeping a row per pair and depth ends cycles; the depth cap ends everything.
     */
    private String repeat(Path.Repeat r, boolean forward, String seed) {
        // an unbounded repeat walks one step past the cap, to tell whether stopping there left anything out
        int cap = r.max() < 0 ? MAX_DEPTH : r.max();
        int walk = r.max() < 0 ? MAX_DEPTH + 1 : cap;
        Path.Link single = null;
        boolean dir = forward;
        Path inner = r.path();
        while (inner instanceof Path.Inverse i) {
            inner = i.path();
            dir = !dir;
        }
        if (inner instanceof Path.Link l) {
            single = l;
        }
        String table = single == null ? materialized("SELECT DISTINCT " + cols("t") + " FROM (" + eval(r.path(), forward, null) + ") t") : null;
        String rec = next.apply("pr");
        String gcol = mode == Mode.VAR ? "g, " : "";
        String base = seed != null
                ? "SELECT DISTINCT " + (mode == Mode.VAR ? "s.g, " : "") + "s.n, s.n, 0 FROM " + seed + " s"
                : "SELECT DISTINCT " + cols("t") + ", 1 FROM (" + (single != null ? link(predicate(single), dir, null) : "SELECT * FROM " + table) + ") t";
        String step;
        if (single != null) {
            String q = next.apply("q");
            step = "SELECT " + (mode == Mode.VAR ? "r.g, " : "") + "r.a, " + q + "n.n, r.d + 1 FROM " + rec + " r CROSS JOIN LATERAL (SELECT " + q + "."
                    + (dir ? "o" : "s") + " AS n FROM " + quads(q, predicate(single), dir ? "s" : "o", "r.n", mode == Mode.VAR ? "r.g" : null) + ") " + q
                    + "n WHERE r.d < " + walk;
        } else {
            step = "SELECT " + (mode == Mode.VAR ? "r.g, " : "") + "r.a, t.n, r.d + 1 FROM " + rec + " r JOIN " + table + " t ON t.a = r.n"
                    + sameGraph("t", "r") + " WHERE r.d < " + walk;
        }
        recursive = true;
        ctes.add(rec + "(" + gcol + "a, n, d) AS (" + base + " UNION " + step + ")");
        String pairs = "SELECT DISTINCT " + gcol + "a, n FROM " + rec + " WHERE d >= " + r.min() + " AND d <= " + cap;
        if (walk > cap) {
            depthProbes.add("SELECT EXISTS (SELECT 1 FROM " + rec + " b WHERE b.d = " + walk + " AND NOT EXISTS (SELECT 1 FROM " + rec + " w WHERE w.d BETWEEN " + r.min()
                    + " AND " + cap + " AND w.a = b.a AND w.n = b.n" + sameGraph("w", "b") + "))");
        }
        if (seed == null) {
            return pairs;
        }
        String s = next.apply("s");
        return "SELECT " + g(s) + s + ".a AS a, c.n AS n FROM " + seed + " " + s + " JOIN (" + pairs + ") c ON c.a = " + s + ".n" + sameGraph("c", s);
    }

    private String materialized(String sql) {
        String name = next.apply("pt");
        ctes.add(name + " AS MATERIALIZED (" + sql + ")");
        return name;
    }
}
