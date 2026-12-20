// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.lens;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * The one plan shape the Lens answers (Sprint 10, §4): the edges between IRIs that leave ({@code out}) or enter a set of constant nodes,
 * in SQL's order, distinct and cut at a row cap. The WebGL explorer builds its neighbourhood from it, so the explorer and the Lens use the
 * same plan, and the Lens recognises it by rebuilding it and comparing: any other plan, however close, goes to SQL.
 *
 * <p>The plan keeps only what the explorer draws: an IRI at both ends, and a predicate that is neither {@code rdf:type} nor a label.
 * Literals and labels stay in SQL; the row cap counts drawn edges only.
 */
public final class LensPlans {

    public static final String RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
    public static final List<String> LABELS = List.of("http://www.w3.org/2000/01/rdf-schema#label", "http://www.w3.org/2004/02/skos/core#prefLabel");

    private static final Expr.Var G = new Expr.Var("g"), N = new Expr.Var("n"), P = new Expr.Var("p"), X = new Expr.Var("x");

    /** A recognised edge plan: the anchors (in the plan's order), the direction and the slice. */
    public record Edges(List<Term.Iri> nodes, boolean out, long offset, long limit) {
    }

    private LensPlans() {
    }

    /** The edge plan for {@code nodes}, reading at most {@code limit} rows. */
    public static QueryPlan edges(Collection<Term.Iri> nodes, boolean out, long limit) {
        return edges(nodes, out, 0, limit);
    }

    static QueryPlan edges(Collection<Term.Iri> nodes, boolean out, long offset, long limit) {
        List<List<Term>> rows = new ArrayList<>();
        for (Term.Iri i : nodes) {
            rows.add(List.of(i));
        }
        QueryPlan pattern = out ? new QueryPlan.Pattern(G, N, P, X) : new QueryPlan.Pattern(G, X, P, N);
        Expr drawn = new Expr.Call("isIRI", List.of(X));
        for (String skip : skipped()) {
            drawn = new Expr.Call("&&", List.of(drawn, new Expr.Call("!=", List.of(P, new Expr.Const(new Term.Iri(skip))))));
        }
        QueryPlan joined = new QueryPlan.Filter(drawn, new QueryPlan.Join(new QueryPlan.Values(List.of("n"), rows), pattern));
        return new QueryPlan.Slice(new QueryPlan.Distinct(new QueryPlan.Project(new QueryPlan.OrderBy(joined, List.of(N, P, X), List.of(true, true, true)),
                List.of("n", "p", "x"))), offset, limit);
    }

    static List<String> skipped() {
        List<String> s = new ArrayList<>();
        s.add(RDF_TYPE);
        s.addAll(LABELS);
        return s;
    }

    /** The edge plan {@code plan} is, or empty when it is anything else. Decided from the plan alone. */
    public static Optional<Edges> match(QueryPlan plan) {
        if (!(plan instanceof QueryPlan.Slice s) || !(s.input() instanceof QueryPlan.Distinct d) || !(d.input() instanceof QueryPlan.Project p)
                || !(p.input() instanceof QueryPlan.OrderBy o) || !(o.input() instanceof QueryPlan.Filter f) || !(f.input() instanceof QueryPlan.Join j)
                || !(j.left() instanceof QueryPlan.Values v) || !(j.right() instanceof QueryPlan.Pattern pat)) {
            return Optional.empty();
        }
        if (!v.vars().equals(List.of("n")) || v.rows().isEmpty()) {
            return Optional.empty();
        }
        List<Term.Iri> nodes = new ArrayList<>();
        for (List<Term> row : v.rows()) {
            if (row.size() != 1 || !(row.getFirst() instanceof Term.Iri i)) {
                return Optional.empty();
            }
            nodes.add(i);
        }
        boolean out = N.equals(pat.subject());
        if (s.offset() < 0 || s.limit() < 0 || !edges(nodes, out, s.offset(), s.limit()).equals(plan)) {
            return Optional.empty();
        }
        return Optional.of(new Edges(List.copyOf(nodes), out, s.offset(), s.limit()));
    }
}
