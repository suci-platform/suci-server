// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The WebGL explorer's two answers (Sprint 10): a node's neighbourhood and one group of its leaves. Every row comes from a {@link Source},
 * which reads the graph store with the caller's scope, so a node, an edge, a label, a type, a degree or a group count here is counted over
 * what the caller may read and nothing else; a hidden neighbour is not met, so it cannot change an answer, a count or the
 * {@code truncated} flag. The existence of the starting node is settled by the caller before any of this runs.
 */
final class Explorer {

    /** Rows read from the store; {@code cut} when the store stopped at the row cap or its time limit. */
    record Rows(List<Map<String, Term>> rows, boolean cut) {
    }

    /** Runs one plan with the caller's scope, reading at most {@code max} rows. */
    interface Source {
        Rows select(QueryPlan plan, int max);
    }

    record Edge(String source, String predicate, String target) {
    }

    /** A node of an answer. */
    record Node(String iri, String label, List<String> types, int degree, int hop) {
    }

    record Group(String groupId, String parent, String type, int count) {
    }

    record Neighbourhood(List<Node> nodes, List<Edge> edges, List<Group> groups, boolean truncated, String truncatedBy) {
    }

    record Leaves(List<Node> nodes, List<Edge> edges, int count, String next, boolean truncated, String truncatedBy) {
    }

    /** Rows read for one set of nodes, one direction: the most; past it the answer says it was cut. */
    static final int ROW_CAP = 5000;
    static final int CHUNK = 200;
    /** Above this many nodes, leaves are grouped by their rdf:type. */
    static final int LOD_ABOVE = 300;
    static final int GROUP_MIN = 2;
    static final int MAX_HOPS = 3, MAX_LIMIT = 2000, DEFAULT_LIMIT = 500;
    static final int LEAVES_DEFAULT = 200, LEAVES_MAX = 500;
    static final String UNTYPED = "untyped";

    private final Source source;
    private final Instant deadline;
    private final java.util.function.Supplier<Instant> clock;

    Explorer(Source source, Instant deadline, java.util.function.Supplier<Instant> clock) {
        this.source = source;
        this.deadline = deadline;
        this.clock = clock;
    }

    private boolean late() {
        return clock.get().isAfter(deadline);
    }

    // ------------------------------------------------------------------------------------------------------------------ neighbourhood

    Neighbourhood neighbourhood(String root, int hops, int limit) {
        Map<String, Integer> hop = new LinkedHashMap<>();
        hop.put(root, 0);
        Set<Edge> edges = new LinkedHashSet<>();
        boolean cut = false, timed = false;
        for (int h = 0; h <= hops && !timed; h++) {
            List<String> frontier = new ArrayList<>();
            final int level = h;
            hop.forEach((k, v) -> {
                if (v == level) {
                    frontier.add(k);
                }
            });
            for (int i = 0; i < frontier.size() && !timed; i += CHUNK) {
                if (late()) {
                    timed = true;
                    break;
                }
                for (boolean out : new boolean[] {true, false}) {
                    Rows r = edgeRows(frontier.subList(i, Math.min(frontier.size(), i + CHUNK)), out);
                    cut |= r.cut();
                    for (Map<String, Term> row : r.rows()) {
                        Edge e = edge(row, out);
                        if (e == null) {
                            continue;
                        }
                        edges.add(e);
                        String other = out ? e.target() : e.source();
                        if (h < hops && !hop.containsKey(other)) {
                            if (hop.size() >= limit) {
                                cut = true;
                            } else {
                                hop.put(other, h + 1);
                            }
                        }
                    }
                }
            }
        }
        Map<String, Set<String>> neighbours = new HashMap<>();
        Map<String, Integer> degree = new HashMap<>();
        for (Edge e : edges) {
            degree.merge(e.source(), 1, Integer::sum);
            if (!e.source().equals(e.target())) {
                degree.merge(e.target(), 1, Integer::sum);
                neighbours.computeIfAbsent(e.source(), k -> new TreeSet<>()).add(e.target());
                neighbours.computeIfAbsent(e.target(), k -> new TreeSet<>()).add(e.source());
            }
        }
        Meta meta = meta(hop.keySet());
        cut |= meta.cut;
        // leaves are grouped only in a crowded picture, and only when a group is worth the click
        Set<String> collapsed = new HashSet<>();
        List<Group> groups = new ArrayList<>();
        if (hop.size() > LOD_ABOVE) {
            Map<String, List<String>> byKey = new TreeMap<>();
            Map<String, String[]> keyParts = new HashMap<>();
            for (String n : hop.keySet()) {
                Set<String> nb = neighbours.getOrDefault(n, Set.of());
                if (!n.equals(root) && nb.size() == 1 && hop.containsKey(nb.iterator().next())) {
                    String parent = nb.iterator().next();
                    String type = firstType(meta.types.get(n));
                    String key = parent + "\n" + groupId(type);
                    byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(n);
                    keyParts.put(key, new String[] {parent, type});
                }
            }
            byKey.forEach((k, members) -> {
                if (members.size() >= GROUP_MIN) {
                    String[] part = keyParts.get(k);
                    groups.add(new Group(groupId(part[1]), part[0], part[1], members.size()));
                    collapsed.addAll(members);
                }
            });
        }
        List<Node> nodes = new ArrayList<>();
        for (Map.Entry<String, Integer> n : hop.entrySet()) {
            if (!collapsed.contains(n.getKey())) {
                nodes.add(new Node(n.getKey(), meta.labels.get(n.getKey()), meta.types.getOrDefault(n.getKey(), List.of()),
                        degree.getOrDefault(n.getKey(), 0), n.getValue()));
            }
        }
        nodes.sort(Comparator.comparingInt(Node::hop).thenComparing(Node::iri));
        List<Edge> shown = new ArrayList<>();
        for (Edge e : edges) {
            if (hop.containsKey(e.source()) && hop.containsKey(e.target()) && !collapsed.contains(e.source()) && !collapsed.contains(e.target())) {
                shown.add(e);
            }
        }
        shown.sort(Comparator.comparing(Edge::source).thenComparing(Edge::predicate).thenComparing(Edge::target));
        groups.sort(Comparator.comparing(Group::parent).thenComparing(Group::groupId));
        return new Neighbourhood(nodes, shown, groups, cut || timed, timed ? "TIME" : cut ? "ROWS" : null);
    }

