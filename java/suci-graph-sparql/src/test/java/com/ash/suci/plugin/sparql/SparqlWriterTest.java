// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The plugin's writer: one update request per batch, fenced by the lease's token inside the store, the position recorded with it, replays
 * skipped, a dropped graph gone (so a shred is confirmed at the drop's position), and the bookkeeping graph out of every scope.
 */
class SparqlWriterTest {

    static final Term.Iri G = new Term.Iri("urn:kg:w");
    static final Term.Iri E = new Term.Iri("urn:dn:edition-1");
    static final Term.Iri P = new Term.Iri("http://ex.org/p");

    static Quad q(Term.Iri g, String s, Term o) {
        return new Quad(g, new Term.Iri("http://ex.org/" + s), P, o);
    }

    static Set<String> statements(GraphStore s, Term.Iri g) {
        return s.reader().graph(g, new GraphScope(Set.of(g), Instant.now(), "t", null)).map(x -> x.subject() + " " + x.object())
                .collect(Collectors.toSet());
    }

    @Test
    void aBatchIsAppliedWithItsPositionAndAStaleTokenChangesNothing() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint(); GraphStore s = PluginStores.open(e)) {
            assertEquals(GraphPosition.ZERO, s.position(), "a store never written is at zero");
            int before = e.updates.get();
            s.writer().apply(List.of(new GraphChange.CreateGraph("c1", E, GraphTier.EDITION, List.of(q(E, "a", Term.Literal.of("x")))),
                    new GraphChange.AddQuads("c2", List.of(q(G, "b", Term.Literal.of("y"))))), new GraphPosition(7), 5);
            assertEquals(before + 1, e.updates.get(), "one update request: one transaction");
            assertEquals(new GraphPosition(7), s.position());
            assertEquals(1, statements(s, E).size());

            var fenced = assertThrows(GraphException.class, () -> s.writer().apply(List.of(new GraphChange.AddQuads("c3",
                    List.of(q(G, "stale", Term.Literal.of("z"))))), new GraphPosition(9), 4));
            assertEquals(GraphException.Kind.FENCED, fenced.kind());
            assertEquals(new GraphPosition(7), s.position());
            assertEquals(Set.of("Iri[value=http://ex.org/b] " + Term.Literal.of("y")), statements(s, G), "the stale holder wrote nothing");
        }
    }

    @Test
    void aStaleHolderThatGetsPastTheFirstCheckStillChangesNothing() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint(); GraphStore s = PluginStores.open(e)) {
            s.writer().apply(List.of(new GraphChange.AddQuads("c1", List.of(q(G, "a", Term.Literal.of("x"))))), new GraphPosition(1), 5);
            // the update a holder with token 4 would send, sent after a holder with token 5 took the store: every operation is conditional
            String stale = SparqlWriter.update(List.of(new GraphChange.DropGraph("d", G, "x"), new GraphChange.AddQuads("c2",
                    List.of(q(G, "stale", Term.Literal.of("z"))))), 9, 4);
            new SparqlHttp(SparqlSettings.of(PluginStores.options(e))).update(stale, java.time.Duration.ofSeconds(10));
            assertEquals(new GraphPosition(1), s.position());
            assertEquals(1, statements(s, G).size(), "neither the drop nor the add ran");
        }
    }

    @Test
    void aReplayIsSkippedAndAnOverlapEndsInTheSameState() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint(); GraphStore s = PluginStores.open(e)) {
            List<GraphChange> batch = List.of(new GraphChange.AddQuads("c1", List.of(q(G, "a", Term.Literal.of("x")))),
                    new GraphChange.RemoveQuads("c2", List.of(q(G, "a", Term.Literal.of("x")))),
                    new GraphChange.AddQuads("c3", List.of(q(G, "b", Term.Literal.of("y")))));
            s.writer().apply(batch, new GraphPosition(3), 1);
            int updates = e.updates.get();
            assertEquals(new GraphPosition(3), s.writer().apply(batch, new GraphPosition(3), 1));
            assertEquals(updates, e.updates.get(), "covered by the position: not sent");
            s.writer().apply(List.of(batch.get(1), batch.get(2), new GraphChange.AddQuads("c4", List.of(q(G, "c", Term.Literal.of("z"))))),
                    new GraphPosition(4), 2);
            assertEquals(2, statements(s, G).size());
            assertEquals(new GraphPosition(4), s.position());
        }
    }

    @Test
    void aDroppedGraphIsGoneAndTheShredIsConfirmedAtItsPosition() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint(); GraphStore s = PluginStores.open(e)) {
            s.writer().apply(List.of(new GraphChange.CreateGraph("c1", E, GraphTier.EDITION, List.of(q(E, "a", Term.Literal.of("canary-text"))))),
                    new GraphPosition(10), 1);
            s.writer().apply(List.of(new GraphChange.DropGraph("drop-graph:" + E.value(), E, "shredded")), new GraphPosition(11), 1);
            assertTrue(s.position().value() >= 11, "the store's position is at the drop's");
            assertEquals(Set.of(), statements(s, E));
            org.apache.jena.graph.Node any = org.apache.jena.graph.Node.ANY;
            assertEquals(0L, (long) org.apache.jena.system.Txn.calculateRead(e.dataset, () -> org.apache.jena.atlas.iterator.Iter.count(
                    e.dataset.find(org.apache.jena.graph.NodeFactory.createURI(E.value()), any, any, any))), "nothing of it is left in the store");
        }
    }

    @Test
    void blankNodesAreFreshPerChangeAndARetiredStatementOnABlankNodeIsRetired() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint(); GraphStore s = PluginStores.open(e)) {
            Term.BlankNode b = new Term.BlankNode("addr");
            s.writer().apply(List.of(new GraphChange.AddQuads("c1", List.of(new Quad(G, b, P, Term.Literal.of("Paris")),
                    new Quad(G, new Term.Iri("http://ex.org/alice"), P, b)))), new GraphPosition(1), 1);
            Set<Term> subjects = s.reader().graph(G, new GraphScope(Set.of(G), Instant.now(), "t", null)).filter(x -> x.object() instanceof Term.Literal)
                    .map(Quad::subject).collect(Collectors.toSet());
            Set<Term> objects = s.reader().graph(G, new GraphScope(Set.of(G), Instant.now(), "t", null)).filter(x -> x.object() instanceof Term.BlankNode)
                    .map(Quad::object).collect(Collectors.toSet());
            assertEquals(subjects, objects, "one label, one node, within the change");
            s.writer().apply(List.of(new GraphChange.RemoveQuads("c2", List.of(new Quad(G, b, P, Term.Literal.of("Paris"))))), new GraphPosition(2), 1);
            assertEquals(1, statements(s, G).size());
        }
    }

    @Test
    void theBookkeepingGraphIsNeitherWrittenByAChangeNorInAnyScope() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint(); GraphStore s = PluginStores.open(e)) {
            Term.Iri state = new Term.Iri(SparqlWriter.STATE);
            assertThrows(GraphException.class, () -> s.writer().apply(List.of(new GraphChange.AddQuads("x", List.of(q(state, "a", Term.Literal.of("1"))))),
                    new GraphPosition(1), 1));
            s.writer().apply(List.of(new GraphChange.AddQuads("c1", List.of(q(G, "a", Term.Literal.of("x"))))), new GraphPosition(1), 1);
            var rows = com.ash.suci.graph.kit.Oracle.rows(PluginStores.reader(s, Set.of(G)).select(com.ash.suci.query.SparqlParser.parse(
                    "SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }").plan(), PluginStores.subtreeScope(), com.ash.suci.graph.spi.QueryLimits.DEFAULT));
            assertEquals(1, rows.size(), "only the scope's graph: " + rows);
        }
    }

    @Test
    void clearingNeedsTheProvidersNameAndStartsFromZero() throws Exception {
        try (MiniSparqlEndpoint e = new MiniSparqlEndpoint(); GraphStore s = PluginStores.open(e)) {
            s.writer().apply(List.of(new GraphChange.AddQuads("c1", List.of(q(G, "a", Term.Literal.of("x"))))), new GraphPosition(3), 1);
            assertThrows(GraphException.class, () -> s.clear("yes"));
            s.clear("sparql");
            assertEquals(GraphPosition.ZERO, s.position());
            assertEquals(Set.of(), statements(s, G));
        }
    }
}
