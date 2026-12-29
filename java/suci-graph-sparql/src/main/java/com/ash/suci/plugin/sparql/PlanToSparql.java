// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Sūci's query algebra back to SPARQL 1.1 text, for a store given graphs (Sprint 12, owner decision 1). The plan has already been rewritten
 * by the server's scoped reader, so it reads only the scope's graphs; the text restricts the store a second time with its dataset clauses:
 * {@code FROM NAMED} for every graph of the scope, and {@code FROM} for every graph of the scope when a pattern reads the default graph (the
 * union of the scope, as a set of triples). A graph the scope does not name is not in the query's dataset at all, so even a wrong plan
 * cannot reach it.
 *
 * <p>Each plan node becomes a group whose SPARQL algebra is that node: a join is two groups side by side, OPTIONAL carries its filter, BIND
 * and FILTER close their own group, and Project, Distinct, OrderBy and Slice below the root become sub-selects. Two shapes of the scope
 * rewriter are folded back, because the dataset already restricts them and the {@code VALUES} of every graph would make the text grow with
 * the scope for each pattern: {@code VALUES ?g {scope} . GRAPH ?g {...}} becomes {@code GRAPH ?g {...}}, and the default graph's hidden
 * graph variable under its Distinct and Project becomes a pattern on the default graph.
 *
 * <p>Refused before anything is sent: a pattern with no graph, or with a constant graph outside the scope (both are bugs upstream,
 * {@code UNSCOPED}); GROUP BY (the plan does not keep an aggregate's DISTINCT or separator, so it could not be answered faithfully); a
 * function this store does not declare; a repeat other than {@code *}, {@code +} and {@code ?}; a blank node or a quoted triple used as a
 * constant. One instance compiles one query: it is not shared between threads.
 */
public final class PlanToSparql {

    /** The expression functions compiled (SPARQL 1.1 names; {@code IN} and {@code NOT IN} are the list forms): the PostgreSQL provider's set. */
    public static final Set<String> FUNCTIONS = Set.of("=", "!=", "<", ">", "<=", ">=", "&&", "||", "!", "bound", "sameTerm", "isIRI", "isURI",
            "isBlank", "isLiteral", "str", "lang", "datatype", "IN", "NOT IN");

    private static final Set<String> INFIX = Set.of("=", "!=", "<", ">", "<=", ">=", "&&", "||");
    private static final String XSD_STRING = Term.Literal.XSD_STRING.value();

    private final Set<String> scope = new TreeSet<>();
    private final Set<String> names = new HashSet<>();
    private boolean defaultGraph;
    private int fresh;

    /** A compiler for queries restricted to {@code scope}, which names at least one graph. */
    public PlanToSparql(Set<Term.Iri> scope) {
        if (scope == null || scope.isEmpty()) {
            throw new GraphException(GraphException.Kind.UNSCOPED, "no scope: refused");
        }
        scope.forEach(g -> this.scope.add(g.value()));
    }

    /** A SELECT query for the plan, with at most {@code rowCap} rows ({@code LIMIT}), the caller's own limit kept when it is lower. */
    public String select(QueryPlan plan, long rowCap) {
        if (rowCap < 1) {
            throw new IllegalArgumentException("rowCap must be at least 1");
        }
        names(plan);
        String body = selectText(plan, rowCap);
        return datasetInto(body);
    }

    /** An ASK query for the plan. */
    public String ask(QueryPlan plan) {
        names(plan);
        String where = group(plan);
        return datasetInto("ASK\nWHERE " + where);
    }

    /** Every statement of one graph of the scope, a page at a time, in a fixed order. */
    public String graph(Term.Iri graph, long offset, long limit) {
        if (graph == null || !scope.contains(graph.value())) {
            throw new GraphException(GraphException.Kind.UNSCOPED, "A graph outside the scope was asked for, so it is refused.");
        }
        return "SELECT ?s ?p ?o\nFROM NAMED " + iri(graph.value()) + "\nWHERE { GRAPH " + iri(graph.value()) + " { ?s ?p ?o } }\nORDER BY ?s ?p ?o\n"
                + "LIMIT " + limit + (offset > 0 ? " OFFSET " + offset : "");
    }

    // ----------------------------------------------------------------------------------------------------------------------------- queries

    /** The dataset clauses go between the query form and WHERE; the body starts with its form (SELECT ... or ASK) on the first line. */
    private String datasetInto(String body) {
        int nl = body.indexOf('\n');
        StringBuilder out = new StringBuilder(body.length() + scope.size() * 64);
        out.append(body, 0, nl + 1);
        if (defaultGraph) {
            for (String g : scope) {
                out.append("FROM ").append(iri(g)).append('\n');
            }
        }
        for (String g : scope) {
            out.append("FROM NAMED ").append(iri(g)).append('\n');
        }
        out.append(body, nl + 1, body.length());
        return out.toString();
    }

    /**
     * A SELECT for {@code plan}: its Slice, Distinct, Project and OrderBy (in the order SPARQL applies them) become the query's own modifiers;
     * whatever is below them is the WHERE group. {@code rowCap} 0: no cap of the caller's.
     */
    private String selectText(QueryPlan plan, long rowCap) {
        QueryPlan p = plan;
        long offset = 0;
        long limit = -1;
        boolean distinct = false;
        List<String> vars = null;
        QueryPlan.OrderBy order = null;
        if (p instanceof QueryPlan.Slice s) {
            offset = s.offset();
            limit = s.limit();
            p = s.input();
        }
        if (p instanceof QueryPlan.Distinct d) {
            distinct = true;
            p = d.input();
        }
        if (p instanceof QueryPlan.Project x) {
            vars = x.vars();
            p = x.input();
        }
        if (p instanceof QueryPlan.OrderBy o) {
            order = o;
            p = o.input();
        }
        StringBuilder q = new StringBuilder("SELECT ");
        if (distinct) {
            q.append("DISTINCT ");
        }
        q.append(projection(vars)).append("\nWHERE ").append(group(p));
        if (order != null) {
            q.append("\nORDER BY");
            for (int k = 0; k < order.keys().size(); k++) {
                q.append(order.ascending().get(k) ? " ASC(" : " DESC(").append(expr(order.keys().get(k))).append(')');
            }
        }
        long cap = rowCap > 0 ? (limit < 0 ? rowCap : Math.min(limit, rowCap)) : limit;
        if (cap >= 0) {
            q.append("\nLIMIT ").append(cap);
        }
        if (offset > 0) {
            q.append("\nOFFSET ").append(offset);
        }
        return q.toString();
    }

    /** The projected variables; none at all is a variable never bound, so each row is empty (SPARQL cannot select nothing). */
    private String projection(List<String> vars) {
        if (vars == null) {
            return "*";
        }
        if (vars.isEmpty()) {
            return var(freshName());
        }
        StringBuilder out = new StringBuilder();
        for (String v : new LinkedHashSet<>(vars)) {
            out.append(out.isEmpty() ? "" : " ").append(var(v));
        }
        return out.toString();
    }

    // ------------------------------------------------------------------------------------------------------------------------------ groups

    /** The group graph pattern whose algebra is {@code p}. */
    String group(QueryPlan p) {
        return switch (p) {
            case QueryPlan.Pattern x -> inGraph(x.graph(), position(x.subject()) + " " + position(x.predicate()) + " " + position(x.object()));
            case QueryPlan.PathPattern x -> inGraph(x.graph(), position(x.subject()) + " " + path(x.path()) + " " + position(x.object()));
            case QueryPlan.Join j -> {
                String folded = graphVariableFold(j);
                yield folded != null ? folded : "{ " + group(j.left()) + " " + group(j.right()) + " }";
            }
            case QueryPlan.LeftJoin l -> "{ " + group(l.left()) + " OPTIONAL { " + group(l.right())
                    + (l.filter() == null ? "" : " FILTER(" + expr(l.filter()) + ")") + " } }";
            case QueryPlan.Union u -> "{ " + group(u.left()) + " UNION " + group(u.right()) + " }";
            case QueryPlan.Minus m -> "{ " + group(m.left()) + " MINUS " + group(m.right()) + " }";
            case QueryPlan.Filter f -> "{ " + group(f.input()) + " FILTER(" + expr(f.condition()) + ") }";
            case QueryPlan.Extend e -> "{ " + group(e.input()) + " BIND(" + expr(e.expr()) + " AS " + var(e.var()) + ") }";
            case QueryPlan.Values v -> values(v);
            case QueryPlan.Group g -> throw new GraphException(GraphException.Kind.UNSUPPORTED,
                    "The SPARQL operator GROUP BY (with aggregates) is not supported.");
            case QueryPlan.Distinct d -> {
                String folded = defaultGraphFold(d);
                yield folded != null ? folded : "{ " + selectText(d, 0) + " }";
            }
            case QueryPlan.Project x -> "{ " + selectText(x, 0) + " }";
            case QueryPlan.OrderBy o -> "{ " + selectText(o, 0) + " }";
            case QueryPlan.Slice s -> "{ " + selectText(s, 0) + " }";
        };
    }

    /** A pattern in its graph: a constant graph must be in the scope, a variable ranges over the query's named graphs (the scope). */
    private String inGraph(Expr graph, String triple) {
        if (graph == null) {
            throw new GraphException(GraphException.Kind.UNSCOPED, "A pattern has no graph, so it is refused.");
        }
        if (QueryPlan.DEFAULT_GRAPH.equals(graph)) {
            defaultGraph = true;
            return "{ " + triple + " }";
        }
        return switch (graph) {
            case Expr.Var v -> "{ GRAPH " + var(v.name()) + " { " + triple + " } }";
            case Expr.Const c when c.value() instanceof Term.Iri i && scope.contains(i.value()) -> "{ GRAPH " + iri(i.value()) + " { " + triple + " } }";
            case Expr.Const c -> throw new GraphException(GraphException.Kind.UNSCOPED, "A pattern names a graph outside the scope, so it is refused.");
            default -> throw new GraphException(GraphException.Kind.INVALID, "A pattern position is a variable or a constant.");
        };
    }

    /** {@code VALUES ?g {every graph of the scope}} joined to a pattern in {@code GRAPH ?g}: the dataset already says it, so the pattern alone. */
    private String graphVariableFold(QueryPlan.Join j) {
        if (j.left() instanceof QueryPlan.Values v && isScope(v) && graphVar(j.right()) instanceof Expr.Var g && g.name().equals(v.vars().getFirst())) {
            return group(j.right());
        }
        return null;
    }

    /**
     * The scope rewriter's default-graph pattern ({@code DISTINCT} of the pattern's own variables, over {@code VALUES ?h {scope}} joined to the
     * pattern in {@code GRAPH ?h}) is the pattern on the query's default graph: the union of the scope, which the store reads as a set.
     */
    private String defaultGraphFold(QueryPlan.Distinct d) {
        if (d.input() instanceof QueryPlan.Project x && x.input() instanceof QueryPlan.Join j && j.left() instanceof QueryPlan.Values v && isScope(v)
                && j.right() instanceof QueryPlan.Pattern p && p.graph() instanceof Expr.Var h && h.name().equals(v.vars().getFirst())) {
            Set<String> own = new LinkedHashSet<>();
            for (Expr e : List.of(p.subject(), p.predicate(), p.object())) {
                if (e instanceof Expr.Var w) {
                    own.add(w.name());
                }
            }
            if (!own.contains(h.name()) && own.equals(new LinkedHashSet<>(x.vars())) && x.vars().size() == own.size()) {
                return inGraph(QueryPlan.DEFAULT_GRAPH, position(p.subject()) + " " + position(p.predicate()) + " " + position(p.object()));
            }
        }
        return null;
    }

    private static Expr graphVar(QueryPlan p) {
        return switch (p) {
            case QueryPlan.Pattern x -> x.graph();
            case QueryPlan.PathPattern x -> x.graph();
            default -> null;
        };
    }

    /** One variable bound, row by row, to exactly the graphs of the scope. */
    private boolean isScope(QueryPlan.Values v) {
        if (v.vars().size() != 1 || v.rows().size() != scope.size()) {
            return false;
        }
        Set<String> seen = new HashSet<>();
        for (List<Term> row : v.rows()) {
            if (!(row.getFirst() instanceof Term.Iri i) || !scope.contains(i.value()) || !seen.add(i.value())) {
                return false;
            }
        }
        return true;
    }

    private String values(QueryPlan.Values v) {
        if (v.vars().isEmpty()) {
            // no variables: a row is the empty solution; portable without VALUES () syntax
            if (v.rows().isEmpty()) {
                return "{ FILTER(false) }";
            }
            String out = "{ }";
            for (int k = 1; k < v.rows().size(); k++) {
                out = "{ " + out + " UNION { } }";
            }
            return out;
        }
        StringBuilder out = new StringBuilder("{ VALUES (");
        for (String name : v.vars()) {
            out.append(' ').append(var(name));
        }
        out.append(" ) {");
        for (List<Term> row : v.rows()) {
            out.append(" (");
            for (Term t : row) {
                out.append(' ').append(t == null ? "UNDEF" : term(t));
            }
            out.append(" )");
        }
        return out.append(" } }").toString();
    }

    // --------------------------------------------------------------------------------------------------------------------- terms and paths

    private String position(Expr e) {
        return switch (e) {
            case Expr.Var v -> var(v.name());
            case Expr.Const c -> term(c.value());
            default -> throw new GraphException(GraphException.Kind.INVALID, "A pattern position is a variable or a constant.");
        };
    }

    private static String path(QueryPlan.Path p) {
        return switch (p) {
            case QueryPlan.Path.Link l -> iri(l.predicate().value());
            case QueryPlan.Path.Inverse i -> "^(" + path(i.path()) + ")";
            case QueryPlan.Path.Sequence s -> "(" + path(s.first()) + " / " + path(s.second()) + ")";
            case QueryPlan.Path.Alternative a -> "(" + path(a.left()) + " | " + path(a.right()) + ")";
            case QueryPlan.Path.Repeat r when r.min() == 0 && r.max() == -1 -> "(" + path(r.path()) + ")*";
            case QueryPlan.Path.Repeat r when r.min() == 1 && r.max() == -1 -> "(" + path(r.path()) + ")+";
            case QueryPlan.Path.Repeat r when r.min() == 0 && r.max() == 1 -> "(" + path(r.path()) + ")?";
            case QueryPlan.Path.Repeat r -> throw new GraphException(GraphException.Kind.UNSUPPORTED,
                    "This graph store answers only the *, + and ? repeats of a property path.");
            case QueryPlan.Path.NegatedSet n -> {
                if (n.predicates().isEmpty() && n.inverse().isEmpty()) {
                    throw new GraphException(GraphException.Kind.INVALID, "A negated property set names at least one predicate.");
                }
                StringBuilder out = new StringBuilder("!(");
                String sep = "";
                for (Term.Iri i : n.predicates()) {
                    out.append(sep).append(iri(i.value()));
                    sep = " | ";
                }
                for (Term.Iri i : n.inverse()) {
                    out.append(sep).append('^').append(iri(i.value()));
                    sep = " | ";
                }
                yield out.append(')').toString();
            }
        };
    }

    /** The SPARQL form of a constant term; a blank node or a quoted triple cannot be named to a remote store, so it is refused. */
    public static String term(Term t) {
        return switch (t) {
            case Term.Iri i -> iri(i.value());
            case Term.Literal l -> literal(l);
            case Term.BlankNode b -> throw new GraphException(GraphException.Kind.UNSUPPORTED, "This graph store cannot be asked about a blank node.");
            case Term.QuotedTriple q -> throw new GraphException(GraphException.Kind.UNSUPPORTED, "This graph store does not hold quoted triples.");
        };
    }

    /** An IRI; {@link Term.Iri} already refuses the characters that could end it. */
    static String iri(String value) {
        return "<" + value + ">";
    }

    static String literal(Term.Literal l) {
        StringBuilder out = new StringBuilder(l.lexical().length() + 2).append('"');
        l.lexical().codePoints().forEach(c -> {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20 || c == 0x7f) {
                        out.append(String.format("\\u%04X", c));
                    } else {
                        out.appendCodePoint(c);
                    }
                }
            }
        });
        out.append('"');
        if (l.lang() != null) {
            if (!l.lang().matches("[a-z]{1,8}(-[a-z0-9]{1,8})*")) {
                throw new GraphException(GraphException.Kind.INVALID, "A literal has a language tag that is not one.");
            }
            out.append('@').append(l.lang());
        } else if (!XSD_STRING.equals(l.datatype().value())) {
            out.append("^^").append(iri(l.datatype().value()));
        }
        return out.toString();
    }

    private static String var(String name) {
        return "?" + new Expr.Var(name).name();
    }

    // ------------------------------------------------------------------------------------------------------------------------- expressions

    private String expr(Expr e) {
        return switch (e) {
            case Expr.Var v -> var(v.name());
            case Expr.Const c -> term(c.value());
            case Expr.Exists x -> (x.negated() ? "NOT EXISTS " : "EXISTS ") + group(x.pattern());
            case Expr.Call c -> call(c);
        };
    }

    private String call(Expr.Call c) {
        String f = c.function();
        if (!FUNCTIONS.contains(f)) {
            throw new GraphException(GraphException.Kind.UNSUPPORTED, "The function " + f + " is not supported by this graph store.");
        }
        List<Expr> a = c.args();
        if (INFIX.contains(f)) {
            arity(c, 2);
            return "(" + expr(a.get(0)) + " " + f + " " + expr(a.get(1)) + ")";
        }
        return switch (f) {
            case "!" -> {
                arity(c, 1);
                yield "(!" + expr(a.getFirst()) + ")";
            }
            case "IN", "NOT IN" -> {
                if (a.isEmpty()) {
                    throw new GraphException(GraphException.Kind.INVALID, "IN has a value to test.");
                }
                StringBuilder out = new StringBuilder("(").append(expr(a.getFirst())).append(' ').append(f).append(" (");
                for (int k = 1; k < a.size(); k++) {
                    out.append(k > 1 ? ", " : "").append(expr(a.get(k)));
                }
                yield out.append("))").toString();
            }
            case "sameTerm" -> {
                arity(c, 2);
                yield "sameTerm(" + expr(a.get(0)) + ", " + expr(a.get(1)) + ")";
            }
            default -> {
                arity(c, 1);
                yield f + "(" + expr(a.getFirst()) + ")";
            }
        };
    }

    private static void arity(Expr.Call c, int n) {
        if (c.args().size() != n) {
            throw new GraphException(GraphException.Kind.INVALID, "The function " + c.function() + " takes " + n + " argument" + (n == 1 ? "" : "s") + ".");
        }
    }

    // ---------------------------------------------------------------------------------------------------------------------------- names

    /** A variable name the plan does not use. */
    private String freshName() {
        String name;
        do {
            name = "_p" + fresh++;
        } while (names.contains(name));
        names.add(name);
        return name;
    }

    private void names(QueryPlan p) {
        switch (p) {
            case QueryPlan.Pattern x -> List.of(x.subject(), x.predicate(), x.object()).forEach(this::names);
            case QueryPlan.PathPattern x -> List.of(x.subject(), x.object()).forEach(this::names);
            case QueryPlan.Join j -> {
                names(j.left());
                names(j.right());
            }
            case QueryPlan.LeftJoin l -> {
                names(l.left());
                names(l.right());
                if (l.filter() != null) {
                    names(l.filter());
                }
            }
            case QueryPlan.Union u -> {
                names(u.left());
                names(u.right());
            }
            case QueryPlan.Minus m -> {
                names(m.left());
                names(m.right());
            }
            case QueryPlan.Filter f -> {
                names(f.condition());
                names(f.input());
            }
            case QueryPlan.Extend e -> {
                names.add(e.var());
                names(e.expr());
                names(e.input());
            }
            case QueryPlan.Values v -> names.addAll(v.vars());
            case QueryPlan.Group g -> {
                names.addAll(g.aggregates().keySet());
                names(g.input());
            }
            case QueryPlan.Project x -> {
                names.addAll(x.vars());
                names(x.input());
            }
            case QueryPlan.Distinct d -> names(d.input());
            case QueryPlan.OrderBy o -> {
                o.keys().forEach(this::names);
                names(o.input());
            }
            case QueryPlan.Slice s -> names(s.input());
        }
        if (p instanceof QueryPlan.Pattern x && x.graph() instanceof Expr.Var g) {
            names.add(g.name());
        }
        if (p instanceof QueryPlan.PathPattern x && x.graph() instanceof Expr.Var g) {
            names.add(g.name());
        }
    }

    private void names(Expr e) {
        switch (e) {
            case Expr.Var v -> names.add(v.name());
            case Expr.Const c -> { }
            case Expr.Call c -> c.args().forEach(this::names);
            case Expr.Exists x -> names(x.pattern());
        }
    }
}
