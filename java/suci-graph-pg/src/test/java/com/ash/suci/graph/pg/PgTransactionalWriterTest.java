// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.kit.Oracle;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.model.TermIds;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.query.SparqlParser;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The writer: concurrent writers of shared terms, a forced id collision, idempotent changes, Edition graphs from their cards, drops. */
class PgTransactionalWriterTest {

    static final String EX = "http://ex.org/";
    static final Term.Iri INTEGER = new Term.Iri("http://www.w3.org/2001/XMLSchema#integer");
    static GraphTestDatabase db;
    static PgTransactionalWriter writer;
    static PgGraphReader reader;
    static final Instant LATER = Instant.parse("2100-01-01T00:00:00Z");
    // reference data of the Domain KG w at ou=W (the writer writes no Shelf graphs since Sprint 13); every tier, so nothing is filtered
    static final GraphScope ALL = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), LATER, LATER,
            java.util.EnumSet.allOf(GraphTier.class), null), LATER, "writer-test", null);

    @BeforeAll
    static void open() throws SQLException {
        db = GraphTestDatabase.create(12);
        try (Connection c = db.ds.getConnection()) {
            GraphTestDatabase.domainKg(c, "w", CallNumber.parse("ou=W,o=Bank"));
        }
        writer = new PgTransactionalWriter(db.ds);
        reader = new PgGraphReader(db.ds);
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static GraphPosition write(GraphChange... changes) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            for (GraphChange ch : changes) {
                if (ch instanceof GraphChange.CreateGraph g && g.tier() != GraphTier.EDITION) {
                    PgTransactionalWriter.place(c, g.graph(), g.tier(), CallNumber.parse("ou=W,o=Bank"));
                }
            }
            GraphPosition p = writer.apply(c, List.of(changes));
            c.commit();
            return p;
        }
    }

    static long count(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static Long idOf(Term t) throws SQLException {
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT term_id FROM rdf_terms WHERE term_hash = ?")) {
            ps.setBytes(1, TermIds.hash(t));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    @Test
    void concurrentWritersOfOverlappingTermsDoNotDeadlock() throws Exception {
        List<Term> pool = new ArrayList<>();
        for (int k = 0; k < 30; k++) {
            pool.add(new Term.Iri(EX + "shared" + k));
        }
        for (int k = 0; k < 20; k++) {
            pool.add(new Term.Literal(Integer.toString(k), INTEGER, null));
            pool.add(new Term.Literal("word" + k, Term.Literal.LANG_STRING, "en"));
        }
        int threads = 8;
        int each = 15;
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        List<Future<Integer>> done = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int thread = t;
            done.add(ex.submit(() -> {
                Random r = new Random(thread);
                int quads = 0;
                for (int i = 0; i < each; i++) {
                    Term.Iri g = new Term.Iri("urn:kg:w/concurrent:" + thread + ":" + i);
                    Set<Quad> qs = new HashSet<>();
                    while (qs.size() < 40) {
                        Term s = pool.get(r.nextInt(30));
                        Term.Iri p = new Term.Iri(EX + "p" + r.nextInt(5));
                        qs.add(new Quad(g, s, p, pool.get(r.nextInt(pool.size()))));
                    }
                    List<Quad> shuffled = new ArrayList<>(qs);
                    Collections.shuffle(shuffled, r);
                    write(new GraphChange.CreateGraph("concurrent-" + thread + "-" + i, g, GraphTier.DOMAIN, shuffled));
                    quads += qs.size();
                }
                return quads;
            }));
        }
        int total = 0;
        for (Future<Integer> f : done) {
            total += f.get(5, TimeUnit.MINUTES);           // a deadlock surfaces here as an exception from PostgreSQL (40P01)
        }
        ex.shutdown();
        assertEquals(total, count("SELECT count(*) FROM rdf_quads q JOIN rdf_graphs g ON g.graph_id = q.g WHERE g.iri LIKE 'urn:kg:w/concurrent:%'"));
        for (Term t : pool) {
            assertNotNull(idOf(t), "every shared term is in the dictionary once: " + t);
        }
        assertEquals(0, count("SELECT count(*) FROM (SELECT term_hash FROM rdf_terms GROUP BY term_hash HAVING count(*) > 1) d"));
    }

    @Test
    void aCollisionTakesAnIdFromTheNegativeRangeAndTheHashDecides() throws Exception {
        Term.Iri victim = new Term.Iri(EX + "collides");
        long computed = TermIds.id(victim);
        byte[] fakeHash = new byte[16];
        new SecureRandom().nextBytes(fakeHash);
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO rdf_terms (term_id, kind, lexical, term_hash) VALUES (?, 1, 'urn:fake:squatter', ?)")) {
            ps.setLong(1, computed);
            ps.setBytes(2, fakeHash);
            ps.executeUpdate();
        }
        Term.Iri g1 = new Term.Iri("urn:kg:w/collision:1");
        Term.Iri g2 = new Term.Iri("urn:kg:w/collision:2");
        write(new GraphChange.CreateGraph("collision-1", g1, GraphTier.DOMAIN, List.of(
                new Quad(g1, victim, new Term.Iri(EX + "name"), Term.Literal.of("victim")),
                new Quad(g1, new Term.Iri(EX + "other"), new Term.Iri(EX + "points"), victim))));
        Long id = idOf(victim);
        assertNotNull(id);
        assertTrue(id < 0, "the newcomer took a collision id: " + id);
        write(new GraphChange.CreateGraph("collision-2", g2, GraphTier.DOMAIN, List.of(new Quad(g2, victim, new Term.Iri(EX + "again"), victim))));
        assertEquals(id, idOf(victim), "a second writer finds it by hash, and takes no other id");
        assertEquals(1, count("SELECT count(*) FROM rdf_terms WHERE term_id = " + computed + " AND lexical = 'urn:fake:squatter'"), "the squatter is untouched");
        String q = "PREFIX ex: <" + EX + "> SELECT ?n ?o WHERE { <" + victim.value() + "> ex:name ?n . ?o ex:points <" + victim.value() + "> }";
        var rows = Oracle.rows(reader.select(SparqlParser.parse(q).plan(), ALL, QueryLimits.DEFAULT));
        assertEquals(1, rows.size());
        assertEquals(Term.Literal.of("victim"), rows.getFirst().get("n"));
        var back = Oracle.rows(reader.select(SparqlParser.parse("PREFIX ex: <" + EX + "> SELECT ?v WHERE { ?v ex:again ?v }").plan(), ALL,
                QueryLimits.DEFAULT));
        assertEquals(victim, back.getFirst().get("v"), "decoded through its collision id");
    }

    @Test
    void aChangeAppliedTwiceHasTheEffectOfOnce() throws Exception {
        Term.Iri g = new Term.Iri("urn:kg:w/idempotent");
        GraphChange.CreateGraph ch = new GraphChange.CreateGraph("idem-1", g, GraphTier.DOMAIN, List.of(
                new Quad(g, new Term.Iri(EX + "a"), new Term.Iri(EX + "b"), Term.Literal.of("c"))));
        GraphPosition first = write(ch);
        GraphPosition second = write(ch);
        assertEquals(first, second, "the same outbox position");
        assertEquals(1, count("SELECT count(*) FROM graph_outbox WHERE change_id = 'idem-1'"));
        assertEquals(1, count("SELECT count(*) FROM rdf_quads q JOIN rdf_graphs r ON r.graph_id = q.g WHERE r.iri = 'urn:kg:w/idempotent'"));
    }

    @Test
    void anEditionGraphIsPlacedByItsCardFromItsCommitTimeAndDroppedWhenShredded() throws Exception {
        CatalogFixture fx = new CatalogFixture(db.ds);
        CallNumber lib = CallNumber.parse("o=Writer");
        fx.node(lib, NodeType.LIBRARY);
        fx.node(lib.child("ou", "W"), NodeType.WING);
        fx.node(lib.child("ou", "W").child("ou", "S"), NodeType.STACK);
        String vol = fx.node(lib.child("ou", "W").child("ou", "S").child("cn", "Doc"), NodeType.VOLUME);
        Instant committed = Instant.parse("2026-03-01T12:00:00Z");
        CatalogFixture.Card card = fx.card(vol, 1, committed, null, null);
        fx.event(card, "PUBLISHED", committed.plusSeconds(1));
        Term.Iri g = new Term.Iri(card.graphIri);
        write(new GraphChange.CreateGraph("edition-graph:" + card.cardId, g, GraphTier.EDITION, List.of(
                new Quad(g, g, new Term.Iri(EX + "title"), Term.Literal.of("Doc")))));
        assertEquals(1, count("SELECT count(*) FROM rdf_graphs WHERE iri = '" + g.value() + "' AND tier = 'EDITION' AND card_id = '" + card.cardId
                + "' AND ltree_path = 'Writer.W.S.Doc'"));
        assertEquals(1, count("SELECT count(*) FROM rdf_quads q JOIN rdf_graphs r ON r.graph_id = q.g WHERE r.iri = '" + g.value()
                + "' AND q.tx_from = '" + committed + "'::timestamptz"));
        GraphScope reading = new GraphScope(new GraphScope.Rule.Subtrees(List.of(lib), List.of(), LATER, LATER), LATER, "w", null);
        assertEquals(1, reader.graph(g, reading).count());
        assertThrows(GraphException.class, () -> write(new GraphChange.CreateGraph("edition-graph:again", g, GraphTier.EDITION, List.of())),
                "written once");
        assertThrows(GraphException.class, () -> write(new GraphChange.AddQuads("add-to-edition", List.of(
                new Quad(g, g, new Term.Iri(EX + "x"), Term.Literal.of("y"))))), "never changed");

        write(new GraphChange.DropGraph("drop-graph:" + g.value(), g, "shredded"));
        assertEquals(0, count("SELECT count(*) FROM rdf_quads q JOIN rdf_graphs r ON r.graph_id = q.g WHERE r.iri = '" + g.value() + "'"));
        assertEquals(1, count("SELECT count(*) FROM rdf_graphs WHERE iri = '" + g.value() + "' AND dropped_at IS NOT NULL"));
        assertEquals(0, reader.graph(g, reading).count());
        assertEquals(1, count("SELECT count(*) FROM graph_outbox WHERE change_id = 'drop-graph:" + g.value() + "' AND kind = 'DROP_GRAPH'"));
        write(new GraphChange.DropGraph("drop-graph:urn:dn:never", new Term.Iri("urn:dn:never"), "shredded before its graph step"));
        assertEquals(1, count("SELECT count(*) FROM graph_outbox WHERE change_id = 'drop-graph:urn:dn:never'"), "recorded, and nothing to drop");
    }

    @Test
    void theSameChangeTwiceIsOneWriteAndAGraphWhoseCardWasRemovedUnderneathIsMovedAside() throws Exception {
        CatalogFixture fx = new CatalogFixture(db.ds);
        CallNumber lib = CallNumber.parse("o=Orphan");
        fx.node(lib, NodeType.LIBRARY);
        fx.node(lib.child("ou", "W"), NodeType.WING);
        fx.node(lib.child("ou", "W").child("ou", "S"), NodeType.STACK);
        String vol = fx.node(lib.child("ou", "W").child("ou", "S").child("cn", "Doc"), NodeType.VOLUME);
        Instant committed = Instant.parse("2026-04-01T12:00:00Z");
        CatalogFixture.Card first = fx.card(vol, 1, committed, null, null);
        Term.Iri g = new Term.Iri(first.graphIri);
        GraphChange once = new GraphChange.CreateGraph("edition-graph:" + first.cardId, g, GraphTier.EDITION,
                List.of(new Quad(g, g, new Term.Iri(EX + "title"), Term.Literal.of("First"))));
        GraphPosition p1 = write(once);
        GraphPosition p2 = write(once);                              // a retry after the step committed but before it was told so
        assertEquals(p1, p2);
        assertEquals(1, count("SELECT count(*) FROM graph_outbox WHERE change_id = 'edition-graph:" + first.cardId + "'"));
        assertEquals(1, count("SELECT count(*) FROM rdf_quads q JOIN rdf_graphs r ON r.graph_id = q.g WHERE r.iri = '" + g.value() + "'"));

        // a live card's graph is never written a second way
        assertThrows(GraphException.class, () -> write(new GraphChange.CreateGraph("edition-graph:" + first.cardId + ":other", g, GraphTier.EDITION,
                List.of(new Quad(g, g, new Term.Iri(EX + "title"), Term.Literal.of("Other"))))), "written once");

        // a DBA removes the card with every foreign key off; the Edition number is taken again by a new card
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("SET session_replication_role = replica");
            st.execute("DELETE FROM catalog_cards WHERE card_id = '" + first.cardId + "'");
            st.execute("SET session_replication_role = origin");     // the connection goes back to the pool
        }
        CatalogFixture.Card again = fx.card(vol, 1, committed.plusSeconds(120), null, null);
        assertEquals(g.value(), again.graphIri);
        write(new GraphChange.CreateGraph("edition-graph:" + again.cardId, g, GraphTier.EDITION,
                List.of(new Quad(g, g, new Term.Iri(EX + "title"), Term.Literal.of("Again")))));
        assertEquals(1, count("SELECT count(*) FROM rdf_graphs WHERE iri = '" + g.value() + "' AND card_id = '" + again.cardId + "'"));
        assertEquals(1, count("SELECT count(*) FROM rdf_graphs WHERE iri LIKE '" + g.value() + "#orphaned-%' AND card_id = '" + first.cardId
                + "' AND dropped_at IS NOT NULL"), "the old row is kept as evidence");
        assertEquals(1, count("SELECT count(*) FROM rdf_quads q JOIN rdf_graphs r ON r.graph_id = q.g WHERE r.iri = '" + g.value() + "'"));
        assertEquals(0, count("SELECT count(*) FROM rdf_quads q JOIN rdf_graphs r ON r.graph_id = q.g WHERE r.iri LIKE '" + g.value() + "#%'"));
    }

    @Test
    void blankNodesAreKeptApartPerGraph() throws Exception {
        Term.Iri g1 = new Term.Iri("urn:kg:w/blank:1");
        Term.Iri g2 = new Term.Iri("urn:kg:w/blank:2");
        Term.BlankNode b = new Term.BlankNode("b0");
        write(new GraphChange.CreateGraph("blank-1", g1, GraphTier.DOMAIN, List.of(new Quad(g1, new Term.Iri(EX + "x"), new Term.Iri(EX + "addr"), b))),
                new GraphChange.CreateGraph("blank-2", g2, GraphTier.DOMAIN, List.of(new Quad(g2, b, new Term.Iri(EX + "city"), Term.Literal.of("Oslo")))));
        String q = "PREFIX ex: <" + EX + "> SELECT ?c WHERE { ex:x ex:addr ?a . ?a ex:city ?c }";
        assertEquals(0, Oracle.rows(reader.select(SparqlParser.parse(q).plan(), ALL, QueryLimits.DEFAULT)).size(), "_:b0 in two graphs is two nodes");
    }

    /** The relay's decoding (suci-app OutboxBodies.decode), restated: the writer's bodies must read back as the change written. */
    static String body(String changeId) throws Exception {
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT body FROM graph_outbox WHERE change_id = ?")) {
            ps.setString(1, changeId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                try (var gz = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(rs.getBytes(1)))) {
                    return new String(gz.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                }
            }
        }
    }

    @Test
    void outboxBodiesReadBackAsTheRelayReadsThem() throws Exception {
        Term.Iri g = new Term.Iri("urn:kg:w/body");
        List<Quad> quads = List.of(
                new Quad(g, new Term.BlankNode("b-1"), new Term.Iri(EX + "text"), new Term.Literal("line \"one\"\n\ttwo \\ é ☃", Term.Literal.XSD_STRING, null)),
                new Quad(g, new Term.Iri(EX + "a"), new Term.Iri(EX + "label"), new Term.Literal("Bonjour", Term.Literal.LANG_STRING, "fr-ca")),
                new Quad(g, new Term.Iri(EX + "a"), new Term.Iri(EX + "n"), new Term.Literal("42", INTEGER, null)),
                new Quad(g, new Term.Iri(EX + "a"), new Term.Iri(EX + "to"), new Term.BlankNode("b-1")));
        write(new GraphChange.CreateGraph("body-1", g, GraphTier.DOMAIN, quads));
        List<Quad> back = new ArrayList<>();
        org.apache.jena.riot.RDFParser.create().source(new java.io.ByteArrayInputStream(body("body-1").getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .lang(org.apache.jena.riot.Lang.NQUADS).labelToNode(org.apache.jena.riot.lang.LabelToNode.createUseLabelEncoded()).build()
                .parse(new org.apache.jena.riot.system.StreamRDFBase() {
                    @Override
                    public void quad(org.apache.jena.sparql.core.Quad q) {
                        back.add(new Quad((Term.Iri) com.ash.suci.query.JenaTerms.term(q.getGraph()), com.ash.suci.query.JenaTerms.term(q.getSubject()),
                                (Term.Iri) com.ash.suci.query.JenaTerms.term(q.getPredicate()), com.ash.suci.query.JenaTerms.term(q.getObject())));
                    }
                });
        assertEquals(new HashSet<>(quads), new HashSet<>(back), "the change exactly, blank labels as written");
        write(new GraphChange.DropGraph("drop-graph:" + g.value(), g, "shredded"));
        assertEquals("# drop: shredded\n", body("drop-graph:" + g.value()));
    }

    @Test
    void anEmptyOrMultiGraphQuadChangeIsRefusedAndRecordsNothing() throws Exception {
        Term.Iri a = new Term.Iri("urn:kg:w/one");
        Term.Iri b = new Term.Iri("urn:kg:w/two");
        write(new GraphChange.CreateGraph("mk-one", a, GraphTier.DOMAIN, List.of()), new GraphChange.CreateGraph("mk-two", b, GraphTier.DOMAIN, List.of()));   // the writer does not depend on tier
        long outbox = count("SELECT count(*) FROM graph_outbox");
        Quad inA = new Quad(a, new Term.Iri(EX + "s"), new Term.Iri(EX + "p"), Term.Literal.of("a"));
        Quad inB = new Quad(b, new Term.Iri(EX + "s"), new Term.Iri(EX + "p"), Term.Literal.of("b"));
        for (GraphChange bad : List.of(new GraphChange.AddQuads("empty-add", List.of()), new GraphChange.RemoveQuads("empty-rm", List.of()),
                new GraphChange.AddQuads("two-add", List.of(inA, inB)), new GraphChange.RemoveQuads("two-rm", List.of(inA, inB)))) {
            GraphException e = assertThrows(GraphException.class, () -> write(bad), bad.changeId());
            assertEquals(GraphException.Kind.INVALID, e.kind());
            assertTrue(e.getMessage().matches("[A-Z][^.]*\\."), "one sentence: " + e.getMessage());
        }
        assertEquals(outbox, count("SELECT count(*) FROM graph_outbox"), "nothing reached the outbox");
        write(new GraphChange.AddQuads("one-add", List.of(inA)));
        assertEquals(1, count("SELECT count(*) FROM graph_outbox WHERE change_id = 'one-add' AND graph_iri = 'urn:kg:w/one'"));
    }
}
