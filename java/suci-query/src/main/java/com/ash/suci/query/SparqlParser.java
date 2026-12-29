// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.query.Query;
import org.apache.jena.query.QueryException;
import org.apache.jena.query.QueryFactory;
import org.apache.jena.query.SortCondition;
import org.apache.jena.query.Syntax;
import org.apache.jena.sparql.algebra.Algebra;
import org.apache.jena.sparql.algebra.Op;
import org.apache.jena.sparql.algebra.op.OpBGP;
import org.apache.jena.sparql.algebra.op.OpDistinct;
import org.apache.jena.sparql.algebra.op.OpExtend;
import org.apache.jena.sparql.algebra.op.OpFilter;
import org.apache.jena.sparql.algebra.op.OpGraph;
import org.apache.jena.sparql.algebra.op.OpGroup;
import org.apache.jena.sparql.algebra.op.OpJoin;
import org.apache.jena.sparql.algebra.op.OpLeftJoin;
import org.apache.jena.sparql.algebra.op.OpMinus;
import org.apache.jena.sparql.algebra.op.OpOrder;
import org.apache.jena.sparql.algebra.op.OpPath;
import org.apache.jena.sparql.algebra.op.OpProject;
import org.apache.jena.sparql.algebra.op.OpSequence;
import org.apache.jena.sparql.algebra.op.OpSlice;
import org.apache.jena.sparql.algebra.op.OpTable;
import org.apache.jena.sparql.algebra.op.OpTriple;
import org.apache.jena.sparql.algebra.op.OpUnion;
import org.apache.jena.sparql.core.BasicPattern;
import org.apache.jena.sparql.core.Var;
import org.apache.jena.sparql.engine.binding.Binding;
import org.apache.jena.sparql.expr.E_Bound;
import org.apache.jena.sparql.expr.E_Datatype;
import org.apache.jena.sparql.expr.E_Equals;
import org.apache.jena.sparql.expr.E_Exists;
import org.apache.jena.sparql.expr.E_GreaterThan;
import org.apache.jena.sparql.expr.E_GreaterThanOrEqual;
import org.apache.jena.sparql.expr.E_IsBlank;
import org.apache.jena.sparql.expr.E_IsIRI;
import org.apache.jena.sparql.expr.E_IsLiteral;
import org.apache.jena.sparql.expr.E_Lang;
import org.apache.jena.sparql.expr.E_LessThan;
import org.apache.jena.sparql.expr.E_LessThanOrEqual;
import org.apache.jena.sparql.expr.E_LogicalAnd;
import org.apache.jena.sparql.expr.E_LogicalNot;
import org.apache.jena.sparql.expr.E_LogicalOr;
import org.apache.jena.sparql.expr.E_NotEquals;
import org.apache.jena.sparql.expr.E_NotExists;
import org.apache.jena.sparql.expr.E_NotOneOf;
import org.apache.jena.sparql.expr.E_OneOf;
import org.apache.jena.sparql.expr.E_SameTerm;
import org.apache.jena.sparql.expr.E_Str;
import org.apache.jena.sparql.expr.ExprAggregator;
import org.apache.jena.sparql.expr.ExprFunction;
import org.apache.jena.sparql.expr.ExprList;
import org.apache.jena.sparql.expr.ExprVar;
import org.apache.jena.sparql.expr.NodeValue;
import org.apache.jena.sparql.expr.aggregate.Aggregator;
import org.apache.jena.sparql.path.P_Alt;
import org.apache.jena.sparql.path.P_Inverse;
import org.apache.jena.sparql.path.P_Link;
import org.apache.jena.sparql.path.P_NegPropSet;
import org.apache.jena.sparql.path.P_OneOrMore1;
import org.apache.jena.sparql.path.P_OneOrMoreN;
import org.apache.jena.sparql.path.P_ReverseLink;
import org.apache.jena.sparql.path.P_Seq;
import org.apache.jena.sparql.path.P_ZeroOrMore1;
import org.apache.jena.sparql.path.P_ZeroOrMoreN;
import org.apache.jena.sparql.path.P_ZeroOrOne;
import org.apache.jena.sparql.path.Path;

/**
 * SPARQL text to Sūci's algebra ({@link QueryPlan}), once, centrally: Jena ARQ parses the text and compiles its algebra, and this class
 * translates that algebra node by node. Every pattern gets a graph: the one its {@code GRAPH} clause names, or
 * {@link QueryPlan#DEFAULT_GRAPH} (the union of the scope) outside one.
 *
 * <p>The translation keeps operators a given provider may not run (MINUS, GROUP BY, EXISTS, property paths) so the provider can refuse them
 * by name; what the algebra itself cannot express (SERVICE, CONSTRUCT, DESCRIBE, sub-queries named by graph sets, ...) is refused here.
 */
