// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphProviders;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import com.ash.suci.query.SparqlParser;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Refusals happen before anything runs: the reader here has a pool that counts every connection asked for, and none may be. An unscoped
 * query is refused as UNSCOPED, an operator or function outside the supported subset as UNSUPPORTED, naming it.
 */
class PgGraphRefusalTest {

    static final String P = "PREFIX ex: <http://ex.org/>\n";
    static final AtomicInteger CONNECTIONS = new AtomicInteger();
    static final DataSource NO_DATABASE = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
            (proxy, method, args) -> {
                CONNECTIONS.incrementAndGet();
                throw new AssertionError("a refused query reached the database (" + method.getName() + ")");
            });
    static final PgGraphReader READER = new PgGraphReader(NO_DATABASE);
    static final Instant T = Instant.parse("2027-01-01T00:00:00Z");
    static final GraphScope SCOPE = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), T, T), T, "p", null);

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT ?s WHERE { ?s ex:p ?o MINUS { ?s ex:q ?o } } ## MINUS",
        "SELECT (COUNT(?s) AS ?n) WHERE { ?s ex:p ?o } ## GROUP BY",
        "SELECT ?s WHERE { ?s ex:p ?o } GROUP BY ?s ## GROUP BY",
        "SELECT ?s WHERE { ?s ex:p ?o FILTER EXISTS { ?o ex:q ?x } } ## EXISTS",
        "SELECT ?s WHERE { ?s ex:p ?o FILTER NOT EXISTS { ?o ex:q ?x } } ## NOT EXISTS",
        "SELECT ?s ?o WHERE { ?s ex:p* ?o } ## zero steps",
        "SELECT ?s ?o WHERE { ?s (ex:p|ex:q?) ?o } ## zero steps",
        "SELECT ?s ?o WHERE { ?s ex:q ?x OPTIONAL { ?s ex:p? ?o } } ## zero steps",
        "SELECT ?o WHERE { ex:a !ex:p ?o } ## Negated property sets",
        "SELECT ?o WHERE { ex:a (ex:p|ex:q?)+ ?o } ## repeated part can match zero steps",
        "SELECT ?s WHERE { ?s ex:p ?o FILTER(regex(?o, \"a\")) } ## regex",
        "SELECT ?s WHERE { ?s ex:p ?o FILTER(strlen(?o) > 2) } ## strlen",
        "SELECT ?s WHERE { ?s ex:p ?o FILTER(?o + 1 > 2) } ## add",
        "SELECT ?s ?x WHERE { ?s ex:p ?o BIND(str(?o) AS ?x) } ## BIND of str()",
        "SELECT ?s ?x WHERE { ?s ex:p ?o BIND(lang(?o) AS ?x) } ## BIND of str() or lang()",
        "SELECT DISTINCT ?s WHERE { ?s ex:p ?o } ORDER BY ?o ## DISTINCT with ORDER BY",
    })
    void unsupportedIsRefusedByNameBeforeAnythingRuns(String c) {
        String[] x = c.split(" ## ");
        int before = CONNECTIONS.get();
        GraphException e = assertThrows(GraphException.class,
                () -> READER.select(SparqlParser.parse(P + x[0]).plan(), SCOPE, QueryLimits.DEFAULT));
        assertEquals(GraphException.Kind.UNSUPPORTED, e.kind(), e.getMessage());
        assertTrue(e.getMessage().contains(x[1]), "names " + x[1] + ": " + e.getMessage());
        assertEquals(before, CONNECTIONS.get(), "nothing ran");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "CONSTRUCT { ?s ex:p ?o } WHERE { ?s ex:p ?o }",
        "DESCRIBE ex:a",
        "SELECT ?s FROM <urn:kg:x> WHERE { ?s ex:p ?o }",
        "SELECT ?s WHERE { SERVICE <http://elsewhere/sparql> { ?s ex:p ?o } }",
    })
    void theParserRefusesWhatTheAlgebraCannotCarry(String q) {
        GraphException e = assertThrows(GraphException.class, () -> SparqlParser.parse(P + q));
        assertEquals(GraphException.Kind.UNSUPPORTED, e.kind(), e.getMessage());
    }

    @Test
    void malformedTextIsInvalid() {
        assertEquals(GraphException.Kind.INVALID, assertThrows(GraphException.class, () -> SparqlParser.parse("SELECT ?s WHERE {")).kind());
    }

    @Test
    void anUnscopedQueryIsRefused() {
        QueryPlan plan = SparqlParser.parse(P + "SELECT ?s WHERE { ?s ex:p ?o }").plan();
        int before = CONNECTIONS.get();
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class, () -> READER.select(plan, null, QueryLimits.DEFAULT)).kind());
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class, () -> READER.ask(plan, null, QueryLimits.DEFAULT)).kind());
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class, () -> READER.graph(new Term.Iri("urn:kg:x"), null)).kind());
        // a pattern without a graph: the plan was never scoped
        QueryPlan bare = new QueryPlan.Project(new QueryPlan.Pattern(null, new Expr.Var("s"), new Expr.Const(new Term.Iri("http://ex.org/p")),
                new Expr.Var("o")), List.of("s"));
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class, () -> READER.select(bare, SCOPE, QueryLimits.DEFAULT)).kind());
        // and an empty scope cannot even be made
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class, () -> new GraphScope(Set.of(), T, "p", null)).kind());
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class,
                () -> new GraphScope.Rule.Subtrees(List.of(), List.of(), T, T)).kind());
        assertEquals(before, CONNECTIONS.get(), "nothing ran");
    }

    @Test
    void theProviderIsFoundAsPostgresAndWritesInTheCatalogsTransaction() {
        var p = GraphProviders.named("postgres", null);
        var store = p.open(Map.of(), NO_DATABASE);
        assertTrue(store.writer() instanceof TransactionalGraphWriter);
        assertTrue(store.capabilities().sameTransactionAsCatalog());
        assertEquals("postgres", store.provider());
        assertEquals(GraphException.Kind.INVALID, assertThrows(GraphException.class, () -> p.open(Map.of("endpoint", "x"), NO_DATABASE)).kind());
    }
}
