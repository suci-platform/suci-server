// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.query.SparqlParser;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The S12 store gate's fixes: the dataset probe (a store that ignores FROM is refused before it can answer from a hidden graph, and the
 * planted leak shows the probe fires), the bookkeeping graph is never dropped by a change, an update cut by the client is UNAVAILABLE, and
 * the endpoints are https unless they are on this machine (or the operator allows plain http, never with credentials).
 */
class SparqlGateFixesTest {

    static final Term.Iri VISIBLE = new Term.Iri("urn:kg:visible");
    static final Term.Iri HIDDEN = new Term.Iri("urn:kg:hidden");
    static final Term.Iri P = new Term.Iri("http://ex.org/p");
    static final String ALL = "SELECT ?g ?s ?o WHERE { GRAPH ?g { ?s <http://ex.org/p> ?o } }";

    static Map<Term.Iri, List<Quad>> world() {
        return Map.of(VISIBLE, List.of(new Quad(VISIBLE, new Term.Iri("http://ex.org/a"), P, Term.Literal.of("seen"))),
                HIDDEN, List.of(new Quad(HIDDEN, new Term.Iri("http://ex.org/b"), P, Term.Literal.of("HIDDEN-CANARY"))));
    }

    static GraphScope visibleOnly() {
        return new GraphScope(Set.of(VISIBLE), Instant.now(), "t", null);
    }