public final class SparqlParser {

    /** What kind of answer the query asks for. */
    public enum Form { SELECT, ASK }

    /**
     * A parsed query: its form and plan; for SELECT, the root is a Project (under any DISTINCT, ORDER BY or LIMIT) naming the answer's
     * variables. {@code focus}: the Shelf its FROM or FROM NAMED names ({@code urn:focus:<shelfId>}, Sprint 13), or null; the caller resolves it
     * to a Shelf selector that narrows the reader's scope, as FROM never widens it.
     */
    public record Parsed(Form form, QueryPlan plan, String focus) {
        public Parsed(Form form, QueryPlan plan) {
            this(form, plan, null);
        }
    }

    /** A Shelf's name in a dataset clause. */
    private static final java.util.regex.Pattern FOCUS = java.util.regex.Pattern.compile("urn:focus:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private SparqlParser() {
    }

    /** Parses SPARQL 1.1 query text (SELECT or ASK). Malformed text and other query forms are refused with {@link GraphException.Kind#INVALID}. */
    public static Parsed parse(String sparql) {
        Query q;
        try {
            q = QueryFactory.create(sparql, Syntax.syntaxSPARQL_11);
        } catch (QueryException e) {
            throw new GraphException(GraphException.Kind.INVALID, "The SPARQL query could not be parsed: " + firstLine(e.getMessage()), e);
        }
        if (!q.isSelectType() && !q.isAskType()) {
            throw new GraphException(GraphException.Kind.UNSUPPORTED, "Only SELECT and ASK queries are supported.");
        }
        String focus = focus(q);
        Op op = Algebra.compile(q);
        QueryPlan plan = new SparqlParser().op(op, QueryPlan.DEFAULT_GRAPH);
        if (q.isSelectType() && !hasProject(plan)) {
            plan = new QueryPlan.Project(plan, q.getProjectVars().stream().map(v -> var(v.getVarName())).toList());
        }
        return new Parsed(q.isAskType() ? Form.ASK : Form.SELECT, plan, focus);
    }

    /**
     * The one Shelf a dataset clause may name: every FROM and FROM NAMED must be the same {@code urn:focus:<shelfId>}. Any other graph is
     * refused, as before Sprint 13: the scope decides the graphs, and a Shelf only narrows it.
     */
    private static String focus(Query q) {
        if (!q.hasDatasetDescription()) {
            return null;
        }
        java.util.Set<String> named = new java.util.TreeSet<>();
        // a Shelf id is a UUID, the same in either case
        q.getGraphURIs().forEach(g -> named.add(FOCUS.matcher(g).matches() ? g.toLowerCase(java.util.Locale.ROOT) : g));
        q.getNamedGraphURIs().forEach(g -> named.add(FOCUS.matcher(g).matches() ? g.toLowerCase(java.util.Locale.ROOT) : g));
        if (named.size() != 1 || !FOCUS.matcher(named.iterator().next()).matches()) {
            throw new GraphException(GraphException.Kind.UNSUPPORTED,
                    "FROM and FROM NAMED may name one shelf only, as urn:focus:<shelfId>: the scope decides the graphs.");
        }
        return named.iterator().next();
    }

