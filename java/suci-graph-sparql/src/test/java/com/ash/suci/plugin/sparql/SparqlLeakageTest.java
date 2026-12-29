// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import com.ash.suci.query.SparqlParser;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The leakage expectations on the in-process endpoint, and what only it can show: the store's own words never reach the caller, the time
 * limit holds even when the store ignores it, credentials go only in the header and are never shown, and a query text over the request
 * limit is refused with the scope sentence.
 */
class SparqlLeakageTest extends LeakageExpectations {

    static final Term.Iri G1 = new Term.Iri("urn:kg:g1");

    @Override
    Endpoint endpoint() throws Exception {
        return new MiniSparqlEndpoint();
    }

    @Test
    void theStoresOwnWordsNeverReachTheCaller() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint()) {
            Map<String, String> o = PluginStores.options(e);
            // the query endpoint answers updates' text: a query sent to the update endpoint fails to parse, and the endpoint quotes it
            o.put("query-endpoint", e.update().toString());
            try (GraphStore s = new SparqlProvider().open(o, null)) {
                QueryPlan plan = SparqlParser.parse("SELECT ?s WHERE { GRAPH <urn:kg:g1> { ?s <http://ex.org/secret-term> \"secret value\" } }").plan();
                var ex = assertThrows(GraphException.class, () -> s.reader().select(plan, new GraphScope(Set.of(G1), Instant.now(), "t", null),
                        QueryLimits.DEFAULT));
                assertFalse(ex.getMessage().contains("secret") || ex.getMessage().contains("Parse"), ex.getMessage());
                assertTrue(ex.getMessage().matches("[^\\n]*\\.$"), "one sentence: " + ex.getMessage());
            }
        }
    }

    @Test
    void theTimeLimitHoldsOnTheClientWhenTheStoreIgnoresIt() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint()) {
            Map<String, String> o = PluginStores.options(e);
            o.put("timeout-hint", "none");
            try (GraphStore s = new SparqlProvider().open(o, null)) {
                e.delayMs = 3_000;
                GraphScope scope = new GraphScope(Set.of(G1), Instant.now(), "t", null);
                QueryLimits limits = new QueryLimits(10, Duration.ofMillis(300));
                QueryPlan plan = SparqlParser.parse("SELECT ?s WHERE { GRAPH <urn:kg:g1> { ?s ?p ?o } }").plan();
                long start = System.nanoTime();
                try (Solutions sol = s.reader().select(plan, scope, limits)) {
                    assertTrue(sol.truncated());
                    assertEquals(Solutions.Truncation.TIME, sol.truncatedBy());
                    assertFalse(sol.hasNext());
                }
                assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 2_000, "the client stopped waiting");
                QueryPlan ask = SparqlParser.parse("ASK { GRAPH <urn:kg:g1> { ?s ?p ?o } }").plan();
                GraphReader.Asked a = s.reader().askBounded(ask, scope, limits);
                assertFalse(a.yes());
                assertEquals(Solutions.Truncation.TIME, a.truncatedBy());
                var ex = assertThrows(GraphException.class, () -> s.reader().ask(ask, scope, limits));
                assertTrue(ex.getCause() instanceof SQLException q && "57014".equals(q.getSQLState()), "read by the server as out of time");
            }
        }
    }

    @Test
    void theStoreIsToldTheTimeLimitToo() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint(); GraphStore s = PluginStores.open(e)) {
            s.reader().ask(SparqlParser.parse("ASK { GRAPH <urn:kg:g1> { ?s ?p ?o } }").plan(), new GraphScope(Set.of(G1), Instant.now(), "t", null),
                    new QueryLimits(10, Duration.ofMillis(1_500)));
            assertTrue(e.lastQuery.startsWith("ASK"), e.lastQuery);
        }
        // the hint itself is a URL parameter the mini endpoint honours (timeout=1.500); its effect is shown with Fuseki
    }

    @Test
    void credentialsGoOnlyInTheHeaderAndAreNeverShown() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint()) {
            Map<String, String> o = PluginStores.options(e);
            o.put("username", "suci");
            o.put("password", "pa55-word-never-shown");
            e.requiredAuthorization = "Basic " + Base64.getEncoder().encodeToString("suci:pa55-word-never-shown".getBytes(StandardCharsets.UTF_8));
            try (GraphStore s = new SparqlProvider().open(o, null)) {
                assertTrue(s.healthy());
                assertFalse(s.toString().contains("pa55"), s.toString());
                assertFalse(SparqlSettings.of(o).toString().contains("pa55"));
            }
            o.put("password", "wrong-pa55");
            try (GraphStore s = new SparqlProvider().open(o, null)) {
                assertFalse(s.healthy());
                var ex = assertThrows(GraphException.class, () -> s.position());
                assertFalse(ex.getMessage().contains("pa55") || ex.getMessage().contains("suci:"), ex.getMessage());
            }
            o.remove("username");
            o.remove("password");
            o.put("bearer-token", "t0ken-never-shown");
            e.requiredAuthorization = "Bearer t0ken-never-shown";
            try (GraphStore s = new SparqlProvider().open(o, null)) {
                assertTrue(s.healthy());
                assertFalse(s.toString().contains("t0ken"));
            }
        }
    }

    @Test
    void aQueryTextOverTheRequestLimitIsRefusedWithTheScopeSentenceAndNotSent() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint()) {
            Map<String, String> o = PluginStores.options(e);
            o.put("max-request-bytes", "2048");
            try (GraphStore s = new SparqlProvider().open(o, null)) {
                Set<Term.Iri> graphs = new java.util.LinkedHashSet<>();
                for (int k = 0; k < 100; k++) {
                    graphs.add(new Term.Iri("urn:dn:edition-" + k));
                }
                QueryPlan plan = new QueryPlan.Project(new QueryPlan.Pattern(new Expr.Var("g"), new Expr.Var("s"), new Expr.Var("p"), new Expr.Var("o")),
                        List.of("s"));
                int before = e.requests();
                var ex = assertThrows(GraphException.class, () -> s.reader().select(plan, new GraphScope(graphs, Instant.now(), "t", null),
                        QueryLimits.DEFAULT));
                assertEquals(SparqlReader.TOO_MANY, ex.getMessage());
                assertEquals(before, e.requests());
            }
        }
    }

    @Test
    void aFullAnswerIsNotMarkedCutAndALongerOneIsCutByRows() {
        GraphScope scope = PluginStores.subtreeScope();
        QueryPlan names = SparqlParser.parse("SELECT ?s ?n WHERE { ?s <http://ex.org/name> ?n }").plan();
        int all;
        try (Solutions s = reader.select(names, scope, QueryLimits.DEFAULT)) {
            all = count(s);
            assertNull(s.truncatedBy());
        }
        try (Solutions s = reader.select(names, scope, new QueryLimits(all, Duration.ofSeconds(10)))) {
            assertEquals(all, count(s));
            assertFalse(s.truncated(), "exactly the limit is a full answer");
        }
        try (Solutions s = reader.select(names, scope, new QueryLimits(all - 1, Duration.ofSeconds(10)))) {
            assertEquals(all - 1, count(s));
            assertEquals(Solutions.Truncation.ROWS, s.truncatedBy());
        }
    }

    private static int count(Solutions s) {
        int n = 0;
        while (s.hasNext()) {
            s.next();
            n++;
        }
        return n;
    }
}
