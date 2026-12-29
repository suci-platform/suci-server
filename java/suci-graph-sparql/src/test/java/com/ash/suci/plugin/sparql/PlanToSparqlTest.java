// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.query.SparqlParser;
import com.ash.suci.query.ValuesScopeRewriter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.jena.query.QueryFactory;
import org.junit.jupiter.api.Test;

/**
 * PlanToSparql on its own: the text it writes parses as SPARQL 1.1, restricts the dataset to the scope, folds the rewriter's VALUES so the
 * text does not grow with the scope for each pattern, and refuses before anything is sent what it cannot answer faithfully.
 */
class PlanToSparqlTest {

    static final Term.Iri G1 = new Term.Iri("urn:kg:g1");
    static final Term.Iri G2 = new Term.Iri("urn:kg:g2");
    static final Set<Term.Iri> SCOPE = Set.of(G1, G2);
    static final String P = "PREFIX ex: <http://ex.org/>\n";

    private static QueryPlan scoped(String sparql, Set<Term.Iri> scope, boolean paths) {
        return new ValuesScopeRewriter(paths).rewrite(SparqlParser.parse(P + sparql).plan(), new GraphScope.Rule.Graphs(scope));
    }

    private static String select(String sparql) {
        String text = new PlanToSparql(SCOPE).select(scoped(sparql, SCOPE, true), 101);
        QueryFactory.create(text);                                 // it is SPARQL 1.1
        return text;
    }

    @Test
    void everyQueryNamesTheScopeAsItsNamedGraphsAndOnlyThem() {
        String text = select("SELECT ?s WHERE { GRAPH ?g { ?s ex:p ?o } }");
        assertTrue(text.contains("FROM NAMED <urn:kg:g1>") && text.contains("FROM NAMED <urn:kg:g2>"), text);
        assertFalse(text.contains("FROM <"), "no default graph is read, so none is given: " + text);
        assertFalse(text.contains("VALUES"), "VALUES ?g of the scope is folded into the dataset: " + text);
    }

    @Test
    void theDefaultGraphIsTheScopesUnionAndTheHiddenGraphVariableIsFolded() {
        String text = select("SELECT ?s WHERE { ?s ex:p ?o . ?o ex:q ?x }");
        assertTrue(text.contains("FROM <urn:kg:g1>") && text.contains("FROM <urn:kg:g2>"), text);
        assertFalse(text.contains("VALUES") || text.contains("?_g"), text);
    }

    @Test
    void theRowCapKeepsTheCallersLowerLimit() {
        assertTrue(select("SELECT ?s WHERE { ?s ex:p ?o }").contains("LIMIT 101"));
        assertTrue(select("SELECT ?s WHERE { ?s ex:p ?o } LIMIT 5").contains("LIMIT 5"));
        assertTrue(select("SELECT ?s WHERE { ?s ex:p ?o } LIMIT 500 OFFSET 3").matches("(?s).*LIMIT 101\\s+OFFSET 3.*"));
    }

    @Test
    void theTextDoesNotGrowWithTheScopeForEachPattern() {
        Set<Term.Iri> big = new LinkedHashSet<>();
        for (int k = 0; k < 2_000; k++) {
            big.add(new Term.Iri("urn:dn:edition-with-a-fairly-long-name-" + k));
        }
        String one = new PlanToSparql(big).select(scoped("SELECT ?s WHERE { ?s ex:p ?o }", big, true), 10);
        String five = new PlanToSparql(big).select(scoped("SELECT ?s WHERE { ?s ex:p ?a . ?a ex:p ?b . ?b ex:p ?c . GRAPH ?g { ?c ex:p ?d } . ?d ex:p ?e }",
                big, true), 10);
        assertTrue(five.length() - one.length() < 1_000, "five patterns cost what one does, beside the dataset: " + one.length() + " vs " + five.length());
        assertTrue(five.length() < 250_000, "2,000 graphs fit in the default request limit: " + five.length());
    }

    @Test
    void literalsAreEscapedAndKeepTheirTypeAndLanguage() {
        Term.Literal tricky = new Term.Literal("a \"quoted\" \\ line\nbreak\ttab", Term.Literal.XSD_STRING, null);
        String text = new PlanToSparql(SCOPE).select(new QueryPlan.Project(new QueryPlan.Pattern(new Expr.Const(G1), new Expr.Var("s"),
                new Expr.Const(new Term.Iri("http://ex.org/p")), new Expr.Const(tricky)), List.of("s")), 10);
        var q = QueryFactory.create(text);
        assertTrue(q.toString().contains("line\\nbreak"), q.toString());
        assertEquals("\"x\"@en-gb", PlanToSparql.term(new Term.Literal("x", Term.Literal.LANG_STRING, "en-GB")));
        assertEquals("\"10\"^^<http://www.w3.org/2001/XMLSchema#int>", PlanToSparql.term(new Term.Literal("10",
                new Term.Iri("http://www.w3.org/2001/XMLSchema#int"), null)));
    }