    /**
     * Sūci's name for a SPARQL variable. Plain names stay as they are; names Jena makes up (blank nodes in patterns, renamed sub-query
     * variables) or with letters outside ASCII are hex-encoded behind {@code _x}, so two different names never meet.
     */
    public static String var(String jenaName) {
        if (jenaName.matches("[A-Za-z][A-Za-z0-9_]*")) {
            return jenaName;
        }
        return "_x" + HexFormat.of().formatHex(jenaName.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean hasProject(QueryPlan p) {
        return switch (p) {
            case QueryPlan.Project x -> true;
            case QueryPlan.Distinct d -> hasProject(d.input());
            case QueryPlan.Slice s -> hasProject(s.input());
            case QueryPlan.OrderBy o -> hasProject(o.input());
            default -> false;
        };
    }

    private QueryPlan op(Op op, Expr graph) {
        return switch (op) {
            case OpBGP b -> bgp(b.getPattern(), graph);
            case OpTriple t -> pattern(t.getTriple(), graph);
            case OpJoin j -> new QueryPlan.Join(op(j.getLeft(), graph), op(j.getRight(), graph));
            case OpLeftJoin l -> new QueryPlan.LeftJoin(op(l.getLeft(), graph), op(l.getRight(), graph),
                    l.getExprs() == null || l.getExprs().isEmpty() ? null : and(l.getExprs(), graph));
            case OpUnion u -> new QueryPlan.Union(op(u.getLeft(), graph), op(u.getRight(), graph));
            // a group holding triples and property paths compiles to a sequence: a join of its parts, left to right
            case OpSequence s -> {
                QueryPlan out = null;
                for (Op e : s.getElements()) {
                    QueryPlan p = op(e, graph);
                    out = out == null ? p : new QueryPlan.Join(out, p);
                }
                yield out == null ? new QueryPlan.Values(List.of(), List.of(List.of())) : out;
            }
            case OpMinus m -> new QueryPlan.Minus(op(m.getLeft(), graph), op(m.getRight(), graph));
            case OpFilter f -> new QueryPlan.Filter(and(f.getExprs(), graph), op(f.getSubOp(), graph));
            case OpGraph g -> op(g.getSubOp(), position(g.getNode()));
            case OpExtend e -> {
                QueryPlan in = op(e.getSubOp(), graph);
                for (Var v : e.getVarExprList().getVars()) {
                    in = new QueryPlan.Extend(in, var(v.getVarName()), expr(e.getVarExprList().getExpr(v), graph));
                }
                yield in;
            }
            case OpTable t -> table(t);
            case OpProject p -> new QueryPlan.Project(op(p.getSubOp(), graph), p.getVars().stream().map(v -> var(v.getVarName())).toList());
            case OpDistinct d -> new QueryPlan.Distinct(op(d.getSubOp(), graph));
            case OpOrder o -> order(o, graph);
            case OpSlice s -> new QueryPlan.Slice(op(s.getSubOp(), graph), s.getStart() == Query.NOLIMIT ? 0 : s.getStart(),
                    s.getLength() == Query.NOLIMIT ? -1 : s.getLength());
            case OpPath p -> new QueryPlan.PathPattern(graph, position(p.getTriplePath().getSubject()), path(p.getTriplePath().getPath()),
                    position(p.getTriplePath().getObject()));
            case OpGroup g -> group(g, graph);
            default -> throw new GraphException(GraphException.Kind.UNSUPPORTED, "The SPARQL operator " + op.getName() + " is not supported.");
        };
    }

    private QueryPlan bgp(BasicPattern bp, Expr graph) {
        if (bp.isEmpty()) {
            return new QueryPlan.Values(List.of(), List.of(List.of()));
        }
        QueryPlan out = null;
        for (Triple t : bp.getList()) {
            QueryPlan p = pattern(t, graph);
            out = out == null ? p : new QueryPlan.Join(out, p);
        }
        return out;
    }

    private QueryPlan pattern(Triple t, Expr graph) {
        return new QueryPlan.Pattern(graph, position(t.getSubject()), position(t.getPredicate()), position(t.getObject()));
    }

    private static Expr position(Node n) {
        if (n.isVariable()) {
            return new Expr.Var(var(Var.alloc(n).getVarName()));
        }
        return new Expr.Const(JenaTerms.term(n));
    }

    private QueryPlan table(OpTable t) {
        if (t.isJoinIdentity()) {
            return new QueryPlan.Values(List.of(), List.of(List.of()));
        }
        List<Var> vars = t.getTable().getVars();
        List<List<Term>> rows = new ArrayList<>();
        for (Iterator<Binding> it = t.getTable().rows(); it.hasNext(); ) {
            Binding b = it.next();
            List<Term> row = new ArrayList<>();
            for (Var v : vars) {
                Node n = b.get(v);
                row.add(n == null ? null : JenaTerms.term(n));
            }
            rows.add(row);
        }
        return new QueryPlan.Values(vars.stream().map(v -> var(v.getVarName())).toList(), rows);
    }

    private QueryPlan order(OpOrder o, Expr graph) {
        List<Expr> keys = new ArrayList<>();
        List<Boolean> asc = new ArrayList<>();
        for (SortCondition c : o.getConditions()) {
            keys.add(expr(c.getExpression(), graph));
            asc.add(c.getDirection() != Query.ORDER_DESCENDING);
        }
        return new QueryPlan.OrderBy(op(o.getSubOp(), graph), keys, asc);
    }

    private QueryPlan group(OpGroup g, Expr graph) {
        List<Expr> keys = new ArrayList<>();
        for (Var v : g.getGroupVars().getVars()) {
            keys.add(g.getGroupVars().getExpr(v) == null ? new Expr.Var(var(v.getVarName())) : expr(g.getGroupVars().getExpr(v), graph));
        }
        Map<String, Expr> aggs = new LinkedHashMap<>();
        for (ExprAggregator a : g.getAggregators()) {
            Aggregator agg = a.getAggregator();
            List<Expr> args = agg.getExprList() == null ? List.of() : agg.getExprList().getList().stream().map(x -> expr(x, graph)).toList();
            aggs.put(var(a.getVar().getVarName()), new Expr.Call(agg.getName().toUpperCase(java.util.Locale.ROOT), args));
        }
        return new QueryPlan.Group(op(g.getSubOp(), graph), keys, aggs);
    }

    private Expr and(ExprList list, Expr graph) {
        Expr out = null;
        for (org.apache.jena.sparql.expr.Expr e : list.getList()) {
            Expr x = expr(e, graph);
            out = out == null ? x : new Expr.Call("&&", List.of(out, x));
        }
        return out;
    }

    private Expr expr(org.apache.jena.sparql.expr.Expr e, Expr graph) {
        if (e instanceof ExprVar v) {
            return new Expr.Var(var(v.getVarName()));
        }
        if (e instanceof NodeValue nv) {
            return new Expr.Const(JenaTerms.term(nv.asNode()));
        }
        if (e instanceof E_Exists x) {
            return new Expr.Exists(op(x.getGraphPattern(), graph), false);
        }
        if (e instanceof E_NotExists x) {
            return new Expr.Exists(op(x.getGraphPattern(), graph), true);
        }
        if (e instanceof E_OneOf o) {
            return new Expr.Call("IN", oneOf(expr(o.getLHS(), graph), o.getRHS(), graph));
        }
        if (e instanceof E_NotOneOf o) {
            return new Expr.Call("NOT IN", oneOf(expr(o.getLHS(), graph), o.getRHS(), graph));
        }
        if (e instanceof ExprFunction f) {
            List<Expr> args = f.getArgs().stream().map(a -> expr(a, graph)).toList();
            return new Expr.Call(name(f), args);
        }
        throw new GraphException(GraphException.Kind.UNSUPPORTED, "The SPARQL expression " + e + " is not supported.");
    }

    private List<Expr> oneOf(Expr lhs, ExprList rhs, Expr graph) {
        List<Expr> out = new ArrayList<>();
        out.add(lhs);
        for (org.apache.jena.sparql.expr.Expr x : rhs.getList()) {
            out.add(expr(x, graph));
        }
        return out;
    }

    /** The SPARQL 1.1 name of a function or operator; an extension function keeps its IRI. */
    private static String name(ExprFunction f) {
        return switch (f) {
            case E_Equals x -> "=";
            case E_NotEquals x -> "!=";
            case E_LessThan x -> "<";
            case E_LessThanOrEqual x -> "<=";
            case E_GreaterThan x -> ">";
            case E_GreaterThanOrEqual x -> ">=";
            case E_LogicalAnd x -> "&&";
            case E_LogicalOr x -> "||";
            case E_LogicalNot x -> "!";
            case E_Bound x -> "bound";
            case E_SameTerm x -> "sameTerm";
            case E_IsIRI x -> "isIRI";
            case E_IsBlank x -> "isBlank";
            case E_IsLiteral x -> "isLiteral";
            case E_Str x -> "str";
            case E_Lang x -> "lang";
            case E_Datatype x -> "datatype";
            default -> f.getFunctionIRI() != null ? f.getFunctionIRI() : f.getFunctionSymbol().getSymbol();
        };
    }

    private static QueryPlan.Path path(Path p) {
        return switch (p) {
            case P_Link l -> new QueryPlan.Path.Link(new Term.Iri(l.getNode().getURI()));
            case P_ReverseLink l -> new QueryPlan.Path.Inverse(new QueryPlan.Path.Link(new Term.Iri(l.getNode().getURI())));
            case P_Inverse i -> new QueryPlan.Path.Inverse(path(i.getSubPath()));
            case P_Seq s -> new QueryPlan.Path.Sequence(path(s.getLeft()), path(s.getRight()));
            case P_Alt a -> new QueryPlan.Path.Alternative(path(a.getLeft()), path(a.getRight()));
            case P_ZeroOrMore1 z -> new QueryPlan.Path.Repeat(path(z.getSubPath()), 0, -1);
            case P_ZeroOrMoreN z -> new QueryPlan.Path.Repeat(path(z.getSubPath()), 0, -1);
            case P_OneOrMore1 o -> new QueryPlan.Path.Repeat(path(o.getSubPath()), 1, -1);
            case P_OneOrMoreN o -> new QueryPlan.Path.Repeat(path(o.getSubPath()), 1, -1);
            case P_ZeroOrOne z -> new QueryPlan.Path.Repeat(path(z.getSubPath()), 0, 1);
            case P_NegPropSet n -> new QueryPlan.Path.NegatedSet(
                    n.getFwdNodes().stream().map(x -> new Term.Iri(x.getURI())).toList(),
                    n.getBwdNodes().stream().map(x -> new Term.Iri(x.getURI())).toList());
            default -> throw new GraphException(GraphException.Kind.UNSUPPORTED, "The property path " + p + " is not supported.");
        };
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "syntax error";
        }
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }
}
