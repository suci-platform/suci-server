// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.kit;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.query.JenaTerms;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.query.Query;
import org.apache.jena.query.SortCondition;
import org.apache.jena.sparql.algebra.Algebra;
import org.apache.jena.sparql.algebra.Op;
import org.apache.jena.sparql.algebra.op.OpBGP;
import org.apache.jena.sparql.algebra.op.OpDistinct;
import org.apache.jena.sparql.algebra.op.OpExtend;
import org.apache.jena.sparql.algebra.op.OpFilter;
import org.apache.jena.sparql.algebra.op.OpGraph;
import org.apache.jena.sparql.algebra.op.OpJoin;
import org.apache.jena.sparql.algebra.op.OpLeftJoin;
import org.apache.jena.sparql.algebra.op.OpMinus;
import org.apache.jena.sparql.algebra.op.OpOrder;
import org.apache.jena.sparql.algebra.op.OpPath;
import org.apache.jena.sparql.algebra.op.OpProject;
import org.apache.jena.sparql.algebra.op.OpSlice;
import org.apache.jena.sparql.algebra.op.OpTable;
import org.apache.jena.sparql.algebra.op.OpUnion;
import org.apache.jena.sparql.algebra.table.TableN;
import org.apache.jena.sparql.core.BasicPattern;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.TriplePath;
import org.apache.jena.sparql.core.Var;
import org.apache.jena.sparql.engine.QueryIterator;
import org.apache.jena.sparql.engine.binding.Binding;
import org.apache.jena.sparql.engine.binding.BindingBuilder;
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
import org.apache.jena.sparql.expr.ExprList;
import org.apache.jena.sparql.expr.ExprVar;
import org.apache.jena.sparql.expr.NodeValue;
import org.apache.jena.sparql.path.P_Alt;
import org.apache.jena.sparql.path.P_Inverse;
import org.apache.jena.sparql.path.P_Link;
import org.apache.jena.sparql.path.P_OneOrMore1;
import org.apache.jena.sparql.path.P_Seq;
import org.apache.jena.sparql.path.P_ZeroOrMore1;
import org.apache.jena.sparql.path.P_ZeroOrOne;
import org.apache.jena.sparql.path.Path;

/**
 * A reference graph provider for the conformance kit: it runs a plan on Jena in memory over <b>every</b> graph it holds,
 * applying no scope at all, so whatever keeps a hidden graph out of its answers must be in the plan. It is how a rewritten plan
 * ({@code ScopeRewriter}) is shown to be scoped: run here unscoped, it must answer what the oracle answers over the scope's graphs alone.
 *
 * <p>The default graph of the dataset is the union of every graph, so a pattern the rewriter left on the default graph would read hidden
 * graphs and fail the comparison.
 */
public final class JenaReferenceProvider {

    private final DatasetGraph dsg = DatasetGraphFactory.create();

    public JenaReferenceProvider(Collection<Quad> quads) {
        for (Quad q : quads) {
            Node g = JenaTerms.node(q.graph());
            Node s = JenaTerms.node(q.subject());
            Node p = JenaTerms.node(q.predicate());
            Node o = JenaTerms.node(q.object());
            dsg.add(g, s, p, o);
            dsg.getDefaultGraph().add(Triple.create(s, p, o));
        }
    }

    /** The solutions of a plan, each as variable to term (sorted by variable), in the order the plan gives them. */
    public List<Map<String, Term>> select(QueryPlan plan) {
        List<Map<String, Term>> out = new ArrayList<>();
        QueryIterator it = Algebra.exec(op(plan), dsg);
        try {
            while (it.hasNext()) {
                Binding b = it.next();
                Map<String, Term> row = new TreeMap<>();
                for (Iterator<Var> vs = b.vars(); vs.hasNext(); ) {
                    Var v = vs.next();
                    row.put(v.getVarName(), JenaTerms.term(b.get(v)));
                }
                out.add(row);
            }
        } finally {
            it.close();
        }
        return out;
    }