    @Test
    void aPatternWithNoGraphOrAGraphOutsideTheScopeIsRefused() {
        QueryPlan noGraph = new QueryPlan.Pattern(null, new Expr.Var("s"), new Expr.Var("p"), new Expr.Var("o"));
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class, () -> new PlanToSparql(SCOPE).select(noGraph, 10)).kind());
        QueryPlan outside = new QueryPlan.Pattern(new Expr.Const(new Term.Iri("urn:kg:hidden")), new Expr.Var("s"), new Expr.Var("p"), new Expr.Var("o"));
        var e = assertThrows(GraphException.class, () -> new PlanToSparql(SCOPE).ask(outside));
        assertEquals(GraphException.Kind.UNSCOPED, e.kind());
        assertFalse(e.getMessage().contains("hidden"), "the refusal names no graph");
        assertThrows(GraphException.class, () -> new PlanToSparql(Set.of()));
    }

    @Test
    void whatCannotBeAnsweredFaithfullyIsRefusedBeforeItIsSent() {
        Map<String, String> refused = Map.of(
                "SELECT ?p (COUNT(?s) AS ?n) WHERE { ?s ?p ?o } GROUP BY ?p", "GROUP BY",
                "SELECT ?s WHERE { ?s ?p ?o FILTER(regex(?o, \"a\")) }", "regex");
        refused.forEach((q, what) -> {
            try {
                QueryPlan plan = scoped(q, SCOPE, true);
                var e = assertThrows(GraphException.class, () -> new PlanToSparql(SCOPE).select(plan, 10), what);
                assertEquals(GraphException.Kind.UNSUPPORTED, e.kind(), what);
            } catch (GraphException parsedAway) {
                assertEquals(GraphException.Kind.UNSUPPORTED, parsedAway.kind(), what);   // the parser may refuse it first
            }
        });
        QueryPlan repeat = new QueryPlan.PathPattern(new Expr.Const(G1), new Expr.Var("s"), new QueryPlan.Path.Repeat(
                new QueryPlan.Path.Link(new Term.Iri("http://ex.org/p")), 2, 3), new Expr.Var("o"));
        assertEquals(GraphException.Kind.UNSUPPORTED, assertThrows(GraphException.class, () -> new PlanToSparql(SCOPE).select(repeat, 10)).kind());
        QueryPlan blank = new QueryPlan.Pattern(new Expr.Const(G1), new Expr.Const(new Term.BlankNode("b0")), new Expr.Var("p"), new Expr.Var("o"));
        assertEquals(GraphException.Kind.UNSUPPORTED, assertThrows(GraphException.class, () -> new PlanToSparql(SCOPE).select(blank, 10)).kind());
        QueryPlan quoted = new QueryPlan.Pattern(new Expr.Const(G1), new Expr.Var("s"), new Expr.Var("p"),
                new Expr.Const(new Term.QuotedTriple(G1, G1, G1)));
        assertEquals(GraphException.Kind.UNSUPPORTED, assertThrows(GraphException.class, () -> new PlanToSparql(SCOPE).select(quoted, 10)).kind());
    }

    @Test
    void aProjectionOfNothingSelectsAVariableTheQueryNeverBinds() {
        String text = new PlanToSparql(SCOPE).select(new QueryPlan.Project(new QueryPlan.Pattern(new Expr.Const(G1), new Expr.Var("_p0"),
                new Expr.Var("p"), new Expr.Var("o")), List.of()), 10);
        QueryFactory.create(text);
        assertTrue(text.startsWith("SELECT ?_p1\n"), text);
    }

    @Test
    void valuesWithoutVariablesArePortable() {
        String none = new PlanToSparql(SCOPE).ask(new QueryPlan.Values(List.of(), List.of()));
        String one = new PlanToSparql(SCOPE).ask(new QueryPlan.Values(List.of(), List.of(List.of())));
        QueryFactory.create(none);
        QueryFactory.create(one);
        assertTrue(none.contains("FILTER(false)") && one.endsWith("WHERE { }"), none + "\n" + one);
    }
}