    @Test
    void aStoreThatKeepsToTheDatasetIsReadAndTheProbeRunsOnFirstUse() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint(); GraphStore s = PluginStores.open(e)) {
            List<GraphChange> create = world().entrySet().stream().<GraphChange>map(x -> new GraphChange.CreateGraph("c:" + x.getKey().value(),
                    x.getKey(), GraphTier.DOMAIN, x.getValue())).toList();
            s.writer().apply(create, new GraphPosition(1), 1);
            int before = e.queries.get();
            var rows = rows(s);
            assertEquals(1, rows.size(), rows.toString());
            assertEquals(before + 3, e.queries.get(), "the probe's two questions, then the read");
            rows(s);
            assertEquals(before + 4, e.queries.get(), "the verdict is kept: one round trip per read after it");
            assertTrue(s.healthy());
        }
    }

    @Test
    void aStoreThatIgnoresFromIsRefusedEveryReadAndThePlantedLeakIsCaughtBeforeAnswering() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint(); GraphStore s = PluginStores.open(e)) {
            List<GraphChange> create = world().entrySet().stream().<GraphChange>map(x -> new GraphChange.CreateGraph("c:" + x.getKey().value(),
                    x.getKey(), GraphTier.DOMAIN, x.getValue())).toList();
            s.writer().apply(create, new GraphPosition(1), 1);
            e.ignoresFrom = true;
            // the control: without the probe this endpoint leaks (asked directly, the folded query names only the visible graph)
            String leaked;
            try (SparqlHttp direct = new SparqlHttp(SparqlSettings.of(PluginStores.options(e)))) {
                leaked = new String(direct.query(new PlanToSparql(Set.of(VISIBLE)).select(SparqlParser.parse(ALL).plan(), 100),
                        java.time.Duration.ofSeconds(5)), java.nio.charset.StandardCharsets.UTF_8);
            }
            assertTrue(leaked.contains("HIDDEN-CANARY"), "the planted leak is real");
            var ex = assertThrows(GraphException.class, () -> rows(s));
            assertEquals(GraphException.Kind.UNAVAILABLE, ex.kind());
            assertEquals(SparqlReader.IGNORES_DATASET, ex.getMessage());
            assertThrows(GraphException.class, () -> s.reader().ask(SparqlParser.parse("ASK { GRAPH ?g { ?s ?p ?o } }").plan(), visibleOnly(),
                    QueryLimits.DEFAULT));
            assertEquals(0L, s.reader().graph(HIDDEN, visibleOnly()).count(), "outside the scope: nothing, and nothing sent");
            assertThrows(GraphException.class, () -> s.reader().graph(VISIBLE, visibleOnly()).count());
            assertFalse(s.healthy(), "and the health check says so");
            // corrected: the next health check lifts the refusal
            e.ignoresFrom = false;
            assertTrue(s.healthy());
            assertEquals(1, rows(s).size());
            // and a store that starts ignoring FROM after it was trusted is caught by the next health check
            e.ignoresFrom = true;
            assertFalse(s.healthy());
            assertEquals(SparqlReader.IGNORES_DATASET, assertThrows(GraphException.class, () -> rows(s)).getMessage());
        }
    }

    @Test
    void aStoreWithoutTheBookkeepingGraphIsProbedBeforeEveryRead() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint(); GraphStore s = PluginStores.open(e)) {
            assertEquals(0, rows(s).size());
            int before = e.queries.get();
            rows(s);
            assertEquals(before + 3, e.queries.get(), "nothing proven yet: probed again");
            // someone else's data in a store Sūci has not written, and FROM ignored: refused all the same
            org.apache.jena.system.Txn.executeWrite(e.dataset, () -> e.dataset.add(org.apache.jena.graph.NodeFactory.createURI("urn:other"),
                    org.apache.jena.graph.NodeFactory.createURI("urn:s"), org.apache.jena.graph.NodeFactory.createURI("urn:p"),
                    org.apache.jena.graph.NodeFactory.createLiteralString("other")));
            e.ignoresFrom = true;
            assertEquals(SparqlReader.IGNORES_DATASET, assertThrows(GraphException.class, () -> rows(s)).getMessage());
        }
    }

    @Test
    void theBookkeepingGraphIsNeverDropped() {
        var ex = assertThrows(GraphException.class, () -> SparqlWriter.update(List.of(new GraphChange.DropGraph("d",
                new Term.Iri(SparqlWriter.STATE), "x")), 2, 1));
        assertEquals(GraphException.Kind.INVALID, ex.kind());
    }

    @Test
    void anUpdateCutByTheClientIsUnavailable() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint()) {
            Map<String, String> o = PluginStores.options(e);
            o.put("write-timeout-ms", "200");
            e.updateDelayMs = 1_500;
            try (GraphStore s = new SparqlProvider().open(o, null)) {
                var ex = assertThrows(GraphException.class, () -> s.writer().apply(List.of(new GraphChange.AddQuads("a",
                        List.of(new Quad(VISIBLE, new Term.Iri("http://ex.org/a"), P, Term.Literal.of("x"))))), new GraphPosition(1), 1));
                assertEquals(GraphException.Kind.UNAVAILABLE, ex.kind());
                assertTrue(ex.getMessage().matches("[^\\n]*\\.$"), ex.getMessage());
            }
        }
    }

    @Test
    void anotherMachineIsReachedOnlyOverHttpsUnlessPlainHttpIsAllowedAndNeverWithCredentials() {
        Map<String, String> o = SparqlSettingsTest.base();
        o.put("query-endpoint", "http://store.example:3030/ds/query");
        assertTrue(SparqlSettingsTest.refused(o).contains("allow-plain-http"));
        o.put("allow-plain-http", "true");
        assertTrue(SparqlSettings.of(o).allowPlainHttp());
        o.put("bearer-token", "tok");
        assertTrue(SparqlSettingsTest.refused(o).contains("credentials only over https"));
        o.remove("bearer-token");
        o.put("allow-plain-http", "maybe");
        SparqlSettingsTest.refused(o);
        Map<String, String> local = SparqlSettingsTest.base();
        local.put("query-endpoint", "http://127.0.0.1:3030/ds/query");
        local.put("update-endpoint", "http://[::1]:3030/ds/update");
        assertFalse(SparqlSettings.of(local).allowPlainHttp());
    }

    @Test
    void onlyARealLoopbackAddressIsThisMachine() {
        for (String h : List.of("localhost", "127.0.0.1", "127.1.2.3", "127.255.255.255", "[::1]", "::1", "LOCALHOST")) {
            assertTrue(SparqlSettings.loopback(h), h);
        }
        for (String h : List.of("127.0.0.1.evil.example", "127.evil.example", "127.0.0.256", "127.0.0", "127.0.0.1.", "1127.0.0.1",
                "128.0.0.1", "localhost.evil.example", "[::2]", "127.0.0.01x", "")) {
            assertFalse(SparqlSettings.loopback(h), h);
        }
        Map<String, String> o = SparqlSettingsTest.base();
        o.put("query-endpoint", "http://127.0.0.1.evil.example:3030/ds/query");
        o.put("username", "suci");
        o.put("password", "pw-value");
        assertFalse(SparqlSettingsTest.refused(o).contains("pw-value"));
    }

    private static List<Map<String, Term>> rows(GraphStore s) {
        List<Map<String, Term>> out = new java.util.ArrayList<>();
        try (var sol = s.reader().select(SparqlParser.parse(ALL).plan(), visibleOnly(), QueryLimits.DEFAULT)) {
            sol.forEachRemaining(out::add);
        }
        return out;
    }
}
