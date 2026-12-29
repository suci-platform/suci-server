// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.kit.JenaReferenceProvider;
import com.ash.suci.graph.kit.Oracle;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.query.SqlCompiler;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.query.ScopeRewriter;
import com.ash.suci.query.SparqlParser;
import com.ash.suci.query.ValuesScopeRewriter;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The leak boundary for property paths and Domain KG slices (Sprint 9). A random Directory tree holds Edition graphs with random lives,
 * a slice of a Domain KG for most Editions ({@code urn:kg:<slug>/<cardId>}, read only while its Edition is the reader's) and reference
 * data of the KGs; random scopes are queried with paths, and each answer must equal Jena's over only the graphs an independent model
 * admits. The same scopes are expanded into graphs ({@link PgGraphScopes}) and the plans rewritten for them ({@link ScopeRewriter}): run
 * unscoped by the reference provider over every graph, they must answer the same. Then the named cases: a path never hops through a graph
 * the reader cannot see, and a term or graph that does not exist runs the same statement as one that is hidden.
 */
class PgGraphPathScopeTest {

    static final String EX = "http://ex.org/";
    static final long SEED = 20261220L;
    static final Duration DAY = Duration.ofDays(1);
    static final ScopeRewriter REWRITER = new ValuesScopeRewriter();

    static GraphTestDatabase db;
    static PgGraphReader reader;
    static PgTransactionalWriter writer;
    static CatalogFixture fx;
    static PgGraphScopes scopes;

    record Stmt(Quad quad, Instant from) {
    }

    static final class G {
        final Term.Iri iri;
        final String path;
        final CatalogFixture.Card card;
        final GraphTier tier;
        final List<Stmt> stmts = new ArrayList<>();

        G(Term.Iri iri, String path, CatalogFixture.Card card) {
            this.iri = iri;
            this.path = path;
            this.card = card;
            this.tier = iri.value().startsWith("urn:kg:") ? GraphTier.DOMAIN : GraphTier.EDITION;
        }
    }

    static final List<G> graphs = new ArrayList<>();
    static final List<CallNumber> nodes = new ArrayList<>();
    static Instant base;
    static Instant written;
    static List<Instant> times;

    @BeforeAll
    static void build() throws Exception {
        db = GraphTestDatabase.create();
        reader = new PgGraphReader(db.ds);
        writer = new PgTransactionalWriter(db.ds);
        fx = new CatalogFixture(db.ds);
        scopes = new PgGraphScopes(db.ds);
        Random r = new Random(SEED);
        base = Instant.parse("2026-01-01T00:00:00Z");
        CallNumber root = CallNumber.parse("o=Bank");
        fx.node(root, NodeType.LIBRARY);
        nodes.add(root);
        Map<String, String> volumeOf = new TreeMap<>();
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
                    volumeOf.put(fx.node(vol, NodeType.VOLUME), vol.ltree());
                    nodes.add(vol);
                }
            }
        }
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            List<CallNumber> kgAt = new ArrayList<>();
            for (int k = 0; k < 3; k++) {
                CallNumber at = nodes.get(r.nextInt(nodes.size()));
                kgAt.add(at);
                GraphTestDatabase.domainKg(c, "k" + k, at);
            }
            written = now(c);
            for (Map.Entry<String, String> vol : volumeOf.entrySet()) {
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
                        fx.event(card, "QUARANTINED", hour);
                        if (life < 15) {
                            fx.event(card, "RELEASED", committed.plus(DAY.multipliedBy(10)));
                        }
                    }
                    G e = new G(new Term.Iri(card.graphIri), vol.getValue(), card);
                    List<Quad> qs = randomQuads(r, e.iri, 6);
                    qs.add(marker(e.iri));
                    qs.forEach(q -> e.stmts.add(new Stmt(q, committed)));
                    graphs.add(e);
                    writer.apply(c, List.of(new GraphChange.CreateGraph("edition-graph:" + card.cardId, e.iri, GraphTier.EDITION, qs)));
                    if (r.nextInt(3) > 0) {
                        // the route step's output: a slice of a KG, taken from this Edition and placed at its Volume by the schema
                        G slice = new G(new Term.Iri("urn:kg:k" + r.nextInt(3) + "/" + card.cardId), vol.getValue(), card);
                        List<Quad> ss = randomQuads(r, slice.iri, 5);
                        ss.add(marker(slice.iri));
                        ss.forEach(q -> slice.stmts.add(new Stmt(q, written)));
                        graphs.add(slice);
                        writer.apply(c, List.of(new GraphChange.CreateGraph("route:" + slice.iri.value(), slice.iri, GraphTier.DOMAIN, ss)));
                    }
                }
            }
            for (int k = 0; k < 3; k++) {
                G ref = new G(new Term.Iri("urn:kg:k" + k), kgAt.get(k).ltree(), null);
                List<Quad> qs = randomQuads(r, ref.iri, 6);
                qs.add(marker(ref.iri));
                qs.forEach(q -> ref.stmts.add(new Stmt(q, written)));
                graphs.add(ref);
                writer.apply(c, List.of(new GraphChange.CreateGraph("load-" + ref.iri.value(), ref.iri, GraphTier.DOMAIN, qs)));
            }
            c.commit();
        }
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("ANALYZE");
        }
        times = List.of(base.plus(DAY.multipliedBy(25)), base.plus(DAY.multipliedBy(42)), base.plus(DAY.multipliedBy(58)),
                base.plus(DAY.multipliedBy(75)), written.plus(DAY));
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

    /** Edges among nine nodes: any pair a path reaches it reaches within eight steps, the provider's cap. */
    static List<Quad> randomQuads(Random r, Term.Iri g, int n) {
        Set<Quad> out = new LinkedHashSet<>();
        while (out.size() < n) {
            Term s = new Term.Iri(EX + "n" + r.nextInt(9));
            Term.Iri p = new Term.Iri(EX + "p" + r.nextInt(3));
            Term o = r.nextInt(4) > 0 ? new Term.Iri(EX + "n" + r.nextInt(9))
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

    /**
     * The graphs the rules admit, decided by the model: the tiers a subtree scope admits unless told otherwise (EDITION and DOMAIN),
     * subtrees, and for a graph with a card (an Edition's, or its slice) that card being the reader's.
     */
    static List<G> admitted(List<CallNumber> allowed, List<CallNumber> denied, Instant validAt, Instant knownAt) {
        List<G> out = new ArrayList<>();
        for (G g : graphs) {
            boolean in = GraphScope.Rule.Subtrees.DEFAULT_TIERS.contains(g.tier) && allowed.stream().anyMatch(a -> CatalogFixture.under(g.path, a.ltree()))
                    && denied.stream().noneMatch(d -> CatalogFixture.under(g.path, d.ltree()));
            if (in && g.card != null) {
                in = fx.readerEdition(g.card.volume, validAt, knownAt) == g.card;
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
                if (!s.from.isAfter(knownAt)) {
                    out.add(s.quad);
                }
            }
        }
        return out;
    }

    static final String P = "PREFIX ex: <" + EX + ">\n";
    static final List<String> PATH_QUERIES = List.of(
            "SELECT ?x WHERE { ex:n0 ex:p0+ ?x }",
            "SELECT ?x WHERE { ex:n1 (ex:p0|ex:p1)* ?x }",
            "SELECT ?x ?y WHERE { ?x ex:p1+ ?y }",
            "SELECT ?x ?y WHERE { ?x ex:p0/ex:p2 ?y }",
            "SELECT ?x WHERE { ?x ^ex:p2* ex:n3 }",
            "SELECT ?g ?x WHERE { GRAPH ?g { ex:n2 ex:p2+ ?x } }",
            "SELECT ?x ?y WHERE { ?x (ex:p0/ex:p1)+ ?y }",
            "SELECT ?m ?x WHERE { ?m ex:in ?l . ?m ex:p0* ?x }",
            "SELECT ?m ?g WHERE { GRAPH ?g { ?m ex:in ?l } }",
            "SELECT ?s ?o WHERE { ?s ex:p1/ex:p1? ?o }");
    static final List<String> REWRITE_QUERIES = List.of(
            "SELECT ?s ?o WHERE { ?s ex:p0 ?o }",
            "SELECT ?a ?c WHERE { ?a ex:p0 ?b . ?b ex:p1 ?c }",
            "SELECT ?m ?g WHERE { GRAPH ?g { ?m ex:in ?l } }",
            "SELECT ?s ?o ?x WHERE { ?s ex:p1 ?o OPTIONAL { ?o ex:p2 ?x } }",
            "SELECT DISTINCT ?s WHERE { { ?s ex:p0 ?o } UNION { ?s ex:p2 ?o } }");

    @Test
    void pathsAndSlicesEqualTheOracleOverOnlyTheAdmittedGraphs() {
        Random r = new Random(SEED + 1);
        int checked = 0;
        int nonEmpty = 0;
        int slicesSeen = 0;
        int slicesHidden = 0;
        for (int round = 0; round < 60; round++) {
            List<CallNumber> allowed = new ArrayList<>();
            List<CallNumber> denied = new ArrayList<>();
            int na = 1 + r.nextInt(3);
            for (int k = 0; k < na; k++) {
                allowed.add(nodes.get(r.nextInt(nodes.size())));
            }
            int nd = r.nextInt(3);
            for (int k = 0; k < nd; k++) {
                CallNumber a = allowed.get(r.nextInt(allowed.size()));
                List<CallNumber> below = nodes.stream().filter(n -> !n.equals(a) && CatalogFixture.under(n.ltree(), a.ltree())).toList();
                denied.add(r.nextBoolean() && !below.isEmpty() ? below.get(r.nextInt(below.size())) : nodes.get(r.nextInt(nodes.size())));
            }
            // most rounds are known after the slices were written, so the Edition rule decides which slice a reader sees
            Instant knownAt = r.nextInt(3) > 0 ? times.getLast() : times.get(r.nextInt(times.size()));
            Instant validAt = r.nextInt(3) > 0 ? times.get(r.nextInt(times.size() - 1)) : knownAt;
            GraphScope.Rule.Subtrees rule = new GraphScope.Rule.Subtrees(allowed, denied, validAt, knownAt);
            GraphScope scope = new GraphScope(rule, knownAt, "paths", null);
            List<G> admitted = admitted(allowed, denied, validAt, knownAt);
            List<Quad> seen = visible(admitted, knownAt);
            Oracle oracle = new Oracle(seen);
            for (G g : graphs) {
                if (g.card != null && g.iri.value().startsWith("urn:kg:") && !g.stmts.getFirst().from.isAfter(knownAt)) {
                    if (admitted.contains(g)) {
                        slicesSeen++;
                    } else {
                        slicesHidden++;
                    }
                }
            }
            String why = "round " + round + ", allowed " + allowed + ", denied " + denied + ", valid " + validAt + ", known " + knownAt;
            for (String q : PATH_QUERIES) {
                List<Map<String, Term>> expected = oracle.select(P + q);
                List<Map<String, Term>> actual = Oracle.rows(reader.select(SparqlParser.parse(P + q).plan(), scope, QueryLimits.DEFAULT));
                assertEquals(Oracle.normal(expected, true), Oracle.normal(actual, true), why + ", query " + q);
                checked++;
                if (!expected.isEmpty()) {
                    nonEmpty++;
                }
            }
            // the same scope for a provider given graphs: expanded here, rewritten into the plan, run with no scope over every graph
            GraphScope.Rule.Graphs expanded = scopes.expand(rule, 1000);
            Set<String> want = admitted.stream().map(g -> g.iri.value()).collect(Collectors.toCollection(TreeSet::new));
            assertEquals(want.isEmpty() ? Set.of(PgGraphScopes.NOTHING.value()) : want,
                    expanded.graphs().stream().map(Term.Iri::value).collect(Collectors.toCollection(TreeSet::new)), why);
            JenaReferenceProvider everything = new JenaReferenceProvider(visible(graphs, knownAt));
            List<String> rewritten = new ArrayList<>(REWRITE_QUERIES);
            G any = graphs.get(r.nextInt(graphs.size()));
            rewritten.add("SELECT ?s ?x WHERE { GRAPH <" + any.iri.value() + "> { ?s ex:p0+ ?x } }");
            for (String q : rewritten) {
                List<Map<String, Term>> expected = oracle.select(P + q);
                List<Map<String, Term>> unscoped = everything.select(REWRITER.rewrite(SparqlParser.parse(P + q).plan(), expanded));
                assertEquals(Oracle.normal(expected, true), Oracle.normal(unscoped, true), why + ", rewritten " + q);
                checked++;
            }
        }
        assertTrue(nonEmpty > 60 * PATH_QUERIES.size() / 2, "most answers are not empty: " + nonEmpty + " of " + checked);
        assertTrue(slicesSeen > 0 && slicesHidden > 0, "slices both read and hidden: " + slicesSeen + " and " + slicesHidden);
    }

    // ------------------------------------------------------------------------------------------------------------- named cases

    static Set<String> column(String query, GraphScope scope, String var) {
        Set<String> out = new TreeSet<>();
        Oracle.rows(reader.select(SparqlParser.parse(P + query).plan(), scope, QueryLimits.DEFAULT)).forEach(m -> out.add(m.get(var).toString()));
        return out;
    }

    static String iri(String local) {
        return new Term.Iri(EX + local).toString();
    }

    /** Three graphs in a row, the middle one in a subtree the reader is denied, or the slice of a held Edition: no path crosses it. */
    @Test
    void aPathNeverHopsThroughAHiddenGraph() throws Exception {
        CallNumber lib = CallNumber.parse("o=Hops");
        CallNumber open = lib.child("ou", "Open");
        CallNumber closed = lib.child("ou", "Closed");
        fx.node(lib, NodeType.LIBRARY);
        fx.node(open, NodeType.WING);
        fx.node(closed, NodeType.WING);
        CallNumber shelf = open.child("ou", "Shelf");
        fx.node(shelf, NodeType.STACK);
        String volume = fx.node(shelf.child("cn", "Doc"), NodeType.VOLUME);
        Instant t0 = Instant.parse("2026-03-01T00:00:00Z");
        CatalogFixture.Card pub = fx.card(volume, 1, t0, null, null);
        fx.event(pub, "PUBLISHED", t0.plusSeconds(60));
        CatalogFixture.Card held = fx.card(volume, 2, t0.plus(DAY), null, null);
        fx.event(held, "QUARANTINED", t0.plus(DAY).plusSeconds(60));
        Term.Iri hop = new Term.Iri(EX + "hop");
        Term.Iri first = new Term.Iri("urn:kg:hopsa");
        Term.Iri bridge = new Term.Iri("urn:kg:hopsb");
        Term.Iri last = new Term.Iri("urn:kg:hopsc");
        Term.Iri heldSlice = new Term.Iri("urn:kg:hopsa/" + held.cardId);
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            GraphTestDatabase.domainKg(c, "hopsa", open);
            GraphTestDatabase.domainKg(c, "hopsb", closed);
            GraphTestDatabase.domainKg(c, "hopsc", open);
            writer.apply(c, List.of(
                    new GraphChange.CreateGraph("hops-a", first, GraphTier.DOMAIN, List.of(new Quad(first, new Term.Iri(EX + "h0"), hop, new Term.Iri(EX + "h1")))),
                    new GraphChange.CreateGraph("hops-b", bridge, GraphTier.DOMAIN, List.of(new Quad(bridge, new Term.Iri(EX + "h1"), hop, new Term.Iri(EX + "h2")))),
                    new GraphChange.CreateGraph("hops-c", last, GraphTier.DOMAIN, List.of(new Quad(last, new Term.Iri(EX + "h2"), hop, new Term.Iri(EX + "h3")),
                            new Quad(last, new Term.Iri(EX + "k1"), hop, new Term.Iri(EX + "k3")))),
                    new GraphChange.CreateGraph("hops-held", heldSlice, GraphTier.DOMAIN, List.of(new Quad(heldSlice, new Term.Iri(EX + "k0"), hop,
                            new Term.Iri(EX + "k1"))))));
            c.commit();
        }
        Instant later = Instant.now().plus(DAY);
        GraphScope reader1 = new GraphScope(new GraphScope.Rule.Subtrees(List.of(lib), List.of(closed), later, later), later, "hops", null);
        GraphScope everything = new GraphScope(new GraphScope.Rule.Subtrees(List.of(lib), List.of(), later, later), later, "hops", null);

        assertEquals(Set.of(iri("h1")), column("SELECT ?x WHERE { ex:h0 ex:hop+ ?x }", reader1, "x"), "stops before the denied graph");
        assertEquals(Set.of(iri("h0"), iri("h1")), column("SELECT ?x WHERE { ex:h0 ex:hop* ?x }", reader1, "x"));
        assertEquals(Set.of(iri("h2")), column("SELECT ?x WHERE { ?x ex:hop+ ex:h3 }", reader1, "x"), "and backwards");
        assertEquals(Set.of(), column("SELECT ?x WHERE { ex:h0 ex:hop/ex:hop/ex:hop ?x }", reader1, "x"), "a sequence cannot cross it");
        assertEquals(Set.of(), column("SELECT ?x WHERE { ex:h0 (ex:hop|ex:nothing)+ ex:h3 . BIND(1 AS ?x) }", reader1, "x"));
        assertFalse(reader.ask(SparqlParser.parse(P + "ASK { ex:h0 ex:hop+ ex:h3 }").plan(), reader1, QueryLimits.DEFAULT));
        assertFalse(reader.ask(SparqlParser.parse(P + "ASK { ex:h0 ex:hop+ ex:h2 }").plan(), reader1, QueryLimits.DEFAULT));
        assertEquals(Set.of(), column("SELECT ?x WHERE { ?a ex:hop ?b . ?b ex:hop+ ?x FILTER(?a = ex:h0) }", reader1, "x"));
        // the slice of the held Edition is no bridge either: the reader sees @1, which has no slice
        assertEquals(Set.of(iri("k3")), column("SELECT ?x WHERE { ?s ex:hop+ ?x FILTER(?s = ex:k1) }", everything, "x"));
        assertEquals(Set.of(), column("SELECT ?x WHERE { ex:k0 ex:hop+ ?x }", everything, "x"), "a held Edition's slice is not read");
        // the control: with the bridge in scope the same paths reach the end, so the checks above can fail
        assertEquals(Set.of(iri("h1"), iri("h2"), iri("h3")), column("SELECT ?x WHERE { ex:h0 ex:hop+ ?x }", everything, "x"));
        assertTrue(reader.ask(SparqlParser.parse(P + "ASK { ex:h0 ex:hop/ex:hop/ex:hop ex:h3 }").plan(), everything, QueryLimits.DEFAULT));
        // a graph variable keeps each path inside one graph: no hop from one graph to the next
        assertEquals(Set.of(iri("h1")), column("SELECT ?x WHERE { GRAPH ?g { ex:h0 ex:hop+ ?x } }", everything, "x"));
    }

    /** A term or a graph that does not exist is compiled into the same statement as one the reader cannot see, and it runs. */
    @Test
    void anUnknownTermOrGraphRunsTheSameStatementAsAHiddenOne() throws Exception {
        G hidden = graphs.stream().filter(g -> g.card == null).findFirst().orElseThrow();
        CallNumber elsewhere = nodes.stream().filter(n -> !CatalogFixture.under(hidden.path, n.ltree())).findFirst().orElseThrow();
        GraphScope scope = new GraphScope(new GraphScope.Rule.Subtrees(List.of(elsewhere), List.of(), times.getLast(), times.getLast()),
                times.getLast(), "timing", null);
        String term = "urn:marker:" + hidden.iri.value();
        try (Connection c = db.ds.getConnection()) {
            Map<String, String> sql = new HashMap<>();
            for (String[] q : new String[][] {
                {"hidden graph", "SELECT ?s WHERE { GRAPH <" + hidden.iri.value() + "> { ?s ?p ?o } }"},
                {"no graph", "SELECT ?s WHERE { GRAPH <urn:kg:no-such-graph> { ?s ?p ?o } }"},
                {"hidden term", "SELECT ?p WHERE { <" + term + "> ?p ?o }"},
                {"no term", "SELECT ?p WHERE { <urn:marker:no-such-term> ?p ?o }"},
                {"hidden path start", "SELECT ?x WHERE { <" + term + "> ex:p0+ ?x }"},
                {"no path start", "SELECT ?x WHERE { <urn:marker:no-such-term> ex:p0+ ?x }"}}) {
                String s = SqlCompiler.compile(c, SparqlParser.parse(P + q[1]).plan(), scope, false, 100).sql();
                assertFalse(s.contains("WHERE false"), q[0] + " is not short-cut: " + s);
                // the statement itself, after the CTE that describes terms the dictionary lacks (one more row there for an unknown one)
                sql.put(q[0], s.substring(s.indexOf(" SELECT r.")).replaceAll("-?\\d+", "#"));
                assertEquals(List.of(), Oracle.rows(reader.select(SparqlParser.parse(P + q[1]).plan(), scope, QueryLimits.DEFAULT)), q[0]);
            }
            assertEquals(sql.get("hidden graph"), sql.get("no graph"));
            assertEquals(sql.get("hidden term"), sql.get("no term"));
            assertEquals(sql.get("hidden path start"), sql.get("no path start"));
        }
    }

    @Test
    void aScopeTooLargeForTheStoreIsRefusedWithOneSentence() {
        GraphScope.Rule.Subtrees all = new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), times.getLast(), times.getLast());
        GraphException e = assertThrows(GraphException.class, () -> scopes.expand(all, 2));
        assertEquals(GraphException.Kind.UNSUPPORTED, e.kind());
        assertEquals("Your scope covers too many graphs for this graph store; narrow it with under.", e.getMessage());
        assertTrue(scopes.expand(all, 1000).graphs().size() > 2, "the whole Library has more than two graphs");
        // a scope that admits nothing expands to a graph no store holds, and its queries answer nothing
        CallNumber bare = CallNumber.parse("o=Bank").child("ou", "Bare");
        try {
            fx.node(bare, NodeType.WING);
        } catch (Exception x) {
            throw new IllegalStateException(x);
        }
        GraphScope.Rule.Subtrees none = new GraphScope.Rule.Subtrees(List.of(bare), List.of(), times.getLast(), times.getLast());
        GraphScope.Rule.Graphs empty = scopes.expand(none, 2);
        assertEquals(Set.of(PgGraphScopes.NOTHING), empty.graphs());
        JenaReferenceProvider everything = new JenaReferenceProvider(visible(graphs, times.getLast()));
        assertEquals(List.of(), everything.select(REWRITER.rewrite(SparqlParser.parse(P + "SELECT ?s ?p ?o WHERE { ?s ?p ?o }").plan(), empty)));
    }
}