    // ----------------------------------------------------------------------------------------------------------------------- a group

    /** The leaves of {@code root} of one group ({@code null} when the group names no leaf at all), a page from {@code offset}. */
    Leaves leaves(String root, String group, int offset, int limit) {
        boolean cut = false;
        Set<Edge> edges = new LinkedHashSet<>();
        TreeSet<String> neighbours = new TreeSet<>();
        for (boolean out : new boolean[] {true, false}) {
            Rows mine = edgeRows(List.of(root), out);
            cut |= mine.cut();
            for (Map<String, Term> row : mine.rows()) {
                Edge e = edge(row, out);
                if (e != null && !e.source().equals(e.target())) {
                    edges.add(e);
                    neighbours.add(out ? e.target() : e.source());
                }
            }
        }
        List<String> all = new ArrayList<>(neighbours);
        Map<String, Set<String>> reach = new HashMap<>();
        Map<String, Integer> degree = new HashMap<>();
        boolean timed = false;
        for (int i = 0; i < all.size(); i += CHUNK) {
            if (late()) {
                timed = true;
                break;
            }
            List<String> chunk = all.subList(i, Math.min(all.size(), i + CHUNK));
            Set<Edge> seen = new LinkedHashSet<>();
            for (boolean out : new boolean[] {true, false}) {
                Rows r = edgeRows(chunk, out);
                cut |= r.cut();
                for (Map<String, Term> row : r.rows()) {
                    Edge e = edge(row, out);
                    if (e != null) {
                        seen.add(e);
                    }
                }
            }
            for (Edge e : seen) {
                for (String end : new TreeSet<>(List.of(e.source(), e.target()))) {
                    if (neighbours.contains(end)) {
                        degree.merge(end, 1, Integer::sum);
                        String other = end.equals(e.source()) ? e.target() : e.source();
                        if (!other.equals(end)) {
                            reach.computeIfAbsent(end, k -> new TreeSet<>()).add(other);
                        }
                    }
                }
            }
        }
        List<String> leaves = new ArrayList<>();
        for (String n : all) {
            Set<String> r = reach.get(n);
            if (r != null && r.size() == 1 && r.contains(root)) {
                leaves.add(n);
            }
        }
        Meta meta = meta(leaves);
        cut |= meta.cut;
        List<String> inGroup = new ArrayList<>();
        for (String n : leaves) {
            if (groupId(firstType(meta.types.get(n))).equals(group)) {
                inGroup.add(n);
            }
        }
        int count = inGroup.size();
        List<Node> nodes = new ArrayList<>();
        Set<String> page = new HashSet<>();
        for (int i = offset; i < Math.min(count, offset + limit); i++) {
            String n = inGroup.get(i);
            page.add(n);
            nodes.add(new Node(n, meta.labels.get(n), meta.types.getOrDefault(n, List.of()), degree.getOrDefault(n, 0), 1));
        }
        List<Edge> shown = new ArrayList<>();
        for (Edge e : edges) {
            if (page.contains(e.source()) || page.contains(e.target())) {
                shown.add(e);
            }
        }
        shown.sort(Comparator.comparing(Edge::source).thenComparing(Edge::predicate).thenComparing(Edge::target));
        String next = offset + limit < count ? "o:" + (offset + limit) : null;
        return new Leaves(nodes, shown, count, next, cut || timed, timed ? "TIME" : cut ? "ROWS" : null);
    }

    // --------------------------------------------------------------------------------------------------------------------- the reads

