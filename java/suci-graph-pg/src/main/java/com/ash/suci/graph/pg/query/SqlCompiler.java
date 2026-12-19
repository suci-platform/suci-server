// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.query;

import static com.ash.suci.graph.pg.query.ScopeSql.quote;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.model.TermIds;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Sūci's algebra to one SQL statement over {@code rdf_quads}, for the supported subset: BGP, property paths ({@link PathSql}), Join,
 * LeftJoin, Filter, Union, Values, Extend, Project, Distinct, OrderBy, Slice and ASK. Anything else is refused by {@link #check} before any
 * SQL runs.
 *
 * <p><b>Scope.</b> The statement starts with the {@code scope} CTE ({@link ScopeSql}). Every read of {@code rdf_quads} is driven from it,
 * graph by graph ({@link ScopeSql#scoped}), and restricted to the statements current at the scope's known time. There is no path from a
 * pattern to {@code rdf_quads} that skips those two conditions, and none that looks a term up before the scope narrows it.
 *
 * <p><b>Terms.</b> Variables carry term ids. Constants are resolved by hash once, before the statement is built; a constant the dictionary
 * does not hold gets a <i>synthetic</i> id below every stored id, decoded from memory. Every constant, stored or not, is described to the
 * statement in a {@code syn} CTE, so naming an unknown term gives the same statement as naming a stored one. A pattern with such a constant
 * still runs, with that id (which matches no stored statement), and every constant reaches the planner blind ({@link ScopeSql#blind}), so how
 * often a term is used where the reader cannot look never shapes the plan; a constant graph is read through the scope ({@link ScopeSql#oneGraph}), so a
 * graph that does not exist ({@link #NO_GRAPH}) and one the reader cannot see are both NULL in the statement and neither is read. Filters read term
 * values by joining {@code rdf_terms} on the ids they need; answers are decoded only after the statement has run.
 *
 * <p><b>Default graph.</b> Patterns outside {@code GRAPH} match the union of the scope as a set of triples: a cluster of such patterns
 * (joins of patterns only) is answered with {@code DISTINCT} over its variables, which equals joining each pattern's distinct triples.
 */
public final class SqlCompiler {

    /** The expression functions supported (SPARQL 1.1 names; {@code IN}/{@code NOT IN} are the list forms). */
    public static final Set<String> FUNCTIONS = Set.of("=", "!=", "<", ">", "<=", ">=", "&&", "||", "!", "bound", "sameTerm", "isIRI", "isURI",
            "isBlank", "isLiteral", "str", "lang", "datatype", "IN", "NOT IN");

    static final String XSD = "http://www.w3.org/2001/XMLSchema#";
    static final String RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
    private static final List<String> INTEGER_TYPES = List.of("integer", "int", "long", "short", "byte", "nonNegativeInteger", "positiveInteger",
            "nonPositiveInteger", "negativeInteger", "unsignedLong", "unsignedInt", "unsignedShort", "unsignedByte");
    private static final Term.Iri STRING = Term.Literal.XSD_STRING;
    private static final Term.Iri LANG_STRING = Term.Literal.LANG_STRING;
    private static final Term.Iri DECIMAL = new Term.Iri(XSD + "decimal");
    private static final Term.Iri FLOAT = new Term.Iri(XSD + "float");
    private static final Term.Iri DOUBLE = new Term.Iri(XSD + "double");
    private static final Term.Iri BOOLEAN = new Term.Iri(XSD + "boolean");
    private static final Term.Iri DATE_TIME = new Term.Iri(XSD + "dateTime");
    private static final Term.Literal TRUE = new Term.Literal("true", BOOLEAN, null);
    private static final Term.Literal FALSE = new Term.Literal("false", BOOLEAN, null);

    private static final String INT_RE = "'^[+-]?[0-9]+$'";
    private static final String DEC_RE = "'^[+-]?([0-9]+(\\.[0-9]*)?|\\.[0-9]+)$'";
    private static final String DBL_RE = "'^([+-]?([0-9]+(\\.[0-9]*)?|\\.[0-9]+)([eE][+-]?[0-9]+)?|[+-]?INF|NaN)$'";
    // The patterns say which lexical forms may be a value; whether one is (2024-02-30, 1e999) is decided by the non-throwing casts
    // (suci_try_*), so a stored literal can never make a query fail, even one in a graph outside the reader's scope.
    private static final String DT_RE = "'^[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])T(([01][0-9]|2[0-3]):[0-5][0-9]:([0-5][0-9]|60)(\\.[0-9]+)?"
            + "|24:00:00(\\.0+)?)(Z|[+-](0[0-9]|1[0-3]):[0-5][0-9]|[+-]14:00)$'";
    private static final String BOOL_RE = "'^(true|false|1|0)$'";

    /** The most steps a repeated property path ({@code * +}) follows. */
    public static final int MAX_PATH_DEPTH = PathSql.MAX_DEPTH;

    /**
     * The graph id a graph IRI gets when no graph has it: graph ids start at 1, so it matches nothing. Not negative, which the statement
     * would print otherwise than a stored id.
     */
    static final long NO_GRAPH = 0;

    /** The most distinct nodes a join may start a property path from. */
    public static final int MAX_PATH_SEEDS = 10_000;

    /**
     * A compiled query: the statement, the answer's variables (in order), the synthetic terms the answer may hold, and the statements a
     * reader runs in the same snapshot around it.
     *
     * @param seedChecks  each counts the distinct nodes a join gives a path to start from (at most {@link #MAX_PATH_SEEDS} + 1); run first,
     *                    and more than {@link #MAX_PATH_SEEDS} refuses the query
     * @param depthChecks each is true when an unbounded repeat stopped at {@link #MAX_PATH_DEPTH} steps with a pair it had not reached yet:
     *                    the answer may then lack pairs further away, and is marked truncated by depth
     */
    public record Compiled(String sql, List<String> vars, Map<Long, Term> synthetic, List<String> seedChecks, List<String> depthChecks) {
        public Compiled(String sql, List<String> vars, Map<Long, Term> synthetic) {
            this(sql, vars, synthetic, List.of(), List.of());
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------- checking

    /**
     * Refuses, before anything runs, a plan this compiler cannot answer exactly: an unscoped pattern ({@code UNSCOPED}), or an operator or
     * function outside the supported subset ({@code UNSUPPORTED}, naming it).
     */
    public static void check(QueryPlan plan) {
        if (plan == null) {
            throw new GraphException(GraphException.Kind.INVALID, "There is no query plan.");
        }
        switch (plan) {
            case QueryPlan.Pattern p -> {
                if (p.graph() == null) {
                    throw new GraphException(GraphException.Kind.UNSCOPED, "A pattern has no graph, so it is refused.");
                }
                if (p.graph() instanceof Expr.Const c && !(c.value() instanceof Term.Iri)) {
                    throw new GraphException(GraphException.Kind.INVALID, "A graph is named by an IRI.");
                }
                for (Expr e : List.of(p.graph(), p.subject(), p.predicate(), p.object())) {
                    if (!(e instanceof Expr.Var) && !(e instanceof Expr.Const)) {
                        throw new GraphException(GraphException.Kind.INVALID, "A pattern position is a variable or a constant.");
                    }
                    if (e instanceof Expr.Const c) {
                        noQuoted(c.value());
                    }
                }
            }
            case QueryPlan.PathPattern p -> checkPath(p, false);
            case QueryPlan.Minus m -> throw unsupported("The SPARQL operator MINUS is not supported.");
            case QueryPlan.Group g -> throw unsupported("The SPARQL operator GROUP BY (with aggregates) is not supported.");
            case QueryPlan.Join j -> {
                check(j.left());
                if (j.right() instanceof QueryPlan.PathPattern p && seedVar(j.left(), p) != null) {
                    checkPath(p, true);
                } else {
                    check(j.right());
                }
            }
            case QueryPlan.LeftJoin l -> {
                check(l.left());
                check(l.right());
                if (l.filter() != null) {
                    checkExpr(l.filter());
                }
            }
            case QueryPlan.Union u -> {
                check(u.left());
                check(u.right());
            }
            case QueryPlan.Filter f -> {
                checkExpr(f.condition());
                check(f.input());
            }
            case QueryPlan.Extend e -> {
                checkExpr(e.expr());
                if (e.expr() instanceof Expr.Call c && (c.function().equals("str") || c.function().equals("lang"))) {
                    throw unsupported("BIND of str() or lang() is not supported: it makes a term the store may not hold.");
                }
                check(e.input());
            }
            case QueryPlan.Values v -> {
                for (List<Term> row : v.rows()) {
                    if (row.size() != v.vars().size()) {
                        throw new GraphException(GraphException.Kind.INVALID, "A VALUES row has as many cells as variables.");
                    }
                    for (Term t : row) {
                        if (t != null) {
                            noQuoted(t);
                        }
                    }
                }
            }
            case QueryPlan.Project p -> check(p.input());
            case QueryPlan.Distinct d -> {
                QueryPlan in = d.input();
                if (in instanceof QueryPlan.Project p) {
                    QueryPlan under = p.input() instanceof QueryPlan.Slice s ? s.input() : p.input();
                    if (under instanceof QueryPlan.OrderBy o) {
                        Set<String> keys = new HashSet<>();
                        o.keys().forEach(k -> vars(k, keys));
                        if (!p.vars().containsAll(keys)) {
                            throw unsupported("DISTINCT with ORDER BY on a variable that is not selected is not supported.");
                        }
                    }
                }
                check(in);
            }
            case QueryPlan.OrderBy o -> {
                if (o.keys().size() != o.ascending().size() || o.keys().isEmpty()) {
                    throw new GraphException(GraphException.Kind.INVALID, "ORDER BY has one direction per key.");
                }
                o.keys().forEach(SqlCompiler::checkExpr);
                check(o.input());
            }
            case QueryPlan.Slice s -> {
                if (s.offset() < 0 || s.limit() < -1) {
                    throw new GraphException(GraphException.Kind.INVALID, "LIMIT and OFFSET are not negative.");
                }
                check(s.input());
            }
        }
    }

    /** A path pattern: scoped, positions that are variables or constants, a path this compiler answers; {@code seeded} by a join. */
    private static void checkPath(QueryPlan.PathPattern p, boolean seeded) {
        if (p.graph() == null) {
            throw new GraphException(GraphException.Kind.UNSCOPED, "A pattern has no graph, so it is refused.");
        }
        if (p.graph() instanceof Expr.Const c && !(c.value() instanceof Term.Iri)) {
            throw new GraphException(GraphException.Kind.INVALID, "A graph is named by an IRI.");
        }
        if (!(p.graph() instanceof Expr.Var) && !(p.graph() instanceof Expr.Const)) {
            throw new GraphException(GraphException.Kind.INVALID, "A pattern position is a variable or a constant.");
        }
        if (p.path() == null) {
            throw new GraphException(GraphException.Kind.INVALID, "A path pattern has a path.");
        }
        for (Expr e : List.of(p.subject(), p.object())) {
            if (!(e instanceof Expr.Var) && !(e instanceof Expr.Const)) {
                throw new GraphException(GraphException.Kind.INVALID, "A pattern position is a variable or a constant.");
            }
            if (e instanceof Expr.Const c) {
                noQuoted(c.value());
            }
        }
        QueryPlan.Path path = PathSql.normal(p.path());
        PathSql.check(path);
        if (!seeded && p.subject() instanceof Expr.Var && p.object() instanceof Expr.Var && PathSql.nullable(path)) {
            throw unsupported("A property path that can match zero steps needs a constant, or a variable bound before it, at one end.");
        }
    }

    /**
     * The variable a join's left side gives a zero-step path on its right to start from: a path end every left solution binds. Only such
     * a path (both ends variables, able to match zero steps) is seeded so; Jena evaluates the same join as a sequence, the same way.
     */
    private static String seedVar(QueryPlan left, QueryPlan.PathPattern p) {
        if (!(p.subject() instanceof Expr.Var s) || !(p.object() instanceof Expr.Var o) || p.path() == null
                || !PathSql.nullable(PathSql.normal(p.path()))) {
            return null;
        }
        Set<String> certain = certain(left);
        return certain.contains(s.name()) ? s.name() : certain.contains(o.name()) ? o.name() : null;
    }

    /** The variables every solution of {@code p} binds (never unbound). */
    private static Set<String> certain(QueryPlan p) {
        Set<String> out = new HashSet<>();
        switch (p) {
            case QueryPlan.Pattern x -> {
                for (Expr e : java.util.Arrays.asList(x.graph(), x.subject(), x.predicate(), x.object())) {
                    if (e instanceof Expr.Var v) {
                        out.add(v.name());
                    }
                }
            }
            case QueryPlan.PathPattern x -> {
                for (Expr e : java.util.Arrays.asList(x.graph(), x.subject(), x.object())) {
                    if (e instanceof Expr.Var v) {
                        out.add(v.name());
                    }
                }
            }
            case QueryPlan.Join j -> {
                out.addAll(certain(j.left()));
                out.addAll(certain(j.right()));
            }
            case QueryPlan.LeftJoin l -> out.addAll(certain(l.left()));
            case QueryPlan.Minus m -> out.addAll(certain(m.left()));
            case QueryPlan.Union u -> {
                out.addAll(certain(u.left()));
                out.retainAll(certain(u.right()));
            }
            case QueryPlan.Filter f -> out.addAll(certain(f.input()));
            case QueryPlan.Extend e -> out.addAll(certain(e.input()));
            case QueryPlan.Values v -> {
                for (int k = 0; k < v.vars().size(); k++) {
                    final int c = k;
                    if (!v.rows().isEmpty() && v.rows().stream().allMatch(r -> r.get(c) != null)) {
                        out.add(v.vars().get(k));
                    }
                }
            }
            case QueryPlan.Project x -> {
                out.addAll(certain(x.input()));
                out.retainAll(x.vars());
            }
            case QueryPlan.Distinct d -> out.addAll(certain(d.input()));
            case QueryPlan.OrderBy o -> out.addAll(certain(o.input()));
            case QueryPlan.Slice s -> out.addAll(certain(s.input()));
            case QueryPlan.Group g -> { }
        }
        return out;
    }

    private static void checkExpr(Expr e) {
        switch (e) {
            case Expr.Var v -> { }
            case Expr.Const c -> noQuoted(c.value());
            case Expr.Exists x -> throw unsupported("The SPARQL operator " + (x.negated() ? "NOT EXISTS" : "EXISTS") + " is not supported.");
            case Expr.Call c -> {
                if (!FUNCTIONS.contains(c.function())) {
                    throw unsupported("The SPARQL function " + c.function() + " is not supported.");
                }
                int n = c.args().size();
                boolean ok = switch (c.function()) {
                    case "!", "bound", "isIRI", "isURI", "isBlank", "isLiteral", "str", "lang", "datatype" -> n == 1;
                    case "IN", "NOT IN" -> n >= 1;
                    default -> n == 2;
                };
                if (!ok) {
                    throw new GraphException(GraphException.Kind.INVALID, "The function " + c.function() + " was given " + n + " arguments.");
                }
                if (c.function().equals("bound") && !(c.args().getFirst() instanceof Expr.Var)) {
                    throw new GraphException(GraphException.Kind.INVALID, "bound() takes a variable.");
                }
                c.args().forEach(SqlCompiler::checkExpr);
            }
        }
    }

    private static void noQuoted(Term t) {
        if (t instanceof Term.QuotedTriple) {
            throw unsupported("Quoted triples (RDF-star) are not supported.");
        }
    }

    private static GraphException unsupported(String message) {
        return new GraphException(GraphException.Kind.UNSUPPORTED, message);
    }

    // ------------------------------------------------------------------------------------------------------------------------ compiling

    private final GraphScope scope;
    private final Instant knownAt;
    private final Map<Term, Long> ids = new HashMap<>();
    private final Map<Long, Term> synthetic = new LinkedHashMap<>();
    private final Map<String, Long> graphIds = new HashMap<>();
    private final List<String> seedChecks = new ArrayList<>();
    private final List<String> depthChecks = new ArrayList<>();
    private final Map<String, String> cols = new HashMap<>();
    private int alias;
    private boolean gterm;

    private SqlCompiler(GraphScope scope) {
        this.scope = scope;
        this.knownAt = ScopeSql.knownAt(scope);
    }

    /**
     * Compiles a checked plan. Reads the dictionary (and {@code rdf_graphs} for named graphs) on {@code c} to resolve the constants.
     *
     * @param ask    true for ASK: the statement returns at most one row and no columns
     * @param rowCap the most rows the statement returns (the caller's limit plus one, to tell a truncated answer)
     */
    public static Compiled compile(Connection c, QueryPlan plan, GraphScope scope, boolean ask, long rowCap) throws SQLException {
        check(plan);
        SqlCompiler sc = new SqlCompiler(GraphScope.require(scope));
        sc.resolve(c, plan);
        Rel root = sc.rel(plan);
        // every constant is described in syn, stored or not, so a query naming a term the dictionary lacks is the same statement as one
        // naming a term it holds (a hidden one): only the values differ
        String prefix = "WITH scope AS MATERIALIZED (" + ScopeSql.cte(scope, sc.gterm) + "), syn(term_id, kind, lexical, datatype_id, lang) AS (VALUES "
                + sc.ids.entrySet().stream().sorted(Map.Entry.comparingByValue()).map(e -> sc.synRow(e.getValue(), e.getKey()))
                        .collect(Collectors.joining(", ")) + ")";
        StringBuilder sql = new StringBuilder(prefix);
        List<String> seedChecks = sc.seedChecks.stream().map(x -> prefix + " " + x).toList();
        List<String> depthChecks = sc.depthChecks.stream().map(x -> prefix + " SELECT (" + x + ")").toList();
        if (ask) {
            sql.append(" SELECT 1 FROM (").append(root.sql).append(") r LIMIT 1");
            return new Compiled(sql.toString(), List.of(), Map.copyOf(sc.synthetic), seedChecks, depthChecks);
        }
        sql.append(" SELECT ").append(root.vars.isEmpty() ? "1" : root.vars.stream().map(v -> "r." + sc.col(v)).collect(Collectors.joining(", ")))
                .append(" FROM (").append(root.sql).append(") r");
        if (!root.order.isEmpty()) {
            sql.append(" ORDER BY ").append(orderBy("r", root.order));
        }
        sql.append(" LIMIT ").append(Math.max(1, rowCap));
        return new Compiled(sql.toString(), List.copyOf(root.vars), Map.copyOf(sc.synthetic), seedChecks, depthChecks);
    }

    /** A column of the hidden sort keys: ascending or not, compared byte-wise (strings in code-point order) or not. */
    private record Key(String col, boolean asc, boolean bytewise) {
    }

    /** A compiled sub-plan: a complete SELECT whose columns are its variables' term ids (and any hidden sort keys). */
    private record Rel(String sql, List<String> vars, Set<String> nullable, List<Key> order, Set<String> orderVars) {
        Rel(String sql, List<String> vars, Set<String> nullable) {
            this(sql, vars, nullable, List.of(), Set.of());
        }
    }

    private String col(String var) {
        return cols.computeIfAbsent(var, v -> "v" + cols.size());
    }

    private String next(String prefix) {
        return prefix + (alias++);
    }

    private static String orderBy(String a, List<Key> keys) {
        return keys.stream().map(k -> a + "." + k.col + (k.bytewise ? " COLLATE \"C\"" : "") + (k.asc ? " ASC NULLS FIRST" : " DESC NULLS LAST"))
                .collect(Collectors.joining(", "));
    }

    private Rel rel(QueryPlan p) {
        return switch (p) {
            case QueryPlan.Pattern x -> cluster(List.of(x));
            case QueryPlan.PathPattern x -> path(x, null, null, null);
            case QueryPlan.Join j -> {
                List<QueryPlan.Pattern> leaves = new ArrayList<>();
                if (patternsOnly(j, leaves)) {
                    yield cluster(leaves);
                }
                if (j.right() instanceof QueryPlan.PathPattern x && seedVar(j.left(), x) != null) {
                    yield seededJoin(rel(j.left()), x, seedVar(j.left(), x));
                }
                yield join(rel(j.left()), rel(j.right()));
            }
            case QueryPlan.LeftJoin l -> leftJoin(rel(l.left()), rel(l.right()), l.filter());
            case QueryPlan.Union u -> union(rel(u.left()), rel(u.right()));
            case QueryPlan.Filter f -> filter(rel(f.input()), f.condition());
            case QueryPlan.Extend e -> extend(rel(e.input()), e.var(), e.expr());
            case QueryPlan.Values v -> values(v);
            case QueryPlan.Project pr -> project(rel(pr.input()), pr.vars());
            case QueryPlan.Distinct d -> distinct(rel(d.input()));
            case QueryPlan.OrderBy o -> orderBy(rel(o.input()), o.keys(), o.ascending());
            case QueryPlan.Slice s -> slice(rel(s.input()), s.offset(), s.limit());
            default -> throw unsupported("The operator " + p.getClass().getSimpleName() + " is not supported.");
        };
    }

    private static boolean patternsOnly(QueryPlan p, List<QueryPlan.Pattern> out) {
        if (p instanceof QueryPlan.Pattern x) {
            out.add(x);
            return true;
        }
        return p instanceof QueryPlan.Join j && patternsOnly(j.left(), out) && patternsOnly(j.right(), out);
    }

    private Rel empty(List<String> vars) {
        String c = vars.stream().map(v -> "NULL::bigint AS " + col(v)).collect(Collectors.joining(", "));
        return new Rel("SELECT " + c + " WHERE false", vars, new HashSet<>(vars));
    }

    /** Patterns joined together: one flat join of quad aliases, each restricted to the scope and to the known time. */
    private Rel cluster(List<QueryPlan.Pattern> patterns) {
        Map<String, String> bound = new LinkedHashMap<>();
        Map<String, String> graphCol = new HashMap<>();
        List<String> from = new ArrayList<>();
        List<String> where = new ArrayList<>();
        boolean union = false;
        for (QueryPlan.Pattern p : patterns) {
            String q = next("q");
            String driver = "scope";
            List<String> conds = new ArrayList<>();
            if (QueryPlan.DEFAULT_GRAPH.equals(p.graph())) {
                union = true;
            } else if (p.graph() instanceof Expr.Const c) {
                driver = ScopeSql.oneGraph(graphId(c));
            } else {
                String v = ((Expr.Var) p.graph()).name();
                if (graphCol.containsKey(v)) {
                    where.add(q + ".g = " + graphCol.get(v));
                } else {
                    graphCol.put(v, q + ".g");
                    gterm = true;
                    bind(bound, where, v, q + "_sc.gterm");
                }
            }
            String[] position = {q + ".s", q + ".p", q + ".o"};
            Expr[] e = {p.subject(), p.predicate(), p.object()};
            for (int k = 0; k < 3; k++) {
                if (e[k] instanceof Expr.Const c) {
                    conds.add(position[k] + " = " + ScopeSql.blind(ids.get(c.value())));      // a synthetic id matches nothing, after the same work
                } else {
                    bind(bound, where, ((Expr.Var) e[k]).name(), position[k]);
                }
            }
            from.add(ScopeSql.scoped(q, driver, conds, knownAt));
        }
        List<String> vars = new ArrayList<>(bound.keySet());
        String select = vars.isEmpty() ? "" : bound.entrySet().stream().map(x -> x.getValue() + " AS " + col(x.getKey()))
                .collect(Collectors.joining(", "));
        String body = " FROM " + String.join(", ", from) + (where.isEmpty() ? "" : " WHERE " + String.join(" AND ", where));
        if (!union) {
            return new Rel("SELECT " + select + body, vars, new HashSet<>());
        }
        // the union of the scope is a set of triples: a triple in two graphs matches once
        return new Rel(vars.isEmpty() ? "SELECT" + body + " LIMIT 1" : "SELECT DISTINCT " + select + body, vars, new HashSet<>());
    }

    /**
     * A constant graph, through the scope: its id when the scope has it, else NULL. A hidden graph and one that does not exist are both
     * NULL inside the statement, so neither is read, and the planner never sees a graph id whose statistics it could act on.
     */
    static String scopedGraph(long gid) {
        return "(SELECT graph_id FROM scope WHERE graph_id = " + gid + ")";
    }

    /** The graph id of a constant graph: the graph's, or {@link #NO_GRAPH} when no graph has that IRI. */
    private long graphId(Expr.Const c) {
        Long gid = graphIds.get(((Term.Iri) c.value()).value());
        return gid == null ? NO_GRAPH : gid;
    }

    /**
     * A path pattern. It starts from a constant end when it has one (forwards from the subject, else backwards from the object), from the
     * values of {@code seedVar} in the CTE {@code left} when a join seeds it, and otherwise from every first step.
     */
    private Rel path(QueryPlan.PathPattern pp, String left, String leftSql, String seedVar) {
        PathSql.Mode mode = QueryPlan.DEFAULT_GRAPH.equals(pp.graph()) ? PathSql.Mode.DEFAULT
                : pp.graph() instanceof Expr.Const ? PathSql.Mode.NAMED : PathSql.Mode.VAR;
        long gid = mode == PathSql.Mode.NAMED ? graphId((Expr.Const) pp.graph()) : 0;
        PathSql ps = new PathSql(ids::get, this::next, mode, gid, knownAt);
        QueryPlan.Path path = PathSql.normal(pp.path());
        boolean subjectFirst;
        String rel;
        if (pp.subject() instanceof Expr.Const c) {
            subjectFirst = true;
            rel = ps.eval(path, true, ps.constantSeed(ids.get(c.value())));
        } else if (pp.object() instanceof Expr.Const c) {
            subjectFirst = false;
            rel = ps.eval(path, false, ps.constantSeed(ids.get(c.value())));
        } else if (left != null) {
            subjectFirst = ((Expr.Var) pp.subject()).name().equals(seedVar);
            rel = ps.eval(path, subjectFirst, ps.columnSeed(left, col(seedVar)));
            seedChecks.add("SELECT count(*) FROM (SELECT DISTINCT l." + col(seedVar) + " FROM (" + leftSql + ") l WHERE l." + col(seedVar)
                    + " IS NOT NULL LIMIT " + (MAX_PATH_SEEDS + 1) + ") x");
        } else {
            subjectFirst = true;
            rel = ps.eval(path, true, null);
        }
        String x = next("x");
        Map<String, String> bound = new LinkedHashMap<>();
        List<String> where = new ArrayList<>();
        String from = "(" + rel + ") " + x;
        String[] ends = subjectFirst ? new String[] {x + ".a", x + ".n"} : new String[] {x + ".n", x + ".a"};
        Expr[] e = {pp.subject(), pp.object()};
        for (int k = 0; k < 2; k++) {
            boolean seeded = k == (subjectFirst ? 0 : 1) && e[k] instanceof Expr.Const;
            if (e[k] instanceof Expr.Const c) {
                if (!seeded) {
                    where.add(ends[k] + " = " + ids.get(c.value()));
                }
            } else {
                bind(bound, where, ((Expr.Var) e[k]).name(), ends[k]);
            }
        }
        if (mode == PathSql.Mode.VAR) {
            String s = next("s");
            from += " JOIN scope " + s + " ON " + s + ".graph_id = " + x + ".g";
            gterm = true;
            bind(bound, where, ((Expr.Var) pp.graph()).name(), s + ".gterm");
        }
        List<String> vars = new ArrayList<>(bound.keySet());
        String select = vars.isEmpty() ? "" : bound.entrySet().stream().map(b -> b.getValue() + " AS " + col(b.getKey())).collect(Collectors.joining(", "));
        String sql = ps.with("SELECT " + select + " FROM " + from + (where.isEmpty() ? "" : " WHERE " + String.join(" AND ", where)));
        for (String check : ps.depthChecks()) {
            depthChecks.add((left == null ? "" : "WITH " + left + " AS MATERIALIZED (" + leftSql + ") ") + "SELECT (" + check + ")");
        }
        return new Rel(sql, vars, new HashSet<>());
    }

    /** A join whose right side is a path that can match zero steps: it starts from the left side's values of {@code seedVar}. */
    private Rel seededJoin(Rel left, QueryPlan.PathPattern pp, String seedVar) {
        String l = next("l");
        Rel j = join(new Rel("SELECT * FROM " + l, left.vars, left.nullable), path(pp, l, left.sql, seedVar));
        return new Rel("WITH " + l + " AS MATERIALIZED (" + left.sql + ") " + j.sql, j.vars, j.nullable);
    }

    private static void bind(Map<String, String> bound, List<String> where, String var, String expr) {
        String before = bound.putIfAbsent(var, expr);
        if (before != null) {
            where.add(expr + " = " + before);
        }
    }

    private Rel join(Rel l, Rel r) {
        List<String> vars = new ArrayList<>(l.vars);
        r.vars.stream().filter(v -> !l.vars.contains(v)).forEach(vars::add);
        Set<String> nullable = new HashSet<>();
        List<String> on = new ArrayList<>();
        List<String> sel = new ArrayList<>();
        for (String v : vars) {
            String c = col(v);
            boolean inL = l.vars.contains(v);
            boolean inR = r.vars.contains(v);
            if (inL && inR) {
                boolean ln = l.nullable.contains(v);
                boolean rn = r.nullable.contains(v);
                on.add(ln || rn ? "(a." + c + " = b." + c + " OR a." + c + " IS NULL OR b." + c + " IS NULL)" : "a." + c + " = b." + c);
                sel.add((ln ? "COALESCE(a." + c + ", b." + c + ")" : "a." + c) + " AS " + c);
                if (ln && rn) {
                    nullable.add(v);
                }
            } else {
                sel.add((inL ? "a." : "b.") + c + " AS " + c);
                if ((inL ? l : r).nullable.contains(v)) {
                    nullable.add(v);
                }
            }
        }
        String sql = "SELECT " + String.join(", ", sel) + " FROM (" + l.sql + ") a "
                + (on.isEmpty() ? "CROSS JOIN (" + r.sql + ") b" : "JOIN (" + r.sql + ") b ON " + String.join(" AND ", on));
        return new Rel(sql, vars, nullable);
    }

    private Rel leftJoin(Rel l, Rel r, Expr filter) {
        List<String> vars = new ArrayList<>(l.vars);
        r.vars.stream().filter(v -> !l.vars.contains(v)).forEach(vars::add);
        Set<String> nullable = new HashSet<>();
        List<String> on = new ArrayList<>();
        List<String> sel = new ArrayList<>();
        for (String v : vars) {
            String c = col(v);
            boolean inL = l.vars.contains(v);
            boolean inR = r.vars.contains(v);
            if (inL && inR) {
                boolean ln = l.nullable.contains(v);
                on.add(ln || r.nullable.contains(v) ? "(a." + c + " = b." + c + " OR a." + c + " IS NULL OR b." + c + " IS NULL)" : "a." + c + " = b." + c);
                sel.add((ln ? "COALESCE(a." + c + ", b." + c + ")" : "a." + c) + " AS " + c);
                if (ln) {
                    nullable.add(v);
                }
            } else if (inL) {
                sel.add("a." + c + " AS " + c);
                if (l.nullable.contains(v)) {
                    nullable.add(v);
                }
            } else {
                sel.add("b." + c + " AS " + c);
                nullable.add(v);
            }
        }
        String head = "SELECT " + (sel.isEmpty() ? "" : String.join(", ", sel)) + " FROM (" + l.sql + ") a ";
        if (filter == null) {
            return new Rel(head + "LEFT JOIN (" + r.sql + ") b ON " + (on.isEmpty() ? "TRUE" : String.join(" AND ", on)), vars, nullable);
        }
        // the OPTIONAL's filter sees the merged solution, so it is evaluated per left row, inside the right side
        Ctx ctx = new Ctx(v -> {
            String c = col(v);
            boolean inL = l.vars.contains(v);
            boolean inR = r.vars.contains(v);
            return inL && inR ? "COALESCE(a." + c + ", b." + c + ")" : inL ? "a." + c : inR ? "b." + c : null;
        });
        String cond = ctx.bool(filter);
        List<String> where = new ArrayList<>(on);
        where.add("(" + cond + ")");
        return new Rel(head + "LEFT JOIN LATERAL (SELECT b.* FROM (" + r.sql + ") b" + ctx.joins + " WHERE " + String.join(" AND ", where)
                + ") b ON TRUE", vars, nullable);
    }

    private Rel union(Rel l, Rel r) {
        List<String> vars = new ArrayList<>(l.vars);
        r.vars.stream().filter(v -> !l.vars.contains(v)).forEach(vars::add);
        Set<String> nullable = new HashSet<>();
        for (String v : vars) {
            if (!l.vars.contains(v) || !r.vars.contains(v) || l.nullable.contains(v) || r.nullable.contains(v)) {
                nullable.add(v);
            }
        }
        Function<Rel, String> side = x -> vars.stream().map(v -> (x.vars.contains(v) ? "u." + col(v) : "NULL::bigint") + " AS " + col(v))
                .collect(Collectors.joining(", "));
        return new Rel("SELECT " + side.apply(l) + " FROM (" + l.sql + ") u UNION ALL SELECT " + side.apply(r) + " FROM (" + r.sql + ") u",
                vars, nullable);
    }

    private Rel filter(Rel in, Expr condition) {
        Ctx ctx = new Ctx(v -> in.vars.contains(v) ? "f." + col(v) : null);
        String cond = ctx.bool(condition);
        return new Rel("SELECT f.* FROM (" + in.sql + ") f" + ctx.joins + " WHERE " + cond, in.vars, in.nullable, in.order, in.orderVars);
    }

    private Rel extend(Rel in, String var, Expr expr) {
        if (in.vars.contains(var)) {
            throw new GraphException(GraphException.Kind.INVALID, "BIND assigns ?" + var + ", which is already bound.");
        }
        Ctx ctx = new Ctx(v -> in.vars.contains(v) ? "e." + col(v) : null);
        TermSql t = ctx.term(expr);
        if (t.id == null) {
            throw unsupported("BIND of str() or lang() is not supported: it makes a term the store may not hold.");
        }
        List<String> vars = new ArrayList<>(in.vars);
        vars.add(var);
        Set<String> nullable = new HashSet<>(in.nullable);
        if (!(expr instanceof Expr.Const) && !(expr instanceof Expr.Var x && in.vars.contains(x.name()) && !in.nullable.contains(x.name()))) {
            nullable.add(var);
        }
        return new Rel("SELECT e.*, " + t.id + " AS " + col(var) + " FROM (" + in.sql + ") e" + ctx.joins, vars, nullable, in.order, in.orderVars);
    }

    private Rel values(QueryPlan.Values v) {
        if (v.rows().isEmpty()) {
            return empty(v.vars());
        }
        if (v.vars().isEmpty()) {
            return new Rel("SELECT FROM generate_series(1, " + v.rows().size() + ")", List.of(), Set.of());
        }
        Set<String> nullable = new HashSet<>();
        List<String> rows = new ArrayList<>();
        for (List<Term> row : v.rows()) {
            List<String> cells = new ArrayList<>();
            for (int k = 0; k < row.size(); k++) {
                Term t = row.get(k);
                if (t == null) {
                    nullable.add(v.vars().get(k));
                }
                cells.add(t == null ? "NULL::bigint" : ids.get(t) + "::bigint");
            }
            rows.add("(" + String.join(", ", cells) + ")");
        }
        return new Rel("SELECT * FROM (VALUES " + String.join(", ", rows) + ") AS t(" + v.vars().stream().map(this::col)
                .collect(Collectors.joining(", ")) + ")", v.vars(), nullable);
    }

    private Rel project(Rel in, List<String> vars) {
        List<String> sel = new ArrayList<>();
        Set<String> nullable = new HashSet<>();
        for (String v : new LinkedHashSet<>(vars)) {
            if (in.vars.contains(v)) {
                sel.add("p." + col(v) + " AS " + col(v));
                if (in.nullable.contains(v)) {
                    nullable.add(v);
                }
            } else {
                sel.add("NULL::bigint AS " + col(v));
                nullable.add(v);
            }
        }
        in.order.forEach(k -> sel.add("p." + k.col));
        return new Rel("SELECT " + String.join(", ", sel) + " FROM (" + in.sql + ") p", List.copyOf(new LinkedHashSet<>(vars)), nullable,
                in.order, in.orderVars);
    }

    private Rel distinct(Rel in) {
        if (!in.vars.containsAll(in.orderVars)) {
            throw unsupported("DISTINCT with ORDER BY on a variable that is not selected is not supported.");
        }
        if (in.vars.isEmpty() && in.order.isEmpty()) {
            return new Rel("SELECT FROM (" + in.sql + ") d LIMIT 1", in.vars, in.nullable);
        }
        return new Rel("SELECT DISTINCT * FROM (" + in.sql + ") d", in.vars, in.nullable, in.order, in.orderVars);
    }

    private Rel orderBy(Rel in, List<Expr> keys, List<Boolean> ascending) {
        Ctx ctx = new Ctx(v -> in.vars.contains(v) ? "o." + col(v) : null);
        List<String> sel = new ArrayList<>();
        List<Key> order = new ArrayList<>();
        Set<String> orderVars = new HashSet<>();
        for (int k = 0; k < keys.size(); k++) {
            vars(keys.get(k), orderVars);
            TermSql t = ctx.term(keys.get(k));
            boolean asc = ascending.get(k);
            String[] exprs = {
                "CASE WHEN " + t.kind + " IS NULL THEN 0 WHEN " + t.kind + " = 2 THEN 1 WHEN " + t.kind + " = 1 THEN 2 ELSE 3 END",
                "CASE WHEN " + isNum(t) + " THEN (CASE WHEN " + isDbl(t) + " THEN (" + valD(t) + ")::numeric ELSE " + valN(t) + " END) END",
                valT(t),
                t.lex, t.dt, t.lang};
            for (int x = 0; x < exprs.length; x++) {
                String c = next("o");
                sel.add(exprs[x] + " AS " + c);
                order.add(new Key(c, asc, x == 3 || x == 5));
            }
        }
        return new Rel("SELECT o.*, " + String.join(", ", sel) + " FROM (" + in.sql + ") o" + ctx.joins, in.vars, in.nullable, order, orderVars);
    }

    private static void vars(Expr e, Set<String> out) {
        switch (e) {
            case Expr.Var v -> out.add(v.name());
            case Expr.Call c -> c.args().forEach(a -> vars(a, out));
            default -> { }
        }
    }

    private Rel slice(Rel in, long offset, long limit) {
        String sql = "SELECT s.* FROM (" + in.sql + ") s" + (in.order.isEmpty() ? "" : " ORDER BY " + orderBy("s", in.order))
                + (offset > 0 ? " OFFSET " + offset : "") + (limit >= 0 ? " LIMIT " + limit : "");
        return new Rel(sql, in.vars, in.nullable, in.order, in.orderVars);
    }

    // ------------------------------------------------------------------------------------------------------------------------ constants

    /** Collects every constant of the plan (and the datatypes filters compare by) and resolves them by hash, in one round trip each. */
    private void resolve(Connection c, QueryPlan plan) throws SQLException {
        Set<Term> terms = new LinkedHashSet<>();
        Set<String> graphs = new LinkedHashSet<>();
        collect(plan, terms, graphs);
        for (String t : INTEGER_TYPES) {
            terms.add(new Term.Iri(XSD + t));
        }
        terms.addAll(List.of(STRING, LANG_STRING, DECIMAL, FLOAT, DOUBLE, BOOLEAN, DATE_TIME, TRUE, FALSE));
        for (Term t : List.copyOf(terms)) {
            if (t instanceof Term.Literal l) {
                terms.add(l.datatype());
            }
        }
        Map<String, Term> byHash = new HashMap<>();
        for (Term t : terms) {
            byHash.put(HexFormat.of().formatHex(TermIds.hash(t)), t);
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT encode(term_hash, 'hex'), term_id FROM rdf_terms "
                + "WHERE term_hash = ANY(SELECT decode(h, 'hex') FROM unnest(?::text[]) h)")) {
            ps.setArray(1, c.createArrayOf("text", byHash.keySet().toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.put(byHash.get(rs.getString(1)), rs.getLong(2));
                }
            }
        }
        long next = Long.MIN_VALUE + 1;            // MIN_VALUE itself has no SQL literal of type bigint
        for (Term t : terms) {
            if (!ids.containsKey(t)) {
                ids.put(t, next);
                synthetic.put(next, t);
                next++;
            }
        }
        if (!graphs.isEmpty()) {
            try (PreparedStatement ps = c.prepareStatement("SELECT iri, graph_id FROM rdf_graphs WHERE iri = ANY(?) AND dropped_at IS NULL")) {
                ps.setArray(1, c.createArrayOf("text", graphs.toArray()));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        graphIds.put(rs.getString(1), rs.getLong(2));
                    }
                }
            }
        }
    }

    private static void collect(QueryPlan p, Set<Term> terms, Set<String> graphs) {
        switch (p) {
            case QueryPlan.Pattern x -> {
                if (x.graph() instanceof Expr.Const g && !QueryPlan.DEFAULT_GRAPH.equals(g)) {
                    graphs.add(((Term.Iri) g.value()).value());
                }
                for (Expr e : List.of(x.subject(), x.predicate(), x.object())) {
                    collect(e, terms);
                }
            }
            case QueryPlan.PathPattern x -> {
                if (x.graph() instanceof Expr.Const g && !QueryPlan.DEFAULT_GRAPH.equals(g)) {
                    graphs.add(((Term.Iri) g.value()).value());
                }
                collect(x.subject(), terms);
                collect(x.object(), terms);
                PathSql.predicates(x.path(), terms);
            }
            case QueryPlan.Join j -> {
                collect(j.left(), terms, graphs);
                collect(j.right(), terms, graphs);
            }
            case QueryPlan.LeftJoin l -> {
                collect(l.left(), terms, graphs);
                collect(l.right(), terms, graphs);
                if (l.filter() != null) {
                    collect(l.filter(), terms);
                }
            }
            case QueryPlan.Union u -> {
                collect(u.left(), terms, graphs);
                collect(u.right(), terms, graphs);
            }
            case QueryPlan.Filter f -> {
                collect(f.condition(), terms);
                collect(f.input(), terms, graphs);
            }
            case QueryPlan.Extend e -> {
                collect(e.expr(), terms);
                collect(e.input(), terms, graphs);
            }
            case QueryPlan.Values v -> v.rows().forEach(r -> r.stream().filter(t -> t != null).forEach(terms::add));
            case QueryPlan.Project x -> collect(x.input(), terms, graphs);
            case QueryPlan.Distinct d -> collect(d.input(), terms, graphs);
            case QueryPlan.OrderBy o -> {
                o.keys().forEach(k -> collect(k, terms));
                collect(o.input(), terms, graphs);
            }
            case QueryPlan.Slice s -> collect(s.input(), terms, graphs);
            default -> { }
        }
    }

    private static void collect(Expr e, Set<Term> terms) {
        switch (e) {
            case Expr.Const c -> terms.add(c.value());
            case Expr.Call c -> c.args().forEach(a -> collect(a, terms));
            default -> { }
        }
    }

    private String synRow(long id, Term t) {
        TermSql s = constant(t);
        return "(" + id + "::bigint, " + s.kind + ", " + s.lex + ", " + s.dt + ", " + s.lang + ")";
    }

    private long id(Term t) {
        return ids.get(t);
    }

    private String dtIds(List<Term.Iri> types) {
        return types.stream().map(t -> Long.toString(id(t))).collect(Collectors.joining(", "));
    }

    // ---------------------------------------------------------------------------------------------------------------------- expressions

    /**
     * A term as SQL expressions: its id (null when the term is computed and may not be stored), kind (1 IRI, 2 blank, 3 literal), lexical
     * form, datatype id and language tag. A null kind at run time is an error (an unbound variable, a function of the wrong kind of term).
     */
    private record TermSql(String id, String kind, String lex, String dt, String lang) {
    }

    private static final TermSql ERROR = new TermSql("NULL::bigint", "NULL::smallint", "NULL::text", "NULL::bigint", "NULL::text");

    private TermSql constant(Term t) {
        return switch (t) {
            case Term.Iri i -> new TermSql(Long.toString(id(t)), "1::smallint", quote(i.value()) + "::text", "NULL::bigint", "NULL::text");
            case Term.BlankNode b -> new TermSql(Long.toString(id(t)), "2::smallint", quote(b.label()) + "::text", "NULL::bigint", "NULL::text");
            case Term.Literal l -> new TermSql(Long.toString(id(t)), "3::smallint", quote(l.lexical()) + "::text", id(l.datatype()) + "::bigint",
                    l.lang() == null ? "NULL::text" : quote(l.lang()) + "::text");
            case Term.QuotedTriple q -> throw unsupported("Quoted triples (RDF-star) are not supported.");
        };
    }

    private String isNum(TermSql x) {
        List<Term.Iri> ints = INTEGER_TYPES.stream().map(n -> new Term.Iri(XSD + n)).toList();
        return "(" + x.dt + " IN (" + dtIds(ints) + ") AND " + x.lex + " ~ " + INT_RE + " OR " + x.dt + " = " + id(DECIMAL) + " AND " + x.lex
                + " ~ " + DEC_RE + " OR " + x.dt + " IN (" + id(FLOAT) + ", " + id(DOUBLE) + ") AND " + x.lex + " ~ " + DBL_RE + ")";
    }

    private String isDbl(TermSql x) {
        return x.dt + " IN (" + id(FLOAT) + ", " + id(DOUBLE) + ")";
    }

    /**
     * A number's value as a double; a float is read at its own precision, so it compares as Jena and XSD compare it. Every cast is guarded
     * by its own operand's check, so a constant that is not a number is never cast (PostgreSQL may evaluate a constant arm early), and is a
     * non-throwing cast: a form that matches but is out of range is NULL (an error), never a failed query.
     */
    private String valD(TermSql x) {
        return "CASE WHEN " + x.dt + " = " + id(FLOAT) + " AND " + x.lex + " ~ " + DBL_RE + " THEN suci_try_float4(" + x.lex + ")::float8 WHEN "
                + isNum(x) + " THEN suci_try_float8(" + x.lex + ") END";
    }

    /** An integer's or decimal's exact value. */
    private String valN(TermSql x) {
        List<Term.Iri> ints = INTEGER_TYPES.stream().map(n -> new Term.Iri(XSD + n)).toList();
        return "CASE WHEN " + x.dt + " IN (" + dtIds(ints) + ") AND " + x.lex + " ~ " + INT_RE + " OR " + x.dt + " = " + id(DECIMAL) + " AND " + x.lex
                + " ~ " + DEC_RE + " THEN suci_try_numeric(" + x.lex + ") END";
    }

    /** A date-time's value, or NULL when its lexical form is not a date-time (an ill-typed literal, compared only as a term). */
    private String valT(TermSql x) {
        return "CASE WHEN " + x.dt + " = " + id(DATE_TIME) + " AND " + x.lex + " ~ " + DT_RE + " THEN suci_try_timestamptz(" + x.lex + ") END";
    }

    private String isStr(TermSql x) {
        return "(" + x.kind + " = 3 AND " + x.dt + " = " + id(STRING) + ")";
    }

    private String isLang(TermSql x) {
        return "(" + x.kind + " = 3 AND " + x.dt + " = " + id(LANG_STRING) + ")";
    }

    private String isBool(TermSql x) {
        return "(" + x.dt + " = " + id(BOOLEAN) + " AND " + x.lex + " ~ " + BOOL_RE + ")";
    }

    private String valB(TermSql x) {
        return "(" + x.lex + " IN ('true', '1'))";
    }

    private String isDateTime(TermSql x) {
        return "((" + valT(x) + ") IS NOT NULL)";
    }

    /** A datatype the comparison operators know; two literals of other datatypes that are not the same term cannot be compared. */
    private String known(TermSql x) {
        List<Term.Iri> all = new ArrayList<>(INTEGER_TYPES.stream().map(n -> new Term.Iri(XSD + n)).toList());
        all.addAll(List.of(DECIMAL, FLOAT, DOUBLE, STRING, LANG_STRING, BOOLEAN, DATE_TIME));
        return x.dt + " IN (" + dtIds(all) + ")";
    }

    private String same(TermSql a, TermSql b) {
        if (a.id != null && b.id != null) {
            return a.id + " = " + b.id;
        }
        return "(" + a.kind + " = " + b.kind + " AND " + a.lex + " = " + b.lex + " AND " + a.dt + " IS NOT DISTINCT FROM " + b.dt + " AND "
                + a.lang + " IS NOT DISTINCT FROM " + b.lang + ")";
    }

    private String numCmp(String op, TermSql a, TermSql b) {
        return "CASE WHEN " + isDbl(a) + " OR " + isDbl(b) + " THEN (" + valD(a) + ") " + op + " (" + valD(b) + ") ELSE (" + valN(a) + ") "
                + op + " (" + valN(b) + ") END";
    }

    /** SPARQL {@code =}: by value for numbers, strings, booleans and date-times; by term otherwise; an error (NULL) where SPARQL has one. */
    private String eq(TermSql a, TermSql b) {
        return "CASE WHEN " + a.kind + " IS NULL OR " + b.kind + " IS NULL THEN NULL"
                + " WHEN " + isNum(a) + " AND " + isNum(b) + " THEN " + numCmp("=", a, b)
                + " WHEN " + isStr(a) + " AND " + isStr(b) + " THEN " + a.lex + " = " + b.lex
                + " WHEN " + isLang(a) + " AND " + isLang(b) + " THEN " + a.lex + " = " + b.lex + " AND " + a.lang + " = " + b.lang
                + " WHEN " + isBool(a) + " AND " + isBool(b) + " THEN " + valB(a) + " = " + valB(b)
                + " WHEN " + isDateTime(a) + " AND " + isDateTime(b) + " THEN (" + valT(a) + ") = (" + valT(b) + ")"
                + " WHEN " + same(a, b) + " THEN TRUE"
                + " WHEN " + a.kind + " = 3 AND " + b.kind + " = 3 AND NOT (" + known(a) + " AND " + known(b) + ") THEN NULL"
                + " ELSE FALSE END";
    }

    /** SPARQL {@code <} and friends: numbers, strings (code-point order), booleans and date-times; anything else is an error. */
    private String ord(String op, TermSql a, TermSql b) {
        return "CASE WHEN " + a.kind + " IS NULL OR " + b.kind + " IS NULL THEN NULL"
                + " WHEN " + isNum(a) + " AND " + isNum(b) + " THEN " + numCmp(op, a, b)
                + " WHEN " + isStr(a) + " AND " + isStr(b) + " THEN " + a.lex + " COLLATE \"C\" " + op + " " + b.lex
                + " WHEN " + isBool(a) + " AND " + isBool(b) + " THEN " + valB(a) + " " + op + " " + valB(b)
                + " WHEN " + isDateTime(a) + " AND " + isDateTime(b) + " THEN (" + valT(a) + ") " + op + " (" + valT(b) + ")"
                + " END";
    }

    /** The effective boolean value of a term (SPARQL 17.2.2); an error (NULL) for a term that has none. */
    private String ebv(TermSql x) {
        return "CASE WHEN " + x.kind + " IS NULL THEN NULL"
                + " WHEN " + isBool(x) + " THEN " + valB(x)
                + " WHEN " + isNum(x) + " THEN (CASE WHEN " + isDbl(x) + " THEN (" + valD(x) + ") NOT IN (0::float8, 'NaN'::float8) ELSE ("
                + valN(x) + ") <> 0 END)"
                + " WHEN " + isStr(x) + " THEN length(" + x.lex + ") > 0"
                + " END";
    }

    /** The SQL of one expression context: the column of each variable, and the dictionary joins its term values need. */
    private final class Ctx {
        private final Function<String, String> column;
        private final StringBuilder joins = new StringBuilder();
        private final Map<String, TermSql> looked = new HashMap<>();

        Ctx(Function<String, String> column) {
            this.column = column;
        }

        private TermSql var(String v) {
            String c = column.apply(v);
            if (c == null) {
                return ERROR;
            }
            return looked.computeIfAbsent(c, k -> {
                String t = next("t");
                joins.append(" LEFT JOIN rdf_terms ").append(t).append(" ON ").append(t).append(".term_id = ").append(c);
                String y = next("y");
                joins.append(" LEFT JOIN syn ").append(y).append(" ON ").append(y).append(".term_id = ").append(c);
                return new TermSql(c, "COALESCE(" + t + ".kind, " + y + ".kind)", "COALESCE(" + t + ".lexical, " + y + ".lexical)",
                        "COALESCE(" + t + ".datatype_id, " + y + ".datatype_id)", "COALESCE(" + t + ".lang, " + y + ".lang)");
            });
        }

        /** The IRI text of a datatype id. */
        private String dtLex(String dt) {
            String stored = "(SELECT d.lexical FROM rdf_terms d WHERE d.term_id = " + dt + ")";
            return "COALESCE(" + stored + ", (SELECT d.lexical FROM syn d WHERE d.term_id = " + dt + "))";
        }

        TermSql term(Expr e) {
            return switch (e) {
                case Expr.Var v -> var(v.name());
                case Expr.Const c -> constant(c.value());
                case Expr.Call c when c.function().equals("str") -> {
                    TermSql x = term(c.args().getFirst());
                    String ok = x.kind + " IN (1, 3)";
                    yield new TermSql(null, "CASE WHEN " + ok + " THEN 3::smallint END", "CASE WHEN " + ok + " THEN " + x.lex + " END",
                            "CASE WHEN " + ok + " THEN " + id(STRING) + "::bigint END", "NULL::text");
                }
                case Expr.Call c when c.function().equals("lang") -> {
                    TermSql x = term(c.args().getFirst());
                    String ok = x.kind + " = 3";
                    yield new TermSql(null, "CASE WHEN " + ok + " THEN 3::smallint END", "CASE WHEN " + ok + " THEN COALESCE(" + x.lang + ", '') END",
                            "CASE WHEN " + ok + " THEN " + id(STRING) + "::bigint END", "NULL::text");
                }
                case Expr.Call c when c.function().equals("datatype") -> {
                    TermSql x = term(c.args().getFirst());
                    String ok = x.kind + " = 3";
                    yield new TermSql("CASE WHEN " + ok + " THEN " + x.dt + " END", "CASE WHEN " + ok + " THEN 1::smallint END",
                            "CASE WHEN " + ok + " THEN " + dtLex(x.dt) + " END", "NULL::bigint", "NULL::text");
                }
                default -> {
                    String b = bool(e);
                    yield new TermSql("CASE WHEN " + b + " THEN " + id(TRUE) + "::bigint WHEN NOT (" + b + ") THEN " + id(FALSE) + "::bigint END",
                            "CASE WHEN (" + b + ") IS NULL THEN NULL ELSE 3::smallint END",
                            "CASE WHEN " + b + " THEN 'true' WHEN NOT (" + b + ") THEN 'false' END",
                            "CASE WHEN (" + b + ") IS NULL THEN NULL ELSE " + id(BOOLEAN) + "::bigint END", "NULL::text");
                }
            };
        }

        /** An expression as an SQL condition: TRUE, FALSE or NULL (a SPARQL error, which a filter treats as false). */
        String bool(Expr e) {
            if (!(e instanceof Expr.Call c)) {
                return ebv(term(e));
            }
            List<Expr> a = c.args();
            return switch (c.function()) {
                case "&&" -> "(" + bool(a.get(0)) + " AND " + bool(a.get(1)) + ")";
                case "||" -> "(" + bool(a.get(0)) + " OR " + bool(a.get(1)) + ")";
                case "!" -> "(NOT " + bool(a.get(0)) + ")";
                case "bound" -> {
                    String col = column.apply(((Expr.Var) a.getFirst()).name());
                    yield col == null ? "FALSE" : "(" + col + " IS NOT NULL)";
                }
                case "isIRI", "isURI" -> "(" + term(a.getFirst()).kind + " = 1)";
                case "isBlank" -> "(" + term(a.getFirst()).kind + " = 2)";
                case "isLiteral" -> "(" + term(a.getFirst()).kind + " = 3)";
                case "sameTerm" -> {
                    TermSql x = term(a.get(0));
                    TermSql y = term(a.get(1));
                    yield "CASE WHEN " + x.kind + " IS NULL OR " + y.kind + " IS NULL THEN NULL ELSE " + same(x, y) + " END";
                }
                case "=", "!=" -> {
                    String fast = byId(a.get(0), a.get(1), c.function().equals("="));
                    if (fast != null) {
                        yield fast;
                    }
                    String eq = eq(term(a.get(0)), term(a.get(1)));
                    yield c.function().equals("=") ? "(" + eq + ")" : "(NOT (" + eq + "))";
                }
                case "<", ">", "<=", ">=" -> "(" + ord(c.function(), term(a.get(0)), term(a.get(1))) + ")";
                case "IN", "NOT IN" -> {
                    boolean in = c.function().equals("IN");
                    if (a.size() == 1) {
                        yield in ? "FALSE" : "TRUE";
                    }
                    List<String> parts = new ArrayList<>();
                    for (Expr x : a.subList(1, a.size())) {
                        String fast = byId(a.getFirst(), x, in);
                        parts.add(fast != null ? fast : in ? "(" + eq(term(a.getFirst()), term(x)) + ")" : "(NOT (" + eq(term(a.getFirst()), term(x)) + "))");
                    }
                    yield "(" + String.join(in ? " OR " : " AND ", parts) + ")";
                }
                default -> ebv(term(e));
            };
        }

        /**
         * {@code ?x = <iri>} needs no term values: an IRI or blank node equals only itself, and is never an error against any term, so the
         * ids decide (an unbound variable gives NULL, the error).
         */
        private String byId(Expr x, Expr y, boolean equal) {
            Expr v = x instanceof Expr.Var ? x : y instanceof Expr.Var ? y : null;
            Expr k = v == x ? y : x;
            if (v == null || !(k instanceof Expr.Const c) || c.value() instanceof Term.Literal) {
                return null;
            }
            String col = column.apply(((Expr.Var) v).name());
            if (col == null) {
                return "NULL::boolean";
            }
            return "(" + col + (equal ? " = " : " <> ") + id(c.value()) + ")";
        }
    }
}