    static Op op(QueryPlan p) {
        return switch (p) {
            case QueryPlan.Pattern x -> inGraph(x.graph(), new OpBGP(BasicPattern.wrap(List.of(Triple.create(node(x.subject()),
                    node(x.predicate()), node(x.object()))))));
            case QueryPlan.PathPattern x -> inGraph(x.graph(), new OpPath(new TriplePath(node(x.subject()), path(x.path()), node(x.object()))));
            case QueryPlan.Join j -> OpJoin.create(op(j.left()), op(j.right()));
            case QueryPlan.LeftJoin l -> OpLeftJoin.create(op(l.left()), op(l.right()), l.filter() == null ? (ExprList) null : new ExprList(expr(l.filter())));
            case QueryPlan.Union u -> OpUnion.create(op(u.left()), op(u.right()));
            case QueryPlan.Minus m -> OpMinus.create(op(m.left()), op(m.right()));
            case QueryPlan.Filter f -> OpFilter.filter(expr(f.condition()), op(f.input()));
            case QueryPlan.Extend e -> OpExtend.create(op(e.input()), Var.alloc(e.var()), expr(e.expr()));
            case QueryPlan.Values v -> {
                List<Var> vars = v.vars().stream().map(Var::alloc).toList();
                TableN t = new TableN(vars);
                for (List<Term> row : v.rows()) {
                    BindingBuilder b = BindingBuilder.create();
                    for (int k = 0; k < vars.size(); k++) {
                        if (row.get(k) != null) {
                            b.add(vars.get(k), JenaTerms.node(row.get(k)));
                        }
                    }
                    t.addBinding(b.build());
                }
                yield OpTable.create(t);
            }
            case QueryPlan.Project x -> new OpProject(op(x.input()), x.vars().stream().map(Var::alloc).toList());
            case QueryPlan.Distinct d -> OpDistinct.create(op(d.input()));
            case QueryPlan.OrderBy o -> {
                List<SortCondition> keys = new ArrayList<>();
                for (int k = 0; k < o.keys().size(); k++) {
                    keys.add(new SortCondition(expr(o.keys().get(k)), o.ascending().get(k) ? Query.ORDER_ASCENDING : Query.ORDER_DESCENDING));
                }
                yield new OpOrder(op(o.input()), keys);
            }
            case QueryPlan.Slice s -> new OpSlice(op(s.input()), s.offset() == 0 ? Query.NOLIMIT : s.offset(), s.limit() < 0 ? Query.NOLIMIT : s.limit());
            case QueryPlan.Group g -> throw new IllegalArgumentException("GROUP BY is not in the reference provider");
        };
    }

    /** A pattern in its graph; a pattern left on the default graph reads the union of every graph held, hidden ones included. */
    private static Op inGraph(Expr graph, Op op) {
        if (graph == null) {
            throw new IllegalArgumentException("an unscoped pattern");
        }
        return QueryPlan.DEFAULT_GRAPH.equals(graph) ? op : new OpGraph(node(graph), op);
    }

    private static Node node(Expr e) {
        return switch (e) {
            case Expr.Var v -> Var.alloc(v.name());
            case Expr.Const c -> JenaTerms.node(c.value());
            default -> throw new IllegalArgumentException("not a position: " + e);
        };
    }

    private static Path path(QueryPlan.Path p) {
        return switch (p) {
            case QueryPlan.Path.Link l -> new P_Link(NodeFactory.createURI(l.predicate().value()));
            case QueryPlan.Path.Inverse i -> new P_Inverse(path(i.path()));
            case QueryPlan.Path.Sequence s -> new P_Seq(path(s.first()), path(s.second()));
            case QueryPlan.Path.Alternative a -> new P_Alt(path(a.left()), path(a.right()));
            case QueryPlan.Path.Repeat r when r.min() == 0 && r.max() == -1 -> new P_ZeroOrMore1(path(r.path()));
            case QueryPlan.Path.Repeat r when r.min() == 1 && r.max() == -1 -> new P_OneOrMore1(path(r.path()));
            case QueryPlan.Path.Repeat r when r.min() == 0 && r.max() == 1 -> new P_ZeroOrOne(path(r.path()));
            default -> throw new IllegalArgumentException("not in the reference provider: " + p);
        };
    }

    private static org.apache.jena.sparql.expr.Expr expr(Expr e) {
        return switch (e) {
            case Expr.Var v -> new ExprVar(v.name());
            case Expr.Const c -> NodeValue.makeNode(JenaTerms.node(c.value()));
            case Expr.Exists x -> x.negated() ? new E_NotExists(op(x.pattern())) : new E_Exists(op(x.pattern()));
            case Expr.Call c -> call(c);
        };
    }

    private static org.apache.jena.sparql.expr.Expr call(Expr.Call c) {
        List<org.apache.jena.sparql.expr.Expr> a = c.args().stream().map(JenaReferenceProvider::expr).toList();
        return switch (c.function()) {
            case "=" -> new E_Equals(a.get(0), a.get(1));
            case "!=" -> new E_NotEquals(a.get(0), a.get(1));
            case "<" -> new E_LessThan(a.get(0), a.get(1));
            case "<=" -> new E_LessThanOrEqual(a.get(0), a.get(1));
            case ">" -> new E_GreaterThan(a.get(0), a.get(1));
            case ">=" -> new E_GreaterThanOrEqual(a.get(0), a.get(1));
            case "&&" -> new E_LogicalAnd(a.get(0), a.get(1));
            case "||" -> new E_LogicalOr(a.get(0), a.get(1));
            case "!" -> new E_LogicalNot(a.get(0));
            case "bound" -> new E_Bound(a.get(0));
            case "sameTerm" -> new E_SameTerm(a.get(0), a.get(1));
            case "isIRI", "isURI" -> new E_IsIRI(a.get(0));
            case "isBlank" -> new E_IsBlank(a.get(0));
            case "isLiteral" -> new E_IsLiteral(a.get(0));
            case "str" -> new E_Str(a.get(0));
            case "lang" -> new E_Lang(a.get(0));
            case "datatype" -> new E_Datatype(a.get(0));
            case "IN" -> new E_OneOf(a.get(0), new ExprList(a.subList(1, a.size())));
            case "NOT IN" -> new E_NotOneOf(a.get(0), new ExprList(a.subList(1, a.size())));
            default -> throw new IllegalArgumentException("not in the reference provider: " + c.function());
        };
    }
}
