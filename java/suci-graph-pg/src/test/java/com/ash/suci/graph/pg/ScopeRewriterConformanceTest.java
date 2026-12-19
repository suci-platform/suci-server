// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.query.ScopeRewriter;
import com.ash.suci.query.SparqlParser;
import com.ash.suci.query.ValuesScopeRewriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The scope rewriter, proved with the reference provider and no database: random graph scopes over the conformance kit's data, each case
 * rewritten for the scope and run on Jena over <b>every</b> graph with no scope, must answer what the oracle answers over the scope's
 * graphs alone. A hidden graph named in the query answers exactly as a graph that does not exist.
 */
class ScopeRewriterConformanceTest {

    static final ScopeRewriter REWRITER = new ValuesScopeRewriter();
    static final List<Quad> QUADS = Oracle.trig(PgPathConformanceTest.DATA);
    static final JenaReferenceProvider EVERYTHING = new JenaReferenceProvider(QUADS);
    static final List<Term.Iri> GRAPHS = QUADS.stream().map(Quad::graph).distinct().sorted(java.util.Comparator.comparing(Term.Iri::value)).toList();

    /** Paths on a constant graph: the form a provider given graphs answers. */
    static final Map<String, String> NAMED_PATHS = new LinkedHashMap<>();

    static {
        for (String g : List.of("g1", "g2", "g6")) {
            NAMED_PATHS.put("knows+ in " + g, "SELECT ?x WHERE { GRAPH <urn:kg:" + g + "> { ex:alice ex:knows+ ?x } }");
            NAMED_PATHS.put("next* in " + g, "SELECT ?x WHERE { GRAPH <urn:kg:" + g + "> { ex:n1 ex:next* ?x } }");
            NAMED_PATHS.put("sequence in " + g, "SELECT ?x ?y WHERE { GRAPH <urn:kg:" + g + "> { ?x ex:knows/ex:knows ?y } }");
            NAMED_PATHS.put("alternative in " + g, "SELECT ?x ?y WHERE { GRAPH <urn:kg:" + g + "> { ?x (ex:partOf|ex:knows) ?y } }");
        }
        NAMED_PATHS.put("joined with the union", "SELECT ?s ?x WHERE { ?s a ex:Org . GRAPH <urn:kg:g6> { ?s ex:partOf+ ?x } }");
    }

    static String q(String query) {
        return PgSparqlConformanceTest.PREFIXES + query;
    }

    /** The cases a provider given graphs answers: every case of the first part, and the paths on a constant graph. */
    static Map<String, String> cases() {
        Map<String, String> out = new LinkedHashMap<>(PgSparqlConformanceTest.CASES);
        out.putAll(NAMED_PATHS);
        return out;
    }

    @Test
    void rewrittenPlansRunUnscopedEqualTheOracleOverTheScope() {
        Random r = new Random(20261219L);
        int checked = 0;
        int nonEmpty = 0;
        Map<String, String> cases = cases();
        for (int round = 0; round < 12; round++) {
            Set<Term.Iri> in = new LinkedHashSet<>();
            for (Term.Iri g : GRAPHS) {
                if (r.nextInt(3) > 0) {
                    in.add(g);
                }
            }
            if (in.isEmpty() || round == 0) {
                in.add(GRAPHS.get(r.nextInt(GRAPHS.size())));
            }
            if (round == 1) {
                in.addAll(GRAPHS);                  // the whole dataset: the rewrite must change nothing but the form
            }
            GraphScope.Rule.Graphs scope = new GraphScope.Rule.Graphs(in);
            Oracle oracle = new Oracle(QUADS.stream().filter(x -> in.contains(x.graph())).toList());
            for (Map.Entry<String, String> c : cases.entrySet()) {
                String text = q(c.getValue());
                List<Map<String, Term>> expected = oracle.select(text);
                QueryPlan plan = REWRITER.rewrite(SparqlParser.parse(text).plan(), scope);
                assertNoDefaultGraph(plan);
                List<Map<String, Term>> actual = EVERYTHING.select(plan);
                String why = "round " + round + ", scope " + in + ", case " + c.getKey();
                if (c.getKey().endsWith("#size")) {
                    assertEquals(expected.size(), actual.size(), why);
                } else {
                    assertEquals(Oracle.normal(expected, true), Oracle.normal(actual, true), why);
                }
                checked++;
                if (!expected.isEmpty()) {
                    nonEmpty++;
                }
            }
        }
        assertTrue(nonEmpty > checked / 2, "most answers are not empty: " + nonEmpty + " of " + checked);
    }

