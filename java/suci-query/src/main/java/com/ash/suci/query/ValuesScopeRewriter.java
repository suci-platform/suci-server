// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The {@link ScopeRewriter} for a provider that is given graphs (Sprint 9): every pattern of the plan is tied, in the plan itself, to the
 * scope's graphs, so the provider can run it with no scope of its own and still read nothing else.
 * <ul>
 * <li>{@code GRAPH <iri>}: kept when the scope has the graph; otherwise the pattern becomes {@code VALUES} of its variables with no rows,
 * so a graph the reader cannot see and a graph that does not exist answer alike;</li>
 * <li>{@code GRAPH ?g}: {@code VALUES ?g} of the scope's graphs, joined first;</li>
 * <li>the default graph: each pattern reads a hidden graph variable bound the same way, and is then projected to its own variables and made
 * distinct, which is the union of the scope as a set of triples (a triple held by two graphs matches once);</li>
 * <li>a property path only on a constant graph: a path over the union would need every step bound to the scope, which a provider given
 * one pattern cannot be told, so it is refused;</li>
 * <li>unless the provider declares property paths ({@link #ValuesScopeRewriter(boolean)}, Sprint 12): a path in {@code GRAPH ?g} is bound
 * like a pattern (each step stays in the one graph, and the graph is the scope's), and a path on the default graph is kept on the default
 * graph, which such a provider answers over the union of the scope it is given and nothing else (the SPARQL plugin's {@code FROM}
 * clauses).</li>
 * </ul>
 * {@code EXISTS} patterns are rewritten the same way. A plan with a pattern that has no graph was never scoped, and is refused.
 */
public final class ValuesScopeRewriter implements ScopeRewriter {

    /** The prefix of the hidden graph variables; the parser never makes a name that starts so ({@link SparqlParser#var}). */
    static final String HIDDEN = "_g";

    private final boolean storeScopesPaths;

    /** For a provider that does not answer property paths over a scope: paths only inside {@code GRAPH} with a named graph. */
    public ValuesScopeRewriter() {
        this(false);
    }

    /**
     * @param storeScopesPaths the provider declares property paths ({@code GraphCapabilities.propertyPaths}) and answers a path on the default
     *                         graph over the union of the scope it is given, every step inside it
     */
    public ValuesScopeRewriter(boolean storeScopesPaths) {
        this.storeScopesPaths = storeScopesPaths;
    }

    @Override
    public QueryPlan rewrite(QueryPlan plan, GraphScope.Rule.Graphs scope) {
        if (plan == null) {
            throw new GraphException(GraphException.Kind.INVALID, "There is no query plan.");
        }
        if (scope == null) {
            throw new GraphException(GraphException.Kind.UNSCOPED, "no scope: refused");
        }
        Set<String> taken = new HashSet<>();
        names(plan, taken);
        return new Run(scope, taken, storeScopesPaths).plan(plan);
    }

    /** One rewrite: the scope's graphs, sorted (a deterministic plan), and the names already used. */
    private static final class Run {
        private final Set<String> graphs = new java.util.TreeSet<>();
        private final List<List<Term>> rows = new ArrayList<>();
        private final Set<String> taken;
        private final boolean storeScopesPaths;
        private int hidden;

        Run(GraphScope.Rule.Graphs scope, Set<String> taken, boolean storeScopesPaths) {
            this.storeScopesPaths = storeScopesPaths;
            scope.graphs().forEach(g -> graphs.add(g.value()));
            graphs.forEach(g -> rows.add(List.of(new Term.Iri(g))));
            this.taken = taken;
        }

        QueryPlan plan(QueryPlan p) {
            return switch (p) {
                case QueryPlan.Pattern x -> pattern(x);
                case QueryPlan.PathPattern x -> path(x);
                case QueryPlan.Join j -> new QueryPlan.Join(plan(j.left()), plan(j.right()));
                case QueryPlan.LeftJoin l -> new QueryPlan.LeftJoin(plan(l.left()), plan(l.right()), l.filter() == null ? null : expr(l.filter()));
                case QueryPlan.Union u -> new QueryPlan.Union(plan(u.left()), plan(u.right()));
                case QueryPlan.Minus m -> new QueryPlan.Minus(plan(m.left()), plan(m.right()));
                case QueryPlan.Filter f -> new QueryPlan.Filter(expr(f.condition()), plan(f.input()));
                case QueryPlan.Extend e -> new QueryPlan.Extend(plan(e.input()), e.var(), expr(e.expr()));
                case QueryPlan.Values v -> v;
                case QueryPlan.Group g -> {
                    Map<String, Expr> aggs = new LinkedHashMap<>();
                    g.aggregates().forEach((k, v) -> aggs.put(k, expr(v)));
                    yield new QueryPlan.Group(plan(g.input()), g.keys().stream().map(this::expr).toList(), aggs);
                }
                case QueryPlan.Project x -> new QueryPlan.Project(plan(x.input()), x.vars());
                case QueryPlan.Distinct d -> new QueryPlan.Distinct(plan(d.input()));
                case QueryPlan.OrderBy o -> new QueryPlan.OrderBy(plan(o.input()), o.keys().stream().map(this::expr).toList(), o.ascending());
                case QueryPlan.Slice s -> new QueryPlan.Slice(plan(s.input()), s.offset(), s.limit());
            };
        }

        private Expr expr(Expr e) {
            return switch (e) {
                case Expr.Var v -> v;
                case Expr.Const c -> c;
                case Expr.Call c -> new Expr.Call(c.function(), c.args().stream().map(this::expr).toList());
                case Expr.Exists x -> new Expr.Exists(plan(x.pattern()), x.negated());
            };
        }

        private QueryPlan pattern(QueryPlan.Pattern p) {
            Expr g = p.graph();
            if (g == null) {
                throw new GraphException(GraphException.Kind.UNSCOPED, "A pattern has no graph, so it is refused.");
            }
            if (QueryPlan.DEFAULT_GRAPH.equals(g)) {
                Expr.Var h = hiddenVar();
                QueryPlan scoped = new QueryPlan.Join(values(h.name()), new QueryPlan.Pattern(h, p.subject(), p.predicate(), p.object()));
                return new QueryPlan.Distinct(new QueryPlan.Project(scoped, vars(p.subject(), p.predicate(), p.object())));
            }
            return switch (g) {
                case Expr.Const c -> inScope(c) ? p : nothing(vars(p.subject(), p.predicate(), p.object()));
                case Expr.Var v -> new QueryPlan.Join(values(v.name()), p);
                default -> throw new GraphException(GraphException.Kind.INVALID, "A pattern position is a variable or a constant.");
            };
        }

        private QueryPlan path(QueryPlan.PathPattern p) {
            Expr g = p.graph();
            if (g == null) {
                throw new GraphException(GraphException.Kind.UNSCOPED, "A pattern has no graph, so it is refused.");
            }
            if (g instanceof Expr.Const c && !QueryPlan.DEFAULT_GRAPH.equals(c)) {
                return inScope(c) ? p : nothing(vars(p.subject(), p.object()));
            }
            if (storeScopesPaths) {
                if (QueryPlan.DEFAULT_GRAPH.equals(g)) {
                    return p;                                   // the provider reads the default graph as the scope's union only
                }
                if (g instanceof Expr.Var v) {
                    return new QueryPlan.Join(values(v.name()), p);
                }
            }
            throw new GraphException(GraphException.Kind.UNSUPPORTED,
                    "This graph store answers a property path only inside GRAPH with a named graph.");
        }

        private boolean inScope(Expr.Const c) {
            return c.value() instanceof Term.Iri i && graphs.contains(i.value());
        }

        private QueryPlan.Values values(String var) {
            return new QueryPlan.Values(List.of(var), rows);
        }

        private static QueryPlan nothing(List<String> vars) {
            return new QueryPlan.Values(vars, List.of());
        }

        private Expr.Var hiddenVar() {
            String name;
            do {
                name = HIDDEN + hidden++;
            } while (taken.contains(name));
            taken.add(name);
            return new Expr.Var(name);
        }

        private static List<String> vars(Expr... positions) {
            Set<String> out = new LinkedHashSet<>();
            for (Expr e : positions) {
                if (e instanceof Expr.Var v) {
                    out.add(v.name());
                }
            }
            return List.copyOf(out);
        }
    }

    /** Every variable name the plan uses, so a hidden one never meets it. */
    private static void names(QueryPlan p, Set<String> out) {
        switch (p) {
            case QueryPlan.Pattern x -> java.util.stream.Stream.of(x.graph(), x.subject(), x.predicate(), x.object()).forEach(e -> names(e, out));
            case QueryPlan.PathPattern x -> java.util.stream.Stream.of(x.graph(), x.subject(), x.object()).forEach(e -> names(e, out));
            case QueryPlan.Join j -> {
                names(j.left(), out);
                names(j.right(), out);
            }
            case QueryPlan.LeftJoin l -> {
                names(l.left(), out);
                names(l.right(), out);
                names(l.filter(), out);
            }
            case QueryPlan.Union u -> {
                names(u.left(), out);
                names(u.right(), out);
            }
            case QueryPlan.Minus m -> {
                names(m.left(), out);
                names(m.right(), out);
            }
            case QueryPlan.Filter f -> {
                names(f.condition(), out);
                names(f.input(), out);
            }
            case QueryPlan.Extend e -> {
                out.add(e.var());
                names(e.expr(), out);
                names(e.input(), out);
            }
            case QueryPlan.Values v -> out.addAll(v.vars());
            case QueryPlan.Group g -> {
                out.addAll(g.aggregates().keySet());
                g.keys().forEach(k -> names(k, out));
                g.aggregates().values().forEach(a -> names(a, out));
                names(g.input(), out);
            }
            case QueryPlan.Project x -> {
                out.addAll(x.vars());
                names(x.input(), out);
            }
            case QueryPlan.Distinct d -> names(d.input(), out);
            case QueryPlan.OrderBy o -> {
                o.keys().forEach(k -> names(k, out));
                names(o.input(), out);
            }
            case QueryPlan.Slice s -> names(s.input(), out);
        }
    }

    private static void names(Expr e, Set<String> out) {
        switch (e) {
            case null -> { }
            case Expr.Var v -> out.add(v.name());
            case Expr.Const c -> { }
            case Expr.Call c -> c.args().forEach(a -> names(a, out));
            case Expr.Exists x -> names(x.pattern(), out);
        }
    }
}
