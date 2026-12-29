// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.kit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.query.ScopedGraphReader;
import com.ash.suci.query.SparqlParser;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The scoped reader (Sprint 12 foundation): a store behind it never sees a subtree rule, only the expanded graphs and a plan rewritten to
 * them; a graph outside the scope is never asked for; a scope over too many graphs is refused before the store is asked.
 */
class ScopedGraphReaderTest {

    static final List<Quad> QUADS = Oracle.trig(KitCases.DATA);
    static final Term.Iri G1 = new Term.Iri("urn:kg:g1");
    static final Term.Iri G4 = new Term.Iri("urn:kg:g4");
    static final Instant NOW = Instant.now();
    static final GraphScope SUBTREE = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), NOW, NOW),
            NOW, "reader-1", "tok");

    @Test
    void theStoreSeesOnlyGraphsAndARewrittenPlan() {
        UnscopedJenaReader store = new UnscopedJenaReader(QUADS);
        List<GraphScope.Rule.Subtrees> expanded = new ArrayList<>();
        ScopedGraphReader reader = new ScopedGraphReader(store, (rule, max) -> {
            expanded.add(rule);
            assertEquals(7, max);
            return new GraphScope.Rule.Graphs(Set.of(G1));
        }, 7);
        String q = KitCases.PREFIXES + "SELECT ?s WHERE { ?s a ex:Person }";
        List<Map<String, Term>> rows = Oracle.rows(reader.select(SparqlParser.parse(q).plan(), SUBTREE, QueryLimits.DEFAULT));
        assertEquals(new Oracle(QUADS.stream().filter(x -> x.graph().equals(G1)).toList()).select(q).size(), rows.size(), "g1's people only");
        assertEquals(1, expanded.size());
        GraphScope given = store.seen.getFirst();
        assertInstanceOf(GraphScope.Rule.Graphs.class, given.rule(), "never a subtree rule");
        assertEquals(Set.of(G1), given.graphs());
        assertEquals("reader-1", given.principal());
        assertEquals(null, given.token(), "the token named the subtree form");
        assertTrue(reader.ask(SparqlParser.parse(KitCases.PREFIXES + "ASK { ex:alice a ex:Person }").plan(), SUBTREE, QueryLimits.DEFAULT));
        assertEquals(false, reader.ask(SparqlParser.parse(KitCases.PREFIXES + "ASK { ex:eve a ex:Person }").plan(), SUBTREE, QueryLimits.DEFAULT),
                "eve is in g4, outside the scope, though the store holds her");
    }

    @Test
    void aGraphOutsideTheScopeIsNeverAskedFor() {
        UnscopedJenaReader store = new UnscopedJenaReader(QUADS);
        ScopedGraphReader reader = new ScopedGraphReader(store, (rule, max) -> new GraphScope.Rule.Graphs(Set.of(G1)), 10);
        assertEquals(0, reader.graph(G4, SUBTREE).count());
        assertEquals(0, reader.graph(new Term.Iri("urn:kg:nowhere"), SUBTREE).count(), "as a graph that does not exist");
        assertEquals(List.of(), store.seen, "the store was not asked");
        assertTrue(reader.graph(G1, SUBTREE).count() > 0);
    }

    @Test
    void tooManyGraphsAndNoScopeAreRefusedBeforeTheStoreIsAsked() {
        UnscopedJenaReader store = new UnscopedJenaReader(QUADS);
        ScopedGraphReader reader = new ScopedGraphReader(store, (rule, max) -> {
            throw new GraphException(GraphException.Kind.UNSUPPORTED, "Your scope covers too many graphs for this graph store; narrow it with under.");
        }, 1);
        var plan = SparqlParser.parse(KitCases.PREFIXES + "SELECT ?s WHERE { ?s ?p ?o }").plan();
        assertThrows(GraphException.class, () -> reader.select(plan, SUBTREE, QueryLimits.DEFAULT));
        GraphScope two = new GraphScope(Set.of(G1, G4), NOW, "reader-1", null);
        GraphException e = assertThrows(GraphException.class, () -> reader.select(plan, two, QueryLimits.DEFAULT));
        assertEquals("Your scope covers too many graphs for this graph store; narrow it with under.", e.getMessage());
        assertEquals(GraphException.Kind.UNSCOPED, assertThrows(GraphException.class, () -> reader.select(plan, null, QueryLimits.DEFAULT)).kind());
        assertEquals(List.of(), store.seen);
    }
}
