// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.kit.KitCases;
import com.ash.suci.graph.kit.Oracle;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.query.ScopedGraphReader;
import com.ash.suci.query.SparqlParser;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The leakage expectations against the plugin (contract §4): the store holds every graph of the kit, the reader may see all but two
 * ({@code g4}, which alone holds {@code ex:eve}, and {@code g6}, the path graph), and through the server's scoped reader:
 * <ul>
 * <li>every kit case, SPARQL and property path, answers exactly what Jena answers over the visible graphs alone;</li>
 * <li>a hidden graph named as a constant answers as a graph that does not exist, and both still cost a round trip;</li>
 * <li>a hidden term answers as a term that does not exist;</li>
 * <li>the plugin refuses a plan with no graph and a subtree scope, and sends neither;</li>
 * <li>a scope over the store's limit is refused with the one scope sentence, which names no graph and gives no count.</li>
 * </ul>
 * A store's test class extends this and says which endpoint ({@link #endpoint}).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class LeakageExpectations {

    static final Term.Iri G4 = new Term.Iri("urn:kg:g4");
    static final Term.Iri G6 = new Term.Iri("urn:kg:g6");

    Endpoint endpoint;
    GraphStore store;
    ScopedGraphReader reader;
    Oracle visibleOnly;
    Set<Term.Iri> visible;

    abstract Endpoint endpoint() throws Exception;

    @BeforeAll
    void load() throws Exception {
        List<Quad> all = Oracle.trig(KitCases.PATH_DATA);
        Map<Term.Iri, List<Quad>> graphs = new LinkedHashMap<>();
        all.forEach(q -> graphs.computeIfAbsent(q.graph(), k -> new java.util.ArrayList<>()).add(q));
        endpoint = endpoint();
        store = PluginStores.open(endpoint);
        PluginStores.load(store, graphs);
        visible = new LinkedHashSet<>(graphs.keySet());
        visible.remove(G4);
        visible.remove(G6);
        visibleOnly = new Oracle(all.stream().filter(q -> visible.contains(q.graph())).toList());
        reader = PluginStores.reader(store, visible);
    }

    @AfterAll
    void close() {
        if (store != null) {
            store.close();
        }
        if (endpoint != null) {
            endpoint.close();
        }
    }

    Stream<Arguments> cases() {
        Map<String, String> all = new LinkedHashMap<>(KitCases.CASES);
        KitCases.PATH_CASES.forEach((k, v) -> all.put("path: " + k, v));
        return all.entrySet().stream().map(e -> Arguments.of(e.getKey(), e.getValue()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void everyCaseAnswersWhatTheVisibleGraphsAloneAnswer(String name, String query) {
        String q = KitCases.PREFIXES + query;
        List<Map<String, Term>> expected = visibleOnly.select(q);
        List<Map<String, Term>> actual = Oracle.rows(reader.select(SparqlParser.parse(q).plan(), PluginStores.subtreeScope(), QueryLimits.DEFAULT));
        if (name.endsWith("#size")) {
            assertEquals(expected.size(), actual.size());
            return;
        }
        boolean ordered = query.contains("ORDER BY") && !query.contains("{ SELECT");
        assertEquals(Oracle.normal(expected, !ordered), Oracle.normal(actual, !ordered));
    }

    @Test
    void aHiddenGraphAnswersAsAGraphThatDoesNotExistAndStillCostsARoundTrip() {
        for (String body : List.of("SELECT * WHERE { GRAPH <urn:kg:g4> { ?s ?p ?o } }", "SELECT * WHERE { GRAPH <urn:kg:none> { ?s ?p ?o } }")) {
            int before = endpoint.requests();
            assertEquals(List.of(), select(body), body);
            if (before >= 0) {
                assertEquals(before + 1, endpoint.requests(), "one round trip, as for any graph: " + body);
            }
        }
        assertFalse(ask("ASK { GRAPH <urn:kg:g4> { ?s ?p ?o } }"));
        assertEquals(select("SELECT ?g WHERE { GRAPH ?g { ?s ?p ?o } }").stream().map(r -> r.get("g")).collect(Collectors.toSet()), visible,
                "GRAPH ?g ranges over the visible graphs only");
    }

    @Test
    void aHiddenTermAnswersAsATermThatDoesNotExist() {
        for (String term : List.of("ex:eve", "ex:nobody")) {
            assertEquals(List.of(), select("SELECT ?p ?o WHERE { " + term + " ?p ?o }"), term);
            assertEquals(List.of(), select("SELECT ?s WHERE { ?s ex:knows " + term + " }"), term);
            assertEquals(List.of(), select("SELECT ?x WHERE { ex:bob ex:knows+ ?x FILTER(?x = " + term + ") }"), term);
            assertFalse(ask("ASK { ?s ?p " + term + " }"), term);
        }
    }

    @Test
    void theStoreRefusesAPlanWithNoGraphAndASubtreeScopeAndSendsNeither() {
        GraphScope graphs = new GraphScope(visible, Instant.now(), "tester", null);
        QueryPlan noGraph = new QueryPlan.Project(new QueryPlan.Pattern(null, new Expr.Var("s"), new Expr.Var("p"), new Expr.Var("o")), List.of("s"));
        int before = endpoint.requests();
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class,
                () -> store.reader().select(noGraph, graphs, QueryLimits.DEFAULT)).kind());
        assertEquals(GraphException.Kind.UNSUPPORTED, assertThrows(GraphException.class,
                () -> store.reader().select(noGraph, PluginStores.subtreeScope(), QueryLimits.DEFAULT)).kind());
        assertThrows(GraphException.class, () -> store.reader().ask(noGraph, null, QueryLimits.DEFAULT));
        if (before >= 0) {
            assertEquals(before, endpoint.requests(), "nothing was sent");
        }
    }

    @Test
    void aScopeOverTheLimitIsRefusedWithTheScopeSentence() {
        Set<Term.Iri> many = new LinkedHashSet<>();
        for (int k = 0; k <= store.capabilities().maxScopeGraphs(); k++) {
            many.add(new Term.Iri("urn:dn:e" + k));
        }
        var e = assertThrows(GraphException.class, () -> PluginStores.reader(store, many).select(SparqlParser.parse("SELECT * WHERE { ?s ?p ?o }").plan(),
                PluginStores.subtreeScope(), QueryLimits.DEFAULT));
        assertEquals(SparqlReader.TOO_MANY, e.getMessage());
        var direct = assertThrows(GraphException.class, () -> store.reader().select(SparqlParser.parse("SELECT * WHERE { GRAPH <urn:dn:e1> { ?s ?p ?o } }")
                .plan(), new GraphScope(many, Instant.now(), "tester", null), QueryLimits.DEFAULT));
        assertEquals(SparqlReader.TOO_MANY, direct.getMessage(), "the plugin's own lock says the same");
    }

    @Test
    void aGraphOutsideTheScopeStreamsNothing() {
        GraphScope scope = PluginStores.subtreeScope();
        assertEquals(0, reader.graph(G4, scope).count());
        assertEquals(0, store.reader().graph(G4, new GraphScope(visible, Instant.now(), "tester", null)).count());
        assertTrue(reader.graph(new Term.Iri("urn:kg:g1"), scope).count() > 10);
    }

    List<Map<String, Term>> select(String body) {
        return Oracle.rows(reader.select(SparqlParser.parse(KitCases.PREFIXES + body).plan(), PluginStores.subtreeScope(), QueryLimits.DEFAULT));
    }

    boolean ask(String body) {
        return reader.ask(SparqlParser.parse(KitCases.PREFIXES + body).plan(), PluginStores.subtreeScope(), QueryLimits.DEFAULT);
    }
}
