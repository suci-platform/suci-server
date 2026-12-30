// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.kit.Oracle;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.query.SparqlParser;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The leak boundary. A random Directory tree holds Edition graphs (published, held, released, never published, expiring, shredded) and
 * domain graphs with history; random scopes (allowed subtrees, denied subtrees, some inside allowed ones, valid and known times) are
 * queried, and every answer must equal Jena's over only the graphs the scope admits, as decided by an independent model of the rules.
 * Then the named cases: graphs that must never appear.
 */
class PgGraphScopeTest {

    static final String EX = "http://ex.org/";
    static final long SEED = 20261219L;
    static final Duration DAY = Duration.ofDays(1);

    static GraphTestDatabase db;
    static PgGraphReader reader;
    static PgTransactionalWriter writer;
    static CatalogFixture fx;

    /** Every graph: its IRI, its ltree path, its card (Edition graphs) and its statements with their transaction-time intervals. */
    record Stmt(Quad quad, Instant from, Instant to) {
    }

    static final class G {
        final Term.Iri iri;
        final String path;
        final CatalogFixture.Card card;
        final List<Stmt> stmts = new ArrayList<>();

        G(Term.Iri iri, String path, CatalogFixture.Card card) {
            this.iri = iri;
            this.path = path;
            this.card = card;
        }
    }

    static final List<G> graphs = new ArrayList<>();
    static final List<CallNumber> nodes = new ArrayList<>();
    static final Map<String, String> volumeOf = new HashMap<>();        // volume node id -> ltree
    static Instant base;
    static Instant domainLoaded;
    static Instant domainChanged;
    static List<Instant> times;

