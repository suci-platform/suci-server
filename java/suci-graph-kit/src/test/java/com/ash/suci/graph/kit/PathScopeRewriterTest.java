// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.query.SparqlParser;
import com.ash.suci.query.ValuesScopeRewriter;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The scope rewriter for a store that declares property paths (Sprint 12, the SPARQL plugin): a path in {@code GRAPH ?g} is bound to the
 * scope's graphs like a pattern, a path on the default graph stays there for the store to answer over its scope; without the declaration
 * both are refused as before, and a constant graph outside the scope still matches nothing either way.
 */
class PathScopeRewriterTest {

    static final GraphScope.Rule.Graphs SCOPE = new GraphScope.Rule.Graphs(Set.of(new Term.Iri("urn:kg:a"), new Term.Iri("urn:kg:b")));

    static QueryPlan body(String sparql, boolean paths) {
        QueryPlan p = new ValuesScopeRewriter(paths).rewrite(SparqlParser.parse("PREFIX ex: <http://ex.org/>\n" + sparql).plan(), SCOPE);
        return ((QueryPlan.Project) p).input();
    }

    @Test
    void aPathInAGraphVariableIsBoundToTheScope() {
        QueryPlan.Join j = assertInstanceOf(QueryPlan.Join.class, body("SELECT ?x WHERE { GRAPH ?g { ex:a ex:p+ ?x } }", true));
        QueryPlan.Values v = assertInstanceOf(QueryPlan.Values.class, j.left());
        assertEquals(List.of("g"), v.vars());
        assertEquals(2, v.rows().size());
        assertEquals(new Expr.Var("g"), assertInstanceOf(QueryPlan.PathPattern.class, j.right()).graph());
    }

    @Test
    void aPathOnTheDefaultGraphStaysThereForTheStore() {
        QueryPlan.PathPattern p = assertInstanceOf(QueryPlan.PathPattern.class, body("SELECT ?x WHERE { ex:a ex:p+ ?x }", true));
        assertEquals(QueryPlan.DEFAULT_GRAPH, p.graph());
    }

    @Test
    void withoutTheDeclarationBothAreRefusedAsBefore() {
        for (String q : List.of("SELECT ?x WHERE { GRAPH ?g { ex:a ex:p+ ?x } }", "SELECT ?x WHERE { ex:a ex:p+ ?x }")) {
            assertEquals(GraphException.Kind.UNSUPPORTED, assertThrows(GraphException.class, () -> body(q, false)).kind(), q);
            assertEquals(GraphException.Kind.UNSUPPORTED, assertThrows(GraphException.class,
                    () -> new ValuesScopeRewriter().rewrite(SparqlParser.parse("PREFIX ex: <http://ex.org/>\n" + q).plan(), SCOPE)).kind(), q);
        }
    }

    @Test
    void aHiddenConstantGraphStillMatchesNothing() {
        QueryPlan.Values v = assertInstanceOf(QueryPlan.Values.class, body("SELECT ?x WHERE { GRAPH <urn:kg:hidden> { ex:a ex:p+ ?x } }", true));
        assertEquals(List.of(), v.rows());
    }
}