    /** The edges (not types or labels) between IRIs that leave ({@code out}) or enter the nodes, in a fixed order. */
    private Rows edgeRows(List<String> nodes, boolean out) {
        Expr.Var g = new Expr.Var("g"), n = new Expr.Var("n"), p = new Expr.Var("p"), x = new Expr.Var("x");
        QueryPlan pattern = out ? new QueryPlan.Pattern(g, n, p, x) : new QueryPlan.Pattern(g, x, p, n);
        QueryPlan joined = new QueryPlan.Join(values(nodes), pattern);
        QueryPlan plan = new QueryPlan.Slice(new QueryPlan.Distinct(new QueryPlan.Project(
                new QueryPlan.OrderBy(joined, List.of(n, p, x), List.of(true, true, true)), List.of("n", "p", "x"))), 0, ROW_CAP + 1L);
        Rows r = source.select(plan, ROW_CAP + 1);
        boolean over = r.rows().size() > ROW_CAP;
        return new Rows(over ? r.rows().subList(0, ROW_CAP) : r.rows(), r.cut() || over);
    }

    /** The edge a row makes, or null for a literal end, a type or a label (those are said by the node, not drawn). */
    private static Edge edge(Map<String, Term> row, boolean out) {
        if (!(row.get("n") instanceof Term.Iri n) || !(row.get("x") instanceof Term.Iri x) || !(row.get("p") instanceof Term.Iri p)) {
            return null;
        }
        String pred = p.value();
        if (pred.equals(GraphQueries.RDF_TYPE) || GraphQueries.LABELS.contains(pred)) {
            return null;
        }
        return out ? new Edge(n.value(), pred, x.value()) : new Edge(x.value(), pred, n.value());
    }

    private static QueryPlan.Values values(Collection<String> iris) {
        List<List<Term>> rows = new ArrayList<>();
        for (String i : iris) {
            rows.add(List.of(new Term.Iri(i)));
        }
        return new QueryPlan.Values(List.of("n"), rows);
    }

    private static final class Meta {
        final Map<String, String> labels = new HashMap<>();
        final Map<String, List<String>> types = new HashMap<>();
        boolean cut;
    }

    private static final int META_ROWS = 20_000;

    /** Each node's label (the least of its labels) and types, read in the caller's scope. */
    private Meta meta(Collection<String> iris) {
        Meta m = new Meta();
        List<String> all = new ArrayList<>(iris);
        Expr.Var g = new Expr.Var("g"), n = new Expr.Var("n"), v = new Expr.Var("v");
        for (int i = 0; i < all.size(); i += CHUNK) {
            QueryPlan.Values vals = values(all.subList(i, Math.min(all.size(), i + CHUNK)));
            QueryPlan labels = null;
            for (String lp : GraphQueries.LABELS) {
                QueryPlan one = new QueryPlan.Pattern(g, n, new Expr.Const(new Term.Iri(lp)), v);
                labels = labels == null ? one : new QueryPlan.Union(labels, one);
            }
            for (Map<String, Term> row : run(vals, labels, n, v, m)) {
                if (row.get("n") instanceof Term.Iri node && row.get("v") instanceof Term.Literal l) {
                    m.labels.merge(node.value(), l.lexical(), (a, b) -> a.compareTo(b) <= 0 ? a : b);
                }
            }
            QueryPlan types = new QueryPlan.Pattern(g, n, new Expr.Const(new Term.Iri(GraphQueries.RDF_TYPE)), v);
            for (Map<String, Term> row : run(vals, types, n, v, m)) {
                if (row.get("n") instanceof Term.Iri node && row.get("v") instanceof Term.Iri t) {
                    List<String> list = m.types.computeIfAbsent(node.value(), k -> new ArrayList<>());
                    if (!list.contains(t.value())) {
                        list.add(t.value());
                    }
                }
            }
        }
        m.types.values().forEach(Collections::sort);
        return m;
    }

    private List<Map<String, Term>> run(QueryPlan.Values vals, QueryPlan pattern, Expr.Var n, Expr.Var v, Meta m) {
        QueryPlan plan = new QueryPlan.Slice(new QueryPlan.Distinct(new QueryPlan.Project(new QueryPlan.OrderBy(new QueryPlan.Join(vals, pattern),
                List.of(n, v), List.of(true, true)), List.of("n", "v"))), 0, META_ROWS + 1L);
        Rows r = source.select(plan, META_ROWS + 1);
        m.cut |= r.cut() || r.rows().size() > META_ROWS;
        return r.rows().size() > META_ROWS ? r.rows().subList(0, META_ROWS) : r.rows();
    }

    // ------------------------------------------------------------------------------------------------------------------------ groups

    private static String firstType(List<String> types) {
        return types == null || types.isEmpty() ? null : types.getFirst();
    }

    /** A group is named by its type alone; the parent is the node it is asked under. */
    static String groupId(String type) {
        return type == null ? UNTYPED : "t:" + Base64.getUrlEncoder().withoutPadding().encodeToString(type.getBytes(StandardCharsets.UTF_8));
    }

    private static final java.util.regex.Pattern GROUP_ID = java.util.regex.Pattern.compile("untyped|t:[A-Za-z0-9_-]{1,2000}");

    static boolean wellFormed(String groupId) {
        return groupId != null && GROUP_ID.matcher(groupId).matches();
    }
}