    @Test
    void aHiddenGraphAnswersAsAGraphThatDoesNotExist() {
        GraphScope.Rule.Graphs scope = new GraphScope.Rule.Graphs(Set.of(new Term.Iri("urn:kg:g1")));
        for (String body : List.of("SELECT ?s ?p ?o WHERE { GRAPH <%s> { ?s ?p ?o } }", "SELECT ?x WHERE { GRAPH <%s> { ex:n1 ex:next* ?x } }",
                "SELECT ?x WHERE { GRAPH <%s> { ex:alice ex:knows+ ?x } }")) {
            QueryPlan hidden = REWRITER.rewrite(SparqlParser.parse(q(body.formatted("urn:kg:g6"))).plan(), scope);
            QueryPlan none = REWRITER.rewrite(SparqlParser.parse(q(body.formatted("urn:kg:nowhere"))).plan(), scope);
            assertEquals(none, hidden, "the same plan, so the same bytes and the same work");
            assertEquals(List.of(), EVERYTHING.select(hidden));
        }
    }

    @Test
    void theRulesOfTheRewrite() {
        GraphScope.Rule.Graphs scope = new GraphScope.Rule.Graphs(Set.of(new Term.Iri("urn:kg:b"), new Term.Iri("urn:kg:a")));
        List<List<Term>> rows = List.of(List.of(new Term.Iri("urn:kg:a")), List.of(new Term.Iri("urn:kg:b")));
        Expr s = new Expr.Var("s");
        Expr p = new Expr.Const(new Term.Iri("http://ex.org/p"));
        Expr o = new Expr.Var("o");
        // the default graph: a hidden graph variable, bound to the scope, under Distinct and Project
        QueryPlan dflt = REWRITER.rewrite(new QueryPlan.Pattern(QueryPlan.DEFAULT_GRAPH, s, p, o), scope);
        assertEquals(new QueryPlan.Distinct(new QueryPlan.Project(new QueryPlan.Join(new QueryPlan.Values(List.of("_g0"), rows),
                new QueryPlan.Pattern(new Expr.Var("_g0"), s, p, o)), List.of("s", "o"))), dflt);
        // a hidden name that the plan already uses is not taken
        QueryPlan taken = REWRITER.rewrite(new QueryPlan.Join(new QueryPlan.Values(List.of("_g0"), List.of()),
                new QueryPlan.Pattern(QueryPlan.DEFAULT_GRAPH, s, p, o)), scope);
        assertTrue(taken.toString().contains("_g1") && !taken.toString().contains("Var[name=_g2]"), taken.toString());
        // GRAPH ?g: VALUES ?g joined first
        Expr g = new Expr.Var("g");
        assertEquals(new QueryPlan.Join(new QueryPlan.Values(List.of("g"), rows), new QueryPlan.Pattern(g, s, p, o)),
                REWRITER.rewrite(new QueryPlan.Pattern(g, s, p, o), scope));
        // a constant graph: kept in scope, nothing outside it
        QueryPlan.Pattern inA = new QueryPlan.Pattern(new Expr.Const(new Term.Iri("urn:kg:a")), s, p, o);
        assertEquals(inA, REWRITER.rewrite(inA, scope));
        assertEquals(new QueryPlan.Values(List.of("s", "o"), List.of()),
                REWRITER.rewrite(new QueryPlan.Pattern(new Expr.Const(new Term.Iri("urn:kg:z")), s, p, o), scope));
        // EXISTS is reached
        QueryPlan exists = REWRITER.rewrite(new QueryPlan.Filter(new Expr.Exists(new QueryPlan.Pattern(QueryPlan.DEFAULT_GRAPH, s, p, o), false),
                new QueryPlan.Pattern(g, s, p, o)), scope);
        assertNoDefaultGraph(exists);
        // paths: only on a constant graph
        QueryPlan.Path plus = new QueryPlan.Path.Repeat(new QueryPlan.Path.Link(new Term.Iri("http://ex.org/p")), 1, -1);
        QueryPlan.PathPattern named = new QueryPlan.PathPattern(new Expr.Const(new Term.Iri("urn:kg:b")), s, plus, o);
        assertEquals(named, REWRITER.rewrite(named, scope));
        assertEquals(new QueryPlan.Values(List.of("s", "o"), List.of()),
                REWRITER.rewrite(new QueryPlan.PathPattern(new Expr.Const(new Term.Iri("urn:kg:z")), s, plus, o), scope));
        for (Expr where : List.of(QueryPlan.DEFAULT_GRAPH, g)) {
            GraphException e = assertThrows(GraphException.class, () -> REWRITER.rewrite(new QueryPlan.PathPattern(where, s, plus, o), scope));
            assertEquals(GraphException.Kind.UNSUPPORTED, e.kind());
            assertTrue(e.getMessage().endsWith(".") && !e.getMessage().contains("urn:"), e.getMessage());
        }
        // an unscoped pattern, and no scope at all
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class,
                () -> REWRITER.rewrite(new QueryPlan.Pattern(null, s, p, o), scope)).kind());
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class, () -> REWRITER.rewrite(inA, null)).kind());
    }

    /** No pattern is left on the default graph: everything reads a named graph of the scope. */
    static void assertNoDefaultGraph(QueryPlan p) {
        List<String> found = new ArrayList<>();
        walk(p, found);
        assertEquals(List.of(), found, "patterns left on the default graph");
    }

    private static void walk(QueryPlan p, List<String> found) {
        switch (p) {
            case QueryPlan.Pattern x -> {
                if (QueryPlan.DEFAULT_GRAPH.equals(x.graph())) {
                    found.add(x.toString());
                }
            }
            case QueryPlan.PathPattern x -> {
                if (QueryPlan.DEFAULT_GRAPH.equals(x.graph())) {
                    found.add(x.toString());
                }
            }
            case QueryPlan.Join j -> {
                walk(j.left(), found);
                walk(j.right(), found);
            }
            case QueryPlan.LeftJoin l -> {
                walk(l.left(), found);
                walk(l.right(), found);
                walk(l.filter(), found);
            }
            case QueryPlan.Union u -> {
                walk(u.left(), found);
                walk(u.right(), found);
            }
            case QueryPlan.Minus m -> {
                walk(m.left(), found);
                walk(m.right(), found);
            }
            case QueryPlan.Filter f -> {
                walk(f.condition(), found);
                walk(f.input(), found);
            }
            case QueryPlan.Extend e -> {
                walk(e.expr(), found);
                walk(e.input(), found);
            }
            case QueryPlan.Values v -> { }
            case QueryPlan.Group g -> walk(g.input(), found);
            case QueryPlan.Project x -> walk(x.input(), found);
            case QueryPlan.Distinct d -> walk(d.input(), found);
            case QueryPlan.OrderBy o -> walk(o.input(), found);
            case QueryPlan.Slice s -> walk(s.input(), found);
        }
    }

    private static void walk(Expr e, List<String> found) {
        switch (e) {
            case null -> { }
            case Expr.Exists x -> walk(x.pattern(), found);
            case Expr.Call c -> c.args().forEach(a -> walk(a, found));
            default -> { }
        }
    }
}