    @BeforeAll
    static void build() throws Exception {
        db = GraphTestDatabase.create();
        reader = new PgGraphReader(db.ds);
        writer = new PgTransactionalWriter(db.ds);
        fx = new CatalogFixture(db.ds);
        Random r = new Random(SEED);
        base = Instant.parse("2026-01-01T00:00:00Z");

        CallNumber root = CallNumber.parse("o=Bank");
        fx.node(root, NodeType.LIBRARY);
        nodes.add(root);
        List<CallNumber> volumes = new ArrayList<>();
        for (int w = 0; w < 3; w++) {
            CallNumber wing = root.child("ou", "W" + w);
            fx.node(wing, NodeType.WING);
            nodes.add(wing);
            for (int s = 0; s < 2; s++) {
                CallNumber stack = wing.child("ou", "S" + s);
                fx.node(stack, NodeType.STACK);
                nodes.add(stack);
                for (int v = 0; v < 2; v++) {
                    CallNumber vol = stack.child("cn", "V" + v);
                    String id = fx.node(vol, NodeType.VOLUME);
                    volumeOf.put(id, vol.ltree());
                    nodes.add(vol);
                    volumes.add(vol);
                }
            }
        }
        // Editions: one to three per document, each with a random life
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            for (Map.Entry<String, String> vol : new java.util.TreeMap<>(volumeOf).entrySet()) {
                int n = 1 + r.nextInt(3);
                for (int v = 1; v <= n; v++) {
                    Instant committed = base.plus(DAY.multipliedBy(v * 20L + r.nextInt(5))).plusSeconds(r.nextInt(3600));
                    Instant expires = r.nextInt(7) == 0 ? committed.plus(DAY.multipliedBy(35)) : null;
                    Instant effective = r.nextInt(9) == 0 ? committed.plus(DAY.multipliedBy(3)) : null;
                    CatalogFixture.Card card = fx.card(vol.getKey(), v, committed, effective, expires);
                    int life = r.nextInt(20);
                    Instant hour = committed.plusSeconds(3600);
                    if (life < 13) {
                        fx.event(card, "PUBLISHED", hour);
                        if (life == 0) {
                            fx.event(card, "QUARANTINED", committed.plus(DAY.multipliedBy(30)));
                        } else if (life == 1) {
                            fx.event(card, "SHREDDED", committed.plus(DAY.multipliedBy(45)));
                        }
                    } else if (life < 17) {
                        fx.event(card, "QUARANTINED", hour);                         // held by the SHACL gate
                        if (life < 15) {
                            fx.event(card, "RELEASED", committed.plus(DAY.multipliedBy(10)));
                        }
                    }                                                                    // else never published
                    G g = new G(new Term.Iri(card.graphIri), vol.getValue(), card);
                    List<Quad> qs = randomQuads(r, g.iri, 5);
                    qs.add(marker(g.iri));
                    qs.forEach(q -> g.stmts.add(new Stmt(q, committed, null)));
                    graphs.add(g);
                    writer.apply(c, List.of(new GraphChange.CreateGraph("edition-graph:" + card.cardId, g.iri, GraphTier.EDITION, qs)));
                }
            }
            c.commit();
        }
        // domain graphs, placed anywhere, with history: loaded, then some statements retired and others added
        List<G> domain = new ArrayList<>();
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            for (int k = 0; k < 8; k++) {
                CallNumber at = nodes.get(r.nextInt(nodes.size()));
                G g = new G(new Term.Iri("urn:kg:d" + k), at.ltree(), null);
                List<Quad> qs = randomQuads(r, g.iri, 6);
                qs.add(marker(g.iri));
                GraphTestDatabase.domainKg(c, "d" + k, at);
                PgTransactionalWriter.place(c, g.iri, GraphTier.DOMAIN, at);
                writer.apply(c, List.of(new GraphChange.CreateGraph("create-" + g.iri.value(), g.iri, GraphTier.DOMAIN, qs)));
                domain.add(g);
                graphs.add(g);
                qs.forEach(q -> g.stmts.add(new Stmt(q, null, null)));
            }
            domainLoaded = now(c);
            c.commit();
        }
        domain.forEach(g -> g.stmts.replaceAll(s -> new Stmt(s.quad, domainLoaded, null)));
        Thread.sleep(20);
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            for (G g : domain) {
                List<Quad> gone = new ArrayList<>(g.stmts.subList(0, 2).stream().map(Stmt::quad).toList());
                List<Quad> added = randomQuads(r, g.iri, 2);
                added.removeIf(q -> g.stmts.stream().anyMatch(s -> s.quad.equals(q)));
                writer.apply(c, List.of(new GraphChange.RemoveQuads("rm-" + g.iri.value(), gone), new GraphChange.AddQuads("add-" + g.iri.value(), added)));
                for (Quad q : gone) {
                    g.stmts.replaceAll(s -> s.quad.equals(q) ? new Stmt(q, s.from, Instant.MAX) : s);
                }
                added.forEach(q -> g.stmts.add(new Stmt(q, Instant.MIN, null)));
            }
            domainChanged = now(c);
            c.commit();
        }
        for (G g : domain) {
            g.stmts.replaceAll(s -> new Stmt(s.quad, s.from == Instant.MIN ? domainChanged : s.from, s.to == Instant.MAX ? domainChanged : s.to));
        }
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("ANALYZE");
        }
        Instant between = domainLoaded.plus(Duration.between(domainLoaded, domainChanged).dividedBy(2));
        times = List.of(base.plus(DAY.multipliedBy(15)), base.plus(DAY.multipliedBy(25)), base.plus(DAY.multipliedBy(42)),
                base.plus(DAY.multipliedBy(58)), base.plus(DAY.multipliedBy(75)), between, domainChanged.plus(DAY));
    }

    static Instant now(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT now()")) {
            rs.next();
            return rs.getTimestamp(1).toInstant();
        }
    }

    static Quad marker(Term.Iri g) {
        return new Quad(g, new Term.Iri("urn:marker:" + g.value()), new Term.Iri(EX + "in"), Term.Literal.of(g.value()));
    }

    static List<Quad> randomQuads(Random r, Term.Iri g, int n) {
        Set<Quad> out = new java.util.LinkedHashSet<>();
        while (out.size() < n) {
            Term s = new Term.Iri(EX + "n" + r.nextInt(8));
            Term.Iri p = new Term.Iri(EX + "p" + r.nextInt(3));
            Term o = r.nextBoolean() ? new Term.Iri(EX + "n" + r.nextInt(8))
                    : new Term.Literal(Integer.toString(r.nextInt(5)), new Term.Iri("http://www.w3.org/2001/XMLSchema#integer"), null);
            out.add(new Quad(g, s, p, o));
        }
        return new ArrayList<>(out);
    }

    @AfterAll
    static void drop() throws Exception {
        if (db != null) {
            db.close();
        }
    }

    /** The graphs the rules admit, decided by the model (never by the provider). */
    static List<G> admitted(List<CallNumber> allowed, List<CallNumber> denied, Instant validAt, Instant knownAt) {
        List<G> out = new ArrayList<>();
        for (G g : graphs) {
            boolean in = allowed.stream().anyMatch(a -> CatalogFixture.under(g.path, a.ltree()))
                    && denied.stream().noneMatch(d -> CatalogFixture.under(g.path, d.ltree()));
            if (in && g.card != null) {
                CatalogFixture.Card seen = fx.readerEdition(g.card.volume, validAt, knownAt);
                in = seen == g.card;
            }
            if (in) {
                out.add(g);
            }
        }
        return out;
    }

    static List<Quad> visible(List<G> gs, Instant knownAt) {
        List<Quad> out = new ArrayList<>();
        for (G g : gs) {
            for (Stmt s : g.stmts) {
                if (!s.from.isAfter(knownAt) && (s.to == null || s.to.isAfter(knownAt))) {
                    out.add(s.quad);
                }
            }
        }
        return out;
    }

    static final String P = "PREFIX ex: <" + EX + ">\n";
    static final List<String> QUERIES = List.of(
            "SELECT ?s ?o WHERE { ?s ex:p0 ?o }",
            "SELECT ?a ?c WHERE { ?a ex:p0 ?b . ?b ex:p1 ?c }",
            "SELECT ?g ?s ?o WHERE { GRAPH ?g { ?s ex:p2 ?o } }",
            "SELECT ?s ?o ?x WHERE { ?s ex:p1 ?o OPTIONAL { ?o ex:p2 ?x } }",
            "SELECT ?s WHERE { { ?s ex:p0 ?o } UNION { ?s ex:p2 ?o } }",
            "SELECT ?m ?g WHERE { GRAPH ?g { ?m ex:in ?x } }",
            "SELECT ?s ?o WHERE { ?s ?p ?o FILTER(isLiteral(?o) && ?o > 1) }",
            "SELECT ?a ?g ?c WHERE { ?a ex:p1 ?b . GRAPH ?g { ?b ex:p0 ?c } }");

    @Test
    void everyAnswerEqualsTheOracleOverOnlyTheAdmittedGraphs() {
        Random r = new Random(SEED + 1);
        int checked = 0;
        int nonEmpty = 0;
        Set<String> shapes = new TreeSet<>();
        for (int round = 0; round < 80; round++) {
            List<CallNumber> allowed = new ArrayList<>();
            List<CallNumber> denied = new ArrayList<>();
            int na = 1 + r.nextInt(3);
            for (int k = 0; k < na; k++) {
                allowed.add(nodes.get(r.nextInt(nodes.size())));
            }
            int nd = r.nextInt(3);
            for (int k = 0; k < nd; k++) {
                // half the time a node below an allowed one: a denied subtree inside an allowed subtree
                CallNumber a = allowed.get(r.nextInt(allowed.size()));
                List<CallNumber> below = nodes.stream().filter(n -> !n.equals(a) && CatalogFixture.under(n.ltree(), a.ltree())).toList();
                denied.add(r.nextBoolean() && !below.isEmpty() ? below.get(r.nextInt(below.size())) : nodes.get(r.nextInt(nodes.size())));
            }
            Instant knownAt = times.get(r.nextInt(times.size()));
            Instant validAt = r.nextInt(4) == 0 ? times.get(r.nextInt(times.size())) : knownAt;
            GraphScope scope = new GraphScope(new GraphScope.Rule.Subtrees(allowed, denied, validAt, knownAt), knownAt, "prop", null);
            List<G> admitted = admitted(allowed, denied, validAt, knownAt);
            Oracle oracle = new Oracle(visible(admitted, knownAt));
            shapes.add(denied.stream().anyMatch(d -> allowed.stream().anyMatch(a -> !a.equals(d) && CatalogFixture.under(d.ltree(), a.ltree())))
                    ? "denied-inside-allowed" : "plain");
            for (String q : QUERIES) {
                List<Map<String, Term>> expected = oracle.select(P + q);
                List<Map<String, Term>> actual = Oracle.rows(reader.select(SparqlParser.parse(P + q).plan(), scope, QueryLimits.DEFAULT));
                assertEquals(Oracle.normal(expected, true), Oracle.normal(actual, true),
                        "round " + round + ", query " + q + ", allowed " + allowed + ", denied " + denied + ", valid " + validAt + ", known " + knownAt);
                checked++;
                if (!expected.isEmpty()) {
                    nonEmpty++;
                }
            }
        }
        assertEquals(80 * QUERIES.size(), checked);
        assertTrue(nonEmpty > checked / 2, "most answers are not empty: " + nonEmpty + " of " + checked);
        assertTrue(shapes.contains("denied-inside-allowed"), "a denied subtree inside an allowed one was tried");
        // the generator made every kind of Edition the rules hide
        Set<String> lives = fx.cards.stream().map(c -> c.events.stream().map(CatalogFixture.Event::kind).collect(Collectors.joining("+")))
                .collect(Collectors.toSet());
        assertTrue(lives.contains("") && lives.contains("QUARANTINED") && lives.contains("PUBLISHED+QUARANTINED")
                && lives.contains("PUBLISHED+SHREDDED") && lives.contains("QUARANTINED+RELEASED"), "lives: " + lives);
    }

    // ------------------------------------------------------------------------------------------------------------- named cases

    /** One Library built for the named cases; each graph carries a marker naming it. */
    @Test
    void hiddenGraphsNeverAppear() throws Exception {
        CallNumber lib = CallNumber.parse("o=Named");
        CallNumber allowedWing = lib.child("ou", "Allowed");
        CallNumber allowed = allowedWing;
        CallNumber shelf = allowedWing.child("ou", "Shelf");
        CallNumber denied = allowedWing.child("ou", "Denied");
        CallNumber siblingWing = lib.child("ou", "Sibling");
        CallNumber sibling = siblingWing.child("ou", "Shelf");
        fx.node(lib, NodeType.LIBRARY);
        fx.node(allowedWing, NodeType.WING);
        fx.node(shelf, NodeType.STACK);
        fx.node(denied, NodeType.STACK);
        fx.node(siblingWing, NodeType.WING);
        fx.node(sibling, NodeType.STACK);
        Instant t0 = Instant.parse("2026-06-01T00:00:00Z");
        Map<String, CatalogFixture.Card> cards = new LinkedHashMap<>();
        String pub = fx.node(shelf.child("cn", "Pub"), NodeType.VOLUME);
        cards.put("pub1", fx.card(pub, 1, t0, null, null));
        fx.event(cards.get("pub1"), "PUBLISHED", t0.plusSeconds(60));
        cards.put("held2", fx.card(pub, 2, t0.plus(DAY), null, null));
        fx.event(cards.get("held2"), "QUARANTINED", t0.plus(DAY).plusSeconds(60));
        cards.put("unpublished", fx.card(fx.node(shelf.child("cn", "Unpub"), NodeType.VOLUME), 1, t0, null, null));
        cards.put("expired", fx.card(fx.node(shelf.child("cn", "Expired"), NodeType.VOLUME), 1, t0, null, t0.plus(DAY.multipliedBy(5))));
        fx.event(cards.get("expired"), "PUBLISHED", t0.plusSeconds(60));
        cards.put("denied", fx.card(fx.node(denied.child("cn", "Secret"), NodeType.VOLUME), 1, t0, null, null));
        fx.event(cards.get("denied"), "PUBLISHED", t0.plusSeconds(60));
        cards.put("sibling", fx.card(fx.node(sibling.child("cn", "Other"), NodeType.VOLUME), 1, t0, null, null));
        fx.event(cards.get("sibling"), "PUBLISHED", t0.plusSeconds(60));
        cards.put("late", fx.card(fx.node(shelf.child("cn", "Late"), NodeType.VOLUME), 1, t0.plus(DAY.multipliedBy(20)), null, null));
        fx.event(cards.get("late"), "PUBLISHED", t0.plus(DAY.multipliedBy(20)).plusSeconds(60));
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            for (Map.Entry<String, CatalogFixture.Card> e : cards.entrySet()) {
                Term.Iri g = new Term.Iri(e.getValue().graphIri);
                writer.apply(c, List.of(new GraphChange.CreateGraph("named-" + e.getKey(), g, GraphTier.EDITION, List.of(
                        new Quad(g, new Term.Iri("urn:named:" + e.getKey()), new Term.Iri(EX + "in"), Term.Literal.of("named"))))));
            }
            c.commit();
        }
        String markers = P + "SELECT ?m WHERE { ?m ex:in \"named\" }";
        String inGraphs = P + "SELECT ?m ?g WHERE { GRAPH ?g { ?m ex:in \"named\" } }";
        Instant early = t0.plus(DAY.multipliedBy(10));
        Instant later = t0.plus(DAY.multipliedBy(30));
        GraphScope atEarly = new GraphScope(new GraphScope.Rule.Subtrees(List.of(allowed), List.of(denied), early, early), early, "named", null);
        GraphScope atLater = new GraphScope(new GraphScope.Rule.Subtrees(List.of(allowed), List.of(denied), early, later), later, "named", null);
        GraphScope expiredByThen = new GraphScope(new GraphScope.Rule.Subtrees(List.of(allowed), List.of(denied), later, later), later, "named", null);
        Instant beforeExpiry = t0.plus(DAY.multipliedBy(2));
        GraphScope notYetExpired = new GraphScope(new GraphScope.Rule.Subtrees(List.of(allowed), List.of(denied), beforeExpiry, early), early,
                "named", null);

        assertEquals(Set.of("urn:named:pub1"), seen(markers, atEarly),
                "held @2 leaves readers on @1; unpublished, expired, denied, sibling and not-yet-committed are hidden");
        assertEquals(Set.of("urn:named:pub1"), seen(inGraphs, atEarly));
        assertEquals(Set.of("urn:named:pub1", "urn:named:expired"), seen(markers, notYetExpired), "valid before its expiry, it is shown");
        assertEquals(Set.of("urn:named:pub1"), seen(markers, new GraphScope(new GraphScope.Rule.Subtrees(List.of(allowed), List.of(denied),
                later, early), early, "named", null)), "known earlier: late was not committed yet");
        assertEquals(Set.of("urn:named:pub1", "urn:named:late"), seen(markers, atLater), "known later: late is published");
        assertEquals(Set.of("urn:named:pub1", "urn:named:late"), seen(markers, expiredByThen));
        for (String hidden : List.of("held2", "unpublished", "denied", "sibling")) {
            for (GraphScope s : List.of(atEarly, atLater, expiredByThen, notYetExpired)) {
                assertFalse(reader.ask(SparqlParser.parse(P + "ASK { <urn:named:" + hidden + "> ?p ?o }").plan(), s, QueryLimits.DEFAULT), hidden);
                assertEquals(0, reader.graph(new Term.Iri(cards.get(hidden).graphIri), s).count(), hidden + " read whole");
            }
        }
        assertEquals(1, reader.graph(new Term.Iri(cards.get("pub1").graphIri), atEarly).count(), "an admitted graph is read whole");
        // the denied subtree itself, allowed alone, shows its graph: the deny above is what hid it
        GraphScope deniedOnly = new GraphScope(new GraphScope.Rule.Subtrees(List.of(denied), List.of(), early, early), early, "named", null);
        assertEquals(Set.of("urn:named:denied"), seen(markers, deniedOnly));
        // the Graphs form names exactly what it admits
        GraphScope named = new GraphScope(Set.of(new Term.Iri(cards.get("sibling").graphIri)), later, "named", null);
        assertEquals(Set.of("urn:named:sibling"), seen(markers, named));
        // naming a graph does not get round publication: a held, a never-published or a superseded Edition's graph stays invisible
        for (String hidden : List.of("held2", "unpublished")) {
            GraphScope byName = new GraphScope(Set.of(new Term.Iri(cards.get(hidden).graphIri)), later, "named", null);
            assertEquals(Set.of(), seen(markers, byName), hidden + " named explicitly");
            assertEquals(0, reader.graph(new Term.Iri(cards.get(hidden).graphIri), byName).count(), hidden + " named and read whole");
        }
        GraphScope bothOfPub = new GraphScope(Set.of(new Term.Iri(cards.get("pub1").graphIri), new Term.Iri(cards.get("held2").graphIri)), later,
                "named", null);
        assertEquals(Set.of("urn:named:pub1"), seen(markers, bothOfPub), "of a document's Editions named together, only the reader's is read");
        assertEquals(Set.of(), seen(markers, new GraphScope(Set.of(new Term.Iri(cards.get("late").graphIri)), early, "named", null)),
                "named, but not committed as of the scope's time");
    }

    /**
     * S14 §5, the Time Machine: as of any instant a reader sees the Edition the rule gave then only while it is still readable now. A quarantine
     * or a shred since hides it at every instant and does not bring back the Edition before it; a quarantine released since hides nothing.
     */
    @Test
    void anEditionWithdrawnSinceIsHiddenAtEveryInstant() throws Exception {
        CallNumber lib = CallNumber.parse("o=AsOf");
        CallNumber stack = lib.child("ou", "Docs");
        fx.node(lib, NodeType.LIBRARY);
        fx.node(stack, NodeType.STACK);
        Instant t0 = Instant.parse("2026-07-01T00:00:00Z");
        Map<String, CatalogFixture.Card> cards = new LinkedHashMap<>();
        String pub = fx.node(stack.child("cn", "Pub"), NodeType.VOLUME);
        cards.put("pub1", fx.card(pub, 1, t0, null, null));
        fx.event(cards.get("pub1"), "PUBLISHED", t0.plusSeconds(60));
        cards.put("pub2", fx.card(pub, 2, t0.plus(DAY), null, null));
        fx.event(cards.get("pub2"), "PUBLISHED", t0.plus(DAY).plusSeconds(60));
        fx.event(cards.get("pub2"), "QUARANTINED", t0.plus(DAY.multipliedBy(3)));          // never released
        String gone = fx.node(stack.child("cn", "Gone"), NodeType.VOLUME);
        cards.put("gone1", fx.card(gone, 1, t0, null, null));
        fx.event(cards.get("gone1"), "PUBLISHED", t0.plusSeconds(60));
        fx.event(cards.get("gone1"), "SHREDDED", t0.plus(DAY.multipliedBy(5)));
        String back = fx.node(stack.child("cn", "Back"), NodeType.VOLUME);
        cards.put("back1", fx.card(back, 1, t0, null, null));
        fx.event(cards.get("back1"), "PUBLISHED", t0.plusSeconds(60));
        cards.put("back2", fx.card(back, 2, t0.plus(DAY), null, null));
        fx.event(cards.get("back2"), "PUBLISHED", t0.plus(DAY).plusSeconds(60));
        fx.event(cards.get("back2"), "QUARANTINED", t0.plus(DAY.multipliedBy(2)));
        fx.event(cards.get("back2"), "RELEASED", t0.plus(DAY.multipliedBy(4)));
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            for (Map.Entry<String, CatalogFixture.Card> e : cards.entrySet()) {
                Term.Iri g = new Term.Iri(e.getValue().graphIri);
                writer.apply(c, List.of(new GraphChange.CreateGraph("asof-" + e.getKey(), g, GraphTier.EDITION, List.of(
                        new Quad(g, new Term.Iri("urn:asof:" + e.getKey()), new Term.Iri(EX + "in"), Term.Literal.of("asof"))))));
            }
            c.commit();
        }
        String markers = P + "SELECT ?m WHERE { ?m ex:in \"asof\" }";
        Map<Instant, Set<String>> expected = new LinkedHashMap<>();
        expected.put(t0.plus(Duration.ofHours(12)), Set.of("urn:asof:pub1", "urn:asof:back1"));        // gone1 then, shredded since
        expected.put(t0.plus(Duration.ofHours(36)), Set.of("urn:asof:back2"));       // pub2 then, quarantined since: pub1 does not come back
        expected.put(t0.plus(DAY.multipliedBy(10)), Set.of("urn:asof:pub1", "urn:asof:back2"));  // pub2 already quarantined then: the rule gave pub1
        for (Map.Entry<Instant, Set<String>> e : expected.entrySet()) {
            Instant at = e.getKey();
            GraphScope s = new GraphScope(new GraphScope.Rule.Subtrees(List.of(lib), List.of(), at, at), at, "asof", null);
            assertEquals(e.getValue(), seen(markers, s), "as of " + at);
            for (String v : List.of(pub, gone, back)) {
                CatalogFixture.Card seenByOracle = fx.readerEdition(v, at, at);
                assertTrue(seenByOracle == null || e.getValue().contains("urn:asof:" + cards.entrySet().stream()
                        .filter(c -> c.getValue() == seenByOracle).findFirst().orElseThrow().getKey()), "the oracle agrees as of " + at);
            }
        }
        // the rule alone would have shown both withdrawn Editions then: the readable-now condition is what hides them
        assertEquals(cards.get("pub2"), fx.ruleThen(pub, t0.plus(Duration.ofHours(36)), t0.plus(Duration.ofHours(36))));
        assertEquals(cards.get("gone1"), fx.ruleThen(gone, t0.plus(Duration.ofHours(36)), t0.plus(Duration.ofHours(36))));
        // naming a withdrawn Edition's graph does not get round it either
        GraphScope byName = new GraphScope(Set.of(new Term.Iri(cards.get("pub2").graphIri)), t0.plus(Duration.ofHours(36)), "asof", null);
        assertEquals(Set.of(), seen(markers, byName));
    }

    static Set<String> seen(String query, GraphScope scope) {
        Set<String> out = new TreeSet<>();
        Oracle.rows(reader.select(SparqlParser.parse(query).plan(), scope, QueryLimits.DEFAULT)).forEach(m -> out.add(((Term.Iri) m.get("m")).value()));
        return out;
    }

    @Test
    void historyOfADomainGraphIsReadAsKnown() {
        G g = graphs.stream().filter(x -> x.card == null).findFirst().orElseThrow();
        CallNumber root = CallNumber.parse("o=Bank");
        Instant between = domainLoaded.plus(Duration.between(domainLoaded, domainChanged).dividedBy(2));
        Instant after = domainChanged.plus(DAY);
        for (Instant known : List.of(between, after)) {
            GraphScope s = new GraphScope(new GraphScope.Rule.Subtrees(List.of(root), List.of(), known, known), known, "history", null);
            Set<Quad> expected = new HashSet<>(visible(List.of(g), known));
            Set<Quad> actual = new HashSet<>(reader.graph(g.iri, s).toList());
            assertEquals(expected, actual, "as known at " + known);
        }
        assertTrue(!visible(List.of(g), between).equals(visible(List.of(g), after)), "the history changed something");
    }
}
