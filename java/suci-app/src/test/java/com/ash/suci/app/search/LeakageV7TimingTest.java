// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.graph.ShelfScopes;
import com.ash.suci.app.leakage.LeakageV7Recorder;
import com.ash.suci.app.leakage.V7;
import com.ash.suci.app.leakage.V7Timing;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.eval.leakage.LeakageV7;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import com.ash.suci.persistence.PgChunks;
import com.ash.suci.persistence.PgFacts;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.query.SparqlParser;
import com.ash.suci.query.lexical.Analyzer;
import com.ash.suci.query.lexical.Bm25;
import com.ash.suci.shelves.MembershipSql;
import com.ash.suci.shelves.NodeScope;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.ShelfBackfill;
import com.ash.suci.shelves.ShelfException;
import com.ash.suci.shelves.TypeExpander;
import com.ash.suci.shelves.Viewer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Leakage v7 timing (S13 §3 "Timing" and §8, the seven probes), as S11 ended: two copied worlds, the second with hidden plants added, timed
 * interleaved, judged by the order-balanced paired shift within max(0.5 ms, 2%) ({@link V7Timing}), K-S (600 a side) beside it. Every probe
 * also compares the two worlds' answers, which must be one.
 *
 * <p>The world: the Bank's Risk Wing holds Pub (40 Volumes Rita reads, each matching the rule, with passages, a graph and facts) and Den (which
 * Rita is denied); the Vault is a Library she cannot read. Shelves made before the copy, homed at Risk so that Rita sees them unless named
 * otherwise: DYN (dynamic: under the Bank and the Vault, topic exposure; backfilled), STAT (static: Pub), HIDDEN (homed in the Vault) and NARROW
 * (homed at Risk, for the add probe). The hidden content, in both worlds so that they hold one Library: 500 Den Volumes of 100 Editions each and 20
 * Vault Volumes, every Edition one the rule matches, the newest of each with 20 passages (10,000 in Den, every one the query's own vector and
 * word), a graph and facts; and a held @2 of a visible Volume. The plants, in the second world only, are what its Shelves hold of it: DYN's matches
 * of every hidden Edition (50,000 in Den), Den and the Vault's Wing as STAT members, and so the stated residual (§3), a visible Volume whose only
 * match is a held Edition; and closed member rows (20,000 of the hidden Shelves at Pub, one of STAT at each Den Volume), closed before the
 * read, so that the as-of branch of the member read faces the shape {@code shelf_members_shelf_closed} and {@code shelf_members_shelf_closed_at}
 * are there for.
 */
@ExtendWith(LeakageV7Recorder.class)
@V7(family = "timing", timing = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LeakageV7TimingTest {

    static final String MODEL = "multilingual-e5-small";
    static final int DIM = 384, VISIBLE = 40, PER_DOC = 5, DEN_VOLUMES = 500, EDITIONS = 100, HIDDEN_PASSAGES = 20, VAULT_VOLUMES = 20;
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), PUB = CallNumber.parse("ou=Pub,ou=Risk,o=Bank"),
            DEN = CallNumber.parse("ou=Den,ou=Risk,o=Bank"), VAULT = CallNumber.parse("o=Vault"), BOX = CallNumber.parse("ou=Box,o=Vault"),
            SAFE = CallNumber.parse("ou=Safe,ou=Box,o=Vault"), RESIDUAL = PUB.child("cn", "R");
    static final String RULE = "{\"and\":[{\"under\":[\"o=Bank\",\"o=Vault\"]},{\"meta\":{\"source\":\"collected\",\"key\":\"topic\",\"op\":\"eq\","
            + "\"value\":\"exposure\"}}]}";
    static final String HIDDEN_ONLY = "{\"and\":[{\"under\":[\"ou=Risk,o=Bank\"]},{\"classification\":[\"RESTRICTED\"]}]}";
    static final String NOTHING = "{\"and\":[{\"under\":[\"ou=Risk,o=Bank\"]},{\"classification\":[\"PUBLIC\"]}]}";
    static final Map<String, Set<String>> TERMS = Map.of("en", Set.of("word"), Analyzer.OTHER, Set.of("word"));
    static final QueryPlan ALL = SparqlParser.parse("SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }").plan();

    static final NodeScope RITA_READS = NodeScope.of(List.of(RISK), List.of(DEN));
    static final SubtreeScope RITA_NODES = new SubtreeScope(List.of(RISK), List.of(DEN));
    static final Viewer RITA = Viewer.person("rita", RITA_READS, NodeScope.NONE, false, (p, n) -> true);
    /** A curator of Risk who is denied Den, for the add probe. */
    static final Viewer CLEO = Viewer.person("cleo", RITA_READS, NodeScope.of(List.of(RISK), List.of()), false, (p, n) -> true);
    static final Viewer WES = Viewer.person("wes", NodeScope.ALL, NodeScope.ALL, false, (p, n) -> true);
    static final UUID MISSING = UUID.fromString("0dd00000-0000-4000-8000-0000000000aa");
    static final CallNumber GHOST = DEN.child("cn", "Ghost"), HIDDEN_NODE = DEN.child("cn", "H0");

    /**
     * [0] with the hidden content, on no Shelf a reader sees; [1] its copy with the plants (the Shelves' hold on the hidden content) in; [2] a
     * copy made before the hidden content, for the catalogue-size probe (as v6 timed hidden data against none).
     */
    static final SearchDb[] worlds = new SearchDb[3];
    static final PgShelves[] shelves = new PgShelves[3];
    /** Hidden Shelves (homed in the Vault) in both worlds; in the second each also holds Pub. */
    static final int HIDDEN_SHELVES = 1_000;
    static final List<UUID> hiddenShelves = new ArrayList<>();
    static String query;
    static UUID dyn, stat, hidden, narrow, wing;

    @BeforeAll
    static void build() throws Exception {
        SearchDb db = SearchDb.create();
        db.node("o=Bank", NodeType.LIBRARY);
        db.node(RISK.toString(), NodeType.WING);
        db.node(PUB.toString(), NodeType.STACK);
        db.node(DEN.toString(), NodeType.STACK);
        db.node(VAULT.toString(), NodeType.LIBRARY);
        db.node(BOX.toString(), NodeType.WING);
        db.node(SAFE.toString(), NodeType.STACK);
        SplittableRandom r = new SplittableRandom(13);
        query = vec(r);
        PgTransactionalWriter writer = new PgTransactionalWriter(db.ds);
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(true);
            SearchDb.run(c, "INSERT INTO principals (principal_id, kind, display_name) VALUES ('wes', 'USER', 'Wes'), ('rita', 'USER', 'Rita'), "
                    + "('cleo', 'USER', 'Cleo') ON CONFLICT DO NOTHING");
            for (int d = 0; d < VISIBLE; d++) {
                List<String> vs = new ArrayList<>();
                for (int p = 0; p < PER_DOC; p++) {
                    vs.add(d == 0 && p == 0 ? near(r, query, 0.2) : vec(r));
                }
                UUID vol = db.node("cn=V" + d + "," + PUB, NodeType.VOLUME);
                UUID card = card(c, vol, 1, "INTERNAL", "exposure");
                SearchDb.event(c, card, "PUBLISHED");
                passages(c, vol, card, vs);
                facts(c, "'" + card + "'");
                graph(c, writer, card);
            }
            UUID residual = db.node(RESIDUAL.toString(), NodeType.VOLUME);
            SearchDb.event(c, card(c, residual, 1, "INTERNAL", "other"), "PUBLISHED");
        }
        shelves[0] = new PgShelves(db.ds, "timing", TypeExpander.NONE);
        dyn = shelves[0].create(WES, new PgShelves.Draft("SHELF", RISK, "Exposures", null, "DYNAMIC", RULE, null)).id();
        backfill(db);
        stat = shelves[0].create(WES, new PgShelves.Draft("SHELF", RISK, "Reading", null, "STATIC", null, null)).id();
        shelves[0].addMembers(WES, stat, List.of(new PgShelves.MemberSpec(PUB, "INCLUDE", null)));
        hidden = shelves[0].create(WES, new PgShelves.Draft("SHELF", VAULT, "Vault reading", null, "STATIC", null, null)).id();
        narrow = shelves[0].create(WES, new PgShelves.Draft("SHELF", RISK, "Risk reading", null, "STATIC", null, null)).id();
        wing = shelves[0].create(WES, new PgShelves.Draft("SHELF", RISK, "Pub reading", null, "STATIC", null, null)).id();
        shelves[0].addMembers(WES, wing, List.of(new PgShelves.MemberSpec(PUB, "INCLUDE", null)));
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(true);
            SearchDb.run(c, "VACUUM ANALYZE");
        }
        worlds[2] = db.copy();
        db = db.reopen();
        // the hidden content goes into both worlds, so that they hold the same Library and differ in the Shelves alone: a first design put it
        // in the second world only and the gate then timed the Library's size (every probe of a 50,000-card catalogue costs a little more than
        // one of a 41-card catalogue, the same plan rows, no hidden row read), not what a Shelf holds
        hiddenContent(db);
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(true);
            SearchDb.run(c, "VACUUM ANALYZE");
        }
        // both worlds are copies of the one built, so they differ in the plants alone (S11, S13: the database written in has a physical history
        // its copy lacks)
        worlds[1] = db.copy();
        worlds[0] = db.copy();
        db.close();
        plant(worlds[1]);
        for (int w = 0; w < 3; w++) {
            shelves[w] = new PgShelves(worlds[w].ds, "timing", TypeExpander.NONE);
            try (Connection c = worlds[w].ds.getConnection()) {
                c.setAutoCommit(true);
                SearchDb.run(c, "VACUUM ANALYZE");
            }
        }
    }

    @AfterAll
    static void drop() throws SQLException {
        for (SearchDb w : worlds) {
            if (w != null) {
                w.close();
            }
        }
    }

    /** Runs the rule's backfill to its end, as the background workers would. */
    static void backfill(SearchDb db) {
        ShelfBackfill b = new ShelfBackfill(db.ds, TypeExpander.NONE, "timing");
        ShelfBackfill.Claim claim = b.claim(Duration.ofMinutes(10)).orElseThrow();
        var rule = b.compile(claim);
        for (int i = 0; i < 1000; i++) {
            ShelfBackfill.Outcome o = b.batch(claim, rule, Duration.ofMinutes(10));
            if (o == ShelfBackfill.Outcome.ACTIVE) {
                return;
            }
            assertEquals(ShelfBackfill.Outcome.MORE, o);
        }
        throw new AssertionError("the backfill did not finish");
    }

    static UUID card(Connection c, UUID vol, int version, String classification, String topic) throws SQLException {
        return UUID.fromString(SearchDb.one(c, "INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                + "signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri, collected_meta, classification) SELECT node_id, " + version
                + ", 'v=" + version + ",' || call_number, repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:dn:' || call_number || '@" + version
                + "', '{\"topic\":\"" + topic + "\"}'::jsonb, '" + classification + "' FROM library_nodes WHERE node_id = '" + vol + "' RETURNING card_id::text"));
    }

    /** One passage a vector, the word "word" in each, into the search copy. */
    static void passages(Connection c, UUID vol, UUID card, List<String> vectors) throws SQLException {
        List<PgChunks.Row> rows = new ArrayList<>();
        for (int i = 0; i < vectors.size(); i++) {
            rows.add(new PgChunks.Row(i, "TEXT", "en", "", "char=" + i + "," + (i + 1), 1, "s", "1", "word", null, List.of("word")));
        }
        PgChunks.write(c, card, rows, "1");
        List<Long> chunks = SearchDb.longs(c, "SELECT chunk_id FROM suci.catalog_chunks WHERE card_id = '" + card + "' ORDER BY ordinal");
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO suci.chunk_vectors (chunk_id, model_id, embedding) VALUES (?, ?, ?::suci.halfvec)")) {
            for (int i = 0; i < chunks.size(); i++) {
                ps.setLong(1, chunks.get(i));
                ps.setString(2, MODEL);
                ps.setString(3, vectors.get(i));
                ps.addBatch();
            }
            ps.executeBatch();
        }
        SearchDb.run(c, "SELECT suci.chunk_index_refresh('" + vol + "')");
    }

    /** Two Tier 1 facts of each card the SQL selects (its {@code card_id} column), as Tier 1 writes them. */
    static void facts(Connection c, String cards) throws SQLException {
        SearchDb.run(c, "INSERT INTO facts (card_id, tier, ordinal, kind, value, value_text, currency, span_ref, extractor) SELECT x.card_id, 1, g, 'AMOUNT', "
                + "250000000 * g, 'EUR ' || (250 * g) || 'm', 'EUR', 'char=0,1', 't1' FROM (SELECT " + cards + "::uuid AS card_id) x, generate_series(1, 2) g");
    }

    static void graph(Connection c, PgTransactionalWriter writer, UUID card) throws SQLException {
        String iri = SearchDb.one(c, "SELECT edition_graph_uri FROM catalog_cards WHERE card_id = '" + card + "'");
        writer.apply(c, List.of(new GraphChange.CreateGraph("e-" + card, new Term.Iri(iri), GraphTier.EDITION,
                List.of(new Quad(new Term.Iri(iri), new Term.Iri("http://ex.org/doc"), new Term.Iri("http://ex.org/says"), Term.Literal.of(iri))))));
    }

    /**
     * The hidden content, in both worlds, after DYN's backfill (so no match of it is written there): 500 Den Volumes of 100 Editions each and
     * 20 Vault Volumes, every Edition one the rule would match; the newest Edition of each with passages, a graph and facts; and the residual's
     * held @2. In the first world nothing of it is on a Shelf (as if the rule did not match it); the second world's Shelves hold it ({@link #plant}).
     */
    static void hiddenContent(SearchDb world) throws SQLException {
        PgTransactionalWriter writer = new PgTransactionalWriter(world.ds);
        try (Connection c = world.ds.getConnection()) {
            c.setAutoCommit(true);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO suci.library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) "
                    + "VALUES (?, ?::suci.ltree, ?, 'VOLUME', 'H')")) {
                for (int d = 0; d < DEN_VOLUMES + VAULT_VOLUMES; d++) {
                    CallNumber cn = d < DEN_VOLUMES ? DEN.child("cn", "H" + d) : SAFE.child("cn", "G" + d);
                    ps.setString(1, cn.toString());
                    ps.setString(2, cn.ltree());
                    ps.setArray(3, c.createArrayOf("text", cn.typesRootFirst().toArray()));
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            // 100 Editions of each Den Volume and one of each Vault Volume, every one matching the rule: 50,000 hidden matches and more
            SearchDb.run(c, "INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, protection, "
                    + "lake_format, lake_snapshot_ref, edition_graph_uri, collected_meta, classification) SELECT n.node_id, g, 'v=' || g || ',' || n.call_number, "
                    + "repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:dn:' || n.call_number || '@' || g, '{\"topic\":\"exposure\"}'::jsonb, "
                    + "'RESTRICTED' FROM library_nodes n CROSS JOIN LATERAL generate_series(1, CASE WHEN n.ltree_path <@ '" + DEN.ltree() + "' THEN " + EDITIONS
                    + " ELSE 1 END) g WHERE n.node_type = 'VOLUME' AND (n.ltree_path <@ '" + DEN.ltree() + "' OR n.ltree_path <@ '" + VAULT.ltree() + "') ORDER BY n.ltree_path, g");
            SearchDb.run(c, "INSERT INTO edition_events (card_id, kind, actor, at) SELECT cc.card_id, 'PUBLISHED', 'test', clock_timestamp() FROM catalog_cards cc "
                    + "JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE n.ltree_path <@ '" + DEN.ltree() + "' OR n.ltree_path <@ '" + VAULT.ltree()
                    + "' ORDER BY cc.card_no");
            // the stated residual: a visible Volume whose only match is a held Edition
            UUID residual = UUID.fromString(SearchDb.one(c, "SELECT node_id::text FROM library_nodes WHERE call_number = '" + RESIDUAL + "'"));
            SearchDb.event(c, card(c, residual, 2, "INTERNAL", "exposure"), "QUARANTINED");
            // the newest Edition of each hidden Volume: passages (the query's own vector), a graph and facts
            List<String[]> newest = new ArrayList<>();
            try (var rs = c.createStatement().executeQuery("SELECT DISTINCT ON (cc.volume_node_id) cc.volume_node_id::text, cc.card_id::text FROM catalog_cards cc "
                    + "JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE n.ltree_path <@ '" + DEN.ltree() + "' OR n.ltree_path <@ '" + VAULT.ltree()
                    + "' ORDER BY cc.volume_node_id, cc.version_num DESC")) {
                while (rs.next()) {
                    newest.add(new String[] {rs.getString(1), rs.getString(2)});
                }
            }
            List<String> dup = new ArrayList<>();
            for (int i = 0; i < HIDDEN_PASSAGES; i++) {
                dup.add(query);
            }
            for (String[] n : newest) {
                UUID vol = UUID.fromString(n[0]), card = UUID.fromString(n[1]);
                passages(c, vol, card, dup);
                facts(c, "'" + card + "'");
                graph(c, writer, card);
            }
            long hiddenPassages = Long.parseLong(SearchDb.one(c, "SELECT count(*) FROM chunk_index i JOIN library_nodes n ON n.node_id = i.volume_node_id "
                    + "WHERE n.ltree_path <@ '" + DEN.ltree() + "'"));
            assertTrue(hiddenPassages >= 10_000, "10,000 hidden passages: " + hiddenPassages);
        }
        // hidden Shelves, in both worlds, so the member and match tables have the size of a Library in use: each holds the Vault's Wing; the
        // first also holds a match of every hidden Edition (as a dynamic Shelf would), with its index rows
        PgShelves made = new PgShelves(world.ds, "timing", TypeExpander.NONE);
        for (int i = 0; i < HIDDEN_SHELVES; i++) {
            UUID id = made.create(WES, new PgShelves.Draft("SHELF", VAULT, "Vault " + i, null, "STATIC", null, null)).id();
            made.addMembers(WES, id, List.of(new PgShelves.MemberSpec(BOX, "INCLUDE", null)));
            hiddenShelves.add(id);
        }
        try (Connection c = world.ds.getConnection()) {
            c.setAutoCommit(true);
            UUID big = hiddenShelves.getFirst();
            SearchDb.run(c, "INSERT INTO shelf_matches (shelf_id, version, card_id, volume_node_id) SELECT '" + big + "', 1, cc.card_id, cc.volume_node_id "
                    + "FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE n.ltree_path <@ '" + DEN.ltree() + "' OR n.ltree_path <@ '"
                    + VAULT.ltree() + "'");
            SearchDb.run(c, "INSERT INTO shelf_volume_index (shelf_id, version, path_ord, volume_node_id) SELECT DISTINCT '" + big + "'::uuid, 1, n.ltree_path, "
                    + "n.node_id FROM shelf_matches m JOIN library_nodes n ON n.node_id = m.volume_node_id WHERE m.shelf_id = '" + big + "'");
        }
    }

    /** The plants, in the second world: the hidden content on its Shelves, as the matcher and a curator would have put it there. */
    /**
     * The stated residuals of rule D (rows read, world 1 against world 0), beside the plants that make them: STAT gains two hidden INCLUDE rows
     * (Den and the Vault's Wing), each read once from shelf_members and its node once from library_nodes; the Pub Shelf (wing) gains none (the
     * hidden Shelves gain Pub, not it); DYN holds the one held-Edition Volume more, one row each of shelf_volume_index, library_nodes and
     * shelf_matches.
     */
    static final int STAT_HIDDEN_INCLUDE_ROWS = 2, WING_HIDDEN_INCLUDE_ROWS = 0, DYN_HELD_EDITION_VOLUMES = 1;

    static Map<String, Long> residual(String shelf) {
        return switch (shelf) {
            case "stat" -> Map.of("shelf_members", (long) STAT_HIDDEN_INCLUDE_ROWS, "library_nodes", (long) STAT_HIDDEN_INCLUDE_ROWS);
            case "wing" -> Map.of("shelf_members", (long) WING_HIDDEN_INCLUDE_ROWS, "library_nodes", (long) WING_HIDDEN_INCLUDE_ROWS);
            case "dyn" -> Map.of("shelf_volume_index", (long) DYN_HELD_EDITION_VOLUMES, "library_nodes", (long) DYN_HELD_EDITION_VOLUMES,
                    "shelf_matches", (long) DYN_HELD_EDITION_VOLUMES);
            default -> throw new IllegalArgumentException(shelf);
        };
    }

    static void plant(SearchDb world) throws SQLException {
        try (Connection c = world.ds.getConnection()) {
            c.setAutoCommit(true);
            int version = Integer.parseInt(SearchDb.one(c, "SELECT version FROM shelf_versions WHERE shelf_id = '" + dyn + "' AND state = 'ACTIVE' "
                    + "AND tx_to IS NULL"));
            // the matches, as the matcher writes them (ids only), with the index the member read starts from
            SearchDb.run(c, "INSERT INTO shelf_matches (shelf_id, version, card_id, volume_node_id) SELECT '" + dyn + "', " + version + ", cc.card_id, "
                    + "cc.volume_node_id FROM catalog_cards cc WHERE cc.collected_meta = '{\"topic\":\"exposure\"}'::jsonb ON CONFLICT DO NOTHING");
            SearchDb.run(c, "INSERT INTO shelf_volume_index (shelf_id, version, path_ord, volume_node_id) SELECT DISTINCT '" + dyn + "'::uuid, " + version
                    + ", n.ltree_path, n.node_id FROM shelf_matches m JOIN library_nodes n ON n.node_id = m.volume_node_id WHERE m.shelf_id = '" + dyn
                    + "' ON CONFLICT DO NOTHING");
            assertTrue(Long.parseLong(SearchDb.one(c, "SELECT count(*) FROM shelf_matches m JOIN library_nodes n ON n.node_id = m.volume_node_id WHERE m.shelf_id = '"
                    + dyn + "' AND n.ltree_path <@ '" + DEN.ltree() + "'")) >= 50_000L, "50,000 hidden matches");
            // every hidden Shelf gains Pub, the Wing Rita reads: a Wing that is a member of 1,000 hidden Shelves
            SearchDb.run(c, "INSERT INTO shelf_members (shelf_id, node_id, effect, added_by, valid_from, tx_from) SELECT s.id, n.node_id, 'INCLUDE', 'wes', "
                    + "now() - interval '1 hour', now() - interval '1 hour' FROM unnest(ARRAY[" + String.join(",", hiddenShelves.stream().map(x -> "'" + x + "'::uuid")
                    .toList()) + "]) s(id), library_nodes n WHERE n.call_number = '" + PUB + "'");
            // STAT gains Den and the Vault's Wing
            for (CallNumber m : List.of(DEN, BOX)) {
                SearchDb.run(c, "INSERT INTO shelf_members (shelf_id, node_id, effect, added_by, valid_from, tx_from) SELECT '" + stat + "', node_id, 'INCLUDE', "
                        + "'wes', now() - interval '1 hour', now() - interval '1 hour' FROM library_nodes WHERE call_number = '" + m + "'");
            }
            // closed rows, as added and removed before the read: every hidden Shelf held Pub twenty times (20,000 rows of other Shelves at a node Rita
            // reads), and STAT held each Den Volume once. No read returns them (all closed before now), but the member read's as-of branch must
            // find STAT's own closed rows by Shelf (shelf_members_shelf_closed, shelf_members_shelf_closed_at), never pass the other Shelves' rows at
            // the node nor scan them all, and pass over in the index those closed before knownAt.
            SearchDb.run(c, "INSERT INTO shelf_members (shelf_id, node_id, effect, added_by, valid_from, tx_from, tx_to) SELECT s.id, n.node_id, 'INCLUDE', 'wes', "
                    + "now() - interval '3 hours', now() - interval '3 hours' + g * interval '1 second', now() - interval '2 hours' + g * interval '1 second' "
                    + "FROM unnest(ARRAY[" + String.join(",", hiddenShelves.stream().map(x -> "'" + x + "'::uuid").toList()) + "]) s(id), library_nodes n, "
                    + "generate_series(1, 20) g WHERE n.call_number = '" + PUB + "'");
            SearchDb.run(c, "INSERT INTO shelf_members (shelf_id, node_id, effect, added_by, valid_from, tx_from, tx_to) SELECT '" + stat + "', n.node_id, "
                    + "'INCLUDE', 'wes', now() - interval '3 hours', now() - interval '3 hours', now() - interval '2 hours' FROM library_nodes n "
                    + "WHERE n.ltree_path <@ '" + DEN.ltree() + "' AND n.node_type = 'VOLUME'");
            assertTrue(Long.parseLong(SearchDb.one(c, "SELECT count(*) FROM shelf_members WHERE tx_to IS NOT NULL")) >= 20_000L, "20,000 closed member rows");
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------ the probes

    static String vec(SplittableRandom r) {
        double[] v = new double[DIM];
        for (int i = 0; i < DIM; i++) {
            v[i] = r.nextDouble() * 2 - 1;
        }
        return text(v);
    }

    static String near(SplittableRandom r, String to, double noise) {
        double[] v = Arrays.stream(to.substring(1, to.length() - 1).split(",")).mapToDouble(Double::parseDouble).toArray();
        for (int i = 0; i < DIM; i++) {
            v[i] += noise * (r.nextDouble() * 2 - 1) / Math.sqrt(DIM);
        }
        return text(v);
    }

    static String text(double[] v) {
        double n = Math.sqrt(Arrays.stream(v).map(x -> x * x).sum());
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) {
            b.append(i == 0 ? "" : ",").append(String.format(java.util.Locale.ROOT, "%.4f", v[i] / n));
        }
        return b.append(']').toString();
    }

    /** One side of a probe: an answer, timed. Each sample's answer must equal the first one's (across both sides when they must agree). */
    static final class Side {
        final Supplier<Object> work;
        Object first;
        final List<String> differences = new ArrayList<>();

        Side(Supplier<Object> work) {
            this.work = work;
        }

        long run() {
            long t = System.nanoTime();
            Object got = work.get();
            long spent = System.nanoTime() - t;
            if (first == null) {
                first = got;
            } else if (!Objects.equals(first, got) && differences.size() < 3) {
                differences.add(String.valueOf(got));
            }
            return spent;
        }
    }

    /** Judges a probe and checks its answers: each side the same each time, and the two sides one answer when {@code same}. */
    static void probe(String what, boolean same, Supplier<Object> a, Supplier<Object> b) throws Exception {
        Side x = new Side(a), y = new Side(b);
        V7Timing.Result r = V7Timing.judge(what, x::run, y::run);
        assertEquals(List.of(), x.differences, what + ": the first side's answer changed");
        assertEquals(List.of(), y.differences, what + ": the second side's answer changed");
        if (same) {
            assertEquals(x.first, y.first, what + ": the worlds' answers differ");
        }
        V7Timing.require("timing", r);
    }

    static <T> T in(int world, SqlWork<T> w) {
        try (Connection c = worlds[world].ds.getConnection()) {
            c.setAutoCommit(false);
            SearchDb.run(c, "SET LOCAL search_path = suci, public");
            T out = w.run(c);
            c.commit();
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @FunctionalInterface
    interface SqlWork<T> {
        T run(Connection c) throws SQLException;
    }

    static List<String> members(int world, Viewer v) {
        return members(world, v, dyn);
    }

    static List<String> members(int world, Viewer v, UUID shelf) {
        return shelves[world].members(v, shelf, null, null, null, 200).members().stream().map(m -> m.callNumber() + "@" + m.editionNo() + ":" + m.via()).toList();
    }

    static String refusal(Runnable r, Object name) {
        try {
            r.run();
            return "no refusal";
        } catch (ShelfException e) {
            return e.kind() + " " + e.getMessage().replace(String.valueOf(name), "X");
        }
    }

    /** The Shelf resolved for Rita now, as ShelfScopes does for Tier C and search. */
    static MembershipSql.Target resolved(int world, UUID shelf, Instant now) {
        return shelves[world].resolve(RITA, shelf, now, now);
    }

    static Set<String> graphQuery(int world) {
        Instant now = Instant.now();
        MembershipSql.Target t = resolved(world, stat, now);
        String cards = MembershipSql.cards(t, RITA_READS, NodeScope.NONE, now, now);
        GraphScope.Rule.Subtrees rule = new GraphScope.Rule.Subtrees(List.of(RISK), List.of(DEN), now, now)
                .narrowShelf(new GraphScope.Rule.Shelf(stat, t.version(), cards));
        Set<String> out = new TreeSet<>();
        try (Solutions s = new PgGraphReader(worlds[world].ds).select(ALL, new GraphScope(rule, now, "rita", null), QueryLimits.DEFAULT)) {
            while (s.hasNext()) {
                out.add(String.valueOf(s.next().get("g")));
            }
        }
        return out;
    }

    static List<String> facts(int world) {
        Instant now = Instant.now();
        MembershipSql.Target t = resolved(world, stat, now);
        String cards = MembershipSql.cards(t, RITA_READS, NodeScope.NONE, now, now);
        return new PgFacts(worlds[world].ds).query(new PgFacts.Query(List.of(RISK), List.of(DEN), null, null, null, null, null, now, now, null, 101,
                cards == null ? PgFacts.NO_MEMBERS : cards)).stream().map(f -> f.cardId() + ":" + f.row().ordinal()).toList();
    }

    /** Rita's search scope on STAT, as search works it out: her visible members, as documents. */
    static KeywordSearch.Scope onShelf(int world, Connection c) throws SQLException {
        Instant now = Instant.now();
        MembershipSql.Target t = resolved(world, stat, now);
        String documents = MembershipSql.documents(t, RITA_READS, NodeScope.NONE, now, now);
        List<CallNumber> docs = documents == null ? List.of() : ShelfScopes.volumes(c, documents, RITA_NODES, ScopeDocs.MOST_KEYS);
        return new KeywordSearch.Scope(new SubtreeScope(docs, List.of()), null, null);
    }

    // ------------------------------------------------------------------------------------------------------------------- plan shapes

    static final java.util.regex.Pattern WATCHED = java.util.regex.Pattern.compile("\\bon (shelf_matches|library_nodes|shelf_members|shelf_volume_index)\\b");

    /** EXPLAIN (ANALYZE, BUFFERS) of a query in one world, line by line. */
    static List<String> explain(int world, String sql) {
        return in(world, c -> {
            List<String> out = new ArrayList<>();
            try (var st = c.createStatement(); var rs = st.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + sql)) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
            return out;
        });
    }

    static int indent(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == ' ') {
            i++;
        }
        return i;
    }

    /** The indexes a read of a watched table may name (rule B), each with the columns its Index Cond must hold; library_nodes is below. */
    static final Map<String, List<String>> KEYED = Map.of(
            "shelf_volume_index_pkey", List.of("shelf_id", "version", "path_ord"),
            "shelf_members_shelf", List.of("shelf_id"),
            "shelf_members_shelf_closed", List.of("shelf_id", "node_id", "tx_to"),
            "shelf_members_shelf_closed_at", List.of("shelf_id", "tx_to"),
            "shelf_matches_pkey", List.of("shelf_id", "version", "card_id"));
    static final List<String> COLUMNS = List.of("shelf_id", "version", "path_ord", "node_id", "tx_to", "tx_from", "card_id", "ltree_path",
            "volume_node_id", "valid_from", "valid_to", "effect", "pinned_card", "node_type");
    static final java.util.regex.Pattern SCAN = java.util.regex.Pattern.compile(
            "^(?:->\\s+)?(Index Scan|Index Only Scan|Bitmap Heap Scan|Bitmap Index Scan|Seq Scan)(?: Backward)?(?: using (\\S+))? on (\\S+)");
    static final java.util.regex.Pattern ACTUAL = java.util.regex.Pattern.compile("actual time=\\S+ rows=([0-9.]+) loops=(\\d+)");

    /**
     * One scan node of a plan: its kind, table (for a Bitmap Index Scan, the Bitmap Heap Scan above it), index, the watched columns its Index
     * Cond holds (unqualified, so the table's own), and loops × (rows + Rows Removed by Filter + Rows Removed by Index Recheck).
     */
    record Scan(String kind, String table, String index, Set<String> keyed, double rowsRead, String cond) {
    }

    static List<Scan> scans(List<String> plan) {
        List<Scan> out = new ArrayList<>();
        java.util.Deque<int[]> heaps = new java.util.ArrayDeque<>();        // {indent, index into names} of the Bitmap Heap Scans above
        List<String> heapTables = new ArrayList<>();
        for (int i = 0; i < plan.size(); i++) {
            String l = plan.get(i), t = l.strip();
            int k = indent(l);
            while (!heaps.isEmpty() && heaps.peek()[0] >= k && (t.startsWith("->") || t.startsWith("SubPlan") || t.startsWith("CTE ") || t.startsWith("InitPlan"))) {
                heaps.pop();
            }
            var m = SCAN.matcher(t);
            if (!m.find()) {
                continue;
            }
            String kind = m.group(1), index = m.group(2), on = m.group(3), table;
            if (kind.equals("Bitmap Index Scan")) {
                index = on;
                table = heaps.isEmpty() ? "?" : heapTables.get(heaps.peek()[1]);
            } else {
                table = on;
            }
            StringBuilder cond = new StringBuilder();
            double removed = 0;
            for (int j = i + 1; j < plan.size(); j++) {
                String u = plan.get(j).strip();
                if (indent(plan.get(j)) <= k || u.startsWith("->") || u.startsWith("SubPlan") || u.startsWith("CTE ") || u.startsWith("InitPlan")) {
                    break;
                }
                if (u.startsWith("Index Cond:")) {
                    cond.append(u);
                }
                var r = java.util.regex.Pattern.compile("^Rows Removed by (?:Filter|Index Recheck): ([0-9.]+)").matcher(u);
                if (r.find()) {
                    removed += Double.parseDouble(r.group(1));
                }
            }
            Set<String> keyed = new TreeSet<>();
            for (String c : COLUMNS) {
                if (java.util.regex.Pattern.compile("(?<![.\\w])" + c + "\\b").matcher(cond).find()) {
                    keyed.add(c);
                }
            }
            var a = ACTUAL.matcher(t);
            double read = a.find() ? Long.parseLong(a.group(2)) * (Double.parseDouble(a.group(1)) + removed) : 0;
            out.add(new Scan(kind, table, index, keyed, read, cond.toString()));
            if (kind.equals("Bitmap Heap Scan")) {
                heapTables.add(table);
                heaps.push(new int[] {k, heapTables.size() - 1});
            }
        }
        return out;
    }

    /** The GiST's subtree read: {@code ltree_path <@ x} (or {@code x @> ltree_path}, as PostgreSQL may print it commuted). */
    static final java.util.regex.Pattern GIST_SUBTREE = java.util.regex.Pattern.compile("(?<![.\\w])ltree_path <@ |@> (?<![.\\w])ltree_path\\b");
    static boolean watched(String table) {
        return WATCHED.matcher("on " + table).find();
    }

    /** Rule B: each keyed read of a watched table names an allowed index with every listed column in its Index Cond. */
    static List<String> unkeyedReads(List<Scan> scans) {
        List<String> out = new ArrayList<>();
        for (Scan s : scans) {
            if (s.table().equals("?")) {
                out.add(s.kind() + " using " + s.index() + ": no Bitmap Heap Scan above it names its table");
                continue;
            }
            if (!watched(s.table()) || s.index() == null) {
                continue;
            }
            if (s.table().equals("library_nodes")) {
                // library_nodes_pkey by node_id, library_nodes_ltree_path_key by ltree_path; the GiST only with <@ in its cond (the INCLUDE
                // branch's subtree read, cut to the reader's ranges): any other use, an ancestor looked up through it, is a finding (onPath ruling)
                boolean ok = switch (s.index()) {
                    case "library_nodes_pkey" -> s.keyed().contains("node_id");
                    case "library_nodes_ltree_path_key" -> s.keyed().contains("ltree_path");
                    case "library_nodes_path_gist" -> GIST_SUBTREE.matcher(s.cond()).find();
                    default -> false;
                };
                if (!ok) {
                    out.add(s.kind() + " using " + s.index() + " on library_nodes with " + s.cond() + ": library_nodes is read by library_nodes_pkey "
                            + "(node_id), library_nodes_ltree_path_key (ltree_path), or library_nodes_path_gist with <@ in its cond");
                }
                continue;
            }
            List<String> need = KEYED.get(s.index());
            if (need == null || !s.index().startsWith(s.table())) {
                out.add(s.kind() + " using " + s.index() + " on " + s.table() + ": not an index a member read may take");
            } else if (!s.keyed().containsAll(need)) {
                out.add(s.kind() + " using " + s.index() + " on " + s.table() + " is keyed by " + s.keyed() + ", needs " + need);
            }
        }
        return out;
    }

    /** Rule C: the reads, as (table, index, columns in the Index Cond), whatever node kind carries them. */
    static Set<String> reads(List<Scan> scans) {
        Set<String> out = new TreeSet<>();
        for (Scan s : scans) {
            if (watched(s.table()) && s.index() != null) {
                out.add(s.table() + " / " + s.index() + " / " + s.keyed());
            }
        }
        return out;
    }

    /** Rule D: rows read from each watched table (scan nodes on the table itself; a Bitmap Index Scan is counted at its heap scan). */
    static Map<String, Double> rowsRead(List<Scan> scans) {
        Map<String, Double> out = new java.util.TreeMap<>();
        for (Scan s : scans) {
            if (watched(s.table()) && !s.kind().equals("Bitmap Index Scan")) {
                out.merge(s.table(), s.rowsRead(), Double::sum);
            }
        }
        return out;
    }

    /** The plan's total shared buffers (hit and read), from its first Buffers line. */
    static long buffers(List<String> plan) {
        for (String l : plan) {
            var m = java.util.regex.Pattern.compile("Buffers: shared hit=(\\d+)(?: read=(\\d+))?").matcher(l);
            if (m.find()) {
                return Long.parseLong(m.group(1)) + (m.group(2) == null ? 0 : Long.parseLong(m.group(2)));
            }
        }
        return -1;
    }

    /**
     * What a plan may not do to the tables whose size follows hidden content: scan one whole (a Seq Scan), or hash one into a subplan (a hashed
     * subplan reads every row of its key range, all of a Shelf's matches say, to answer one candidate). No allowance: rows closed after knownAt
     * are read by Shelf through {@code shelf_members_shelf_closed} and {@code shelf_members_shelf_closed_at}, so a Seq Scan of shelf_members for
     * them is a finding like any other.
     */
    static List<String> wholeReads(List<String> plan) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < plan.size(); i++) {
            String l = plan.get(i), t = l.strip();
            int k = indent(l);
            if (t.contains("Seq Scan") && WATCHED.matcher(t).find()) {
                StringBuilder detail = new StringBuilder();
                for (int j = i + 1; j < plan.size() && indent(plan.get(j)) > k && !plan.get(j).strip().startsWith("->"); j++) {
                    detail.append(plan.get(j));
                }
                out.add(t.replaceAll("\\s*\\(cost=.*$", "") + (detail.isEmpty() ? "" : " " + detail.toString().strip()));
            }
            // a Hash node over a watched table either hashes a whole scan (caught above) or a keyed read; the hashed subplan is the case that
            // reads every row of a key range (all of a Shelf's matches) to answer one candidate
            boolean hash = t.matches("^(?:->\\s+)?Hash\\s+\\(.*");
            String subplan = null;
            var hashed = java.util.regex.Pattern.compile("hashed SubPlan (\\d+)").matcher(t);
            if (hashed.find()) {
                subplan = "SubPlan " + hashed.group(1);
            }
            if (hash || subplan != null) {
                int from = i, depth = k;
                if (subplan != null) {
                    from = -1;
                    for (int j = 0; j < plan.size(); j++) {
                        if (plan.get(j).strip().equals(subplan)) {
                            from = j;
                            depth = indent(plan.get(j));
                            break;
                        }
                    }
                }
                for (int j = from + 1; from >= 0 && j < plan.size() && indent(plan.get(j)) > depth; j++) {
                    String u = plan.get(j).strip();
                    if (u.startsWith("->") && WATCHED.matcher(u).find()) {
                        out.add(t.replaceAll("\\s*\\(cost=.*$", "") + " over " + u.replaceAll("\\s*\\(cost=.*$", ""));
                    }
                }
            }
        }
        return out;
    }

    static String membersSql(int world, UUID shelf) {
        Instant now = Instant.now();
        return MembershipSql.members(resolved(world, shelf, now), RITA_READS, NodeScope.NONE, now, now, null, 200);
    }

    /**
     * Load-independent: the members query's plan for DYN, STAT and the Pub Shelf in both worlds (EXPLAIN (ANALYZE, BUFFERS) after 20 warm runs).
     * The reader sees time, not the plan, so the plans may differ in node kinds; what they read may not follow the plants:
     * <ul>
     * <li>A. no Seq Scan of a watched table (shelf_matches, library_nodes, shelf_members, shelf_volume_index), no hashed SubPlan over one, no
     * Hash whose hashed side scans one, in either world;</li>
     * <li>B. every Index Scan, Index Only Scan and Bitmap Index Scan of a watched table names an allowed index with every listed column in its
     * Index Cond ({@link #KEYED}; library_nodes through library_nodes_pkey by node_id, library_nodes_ltree_path_key by ltree_path, or
     * library_nodes_path_gist with {@code <@} in its cond), in either world;</li>
     * <li>C. the reads, as (table, index, columns in the Index Cond), are the same set in both worlds, whatever node kinds carry them;</li>
     * <li>D. rows read from each watched table, loops × (rows + removed by filter + removed by index recheck), exceed world 0's in world 1 by
     * no more than the stated residuals ({@link #residual}).</li>
     * </ul>
     * The plans are printed and the buffers recorded beside the gate, not asserted.
     */
    @Test
    @Order(0)
    @V7(family = "timing")
    void theMembersQueryReadsByKeyFromTheReadersSideInBothWorlds() throws Exception {
        List<String> findings = new ArrayList<>();
        Map<String, Object> figures = new java.util.LinkedHashMap<>();
        for (var e : Map.of("dyn", dyn, "stat", stat, "wing", wing).entrySet()) {
            for (int w = 0; w < 2; w++) {
                for (int i = 0; i < 20; i++) {
                    explain(w, membersSql(w, e.getValue()));                // warm, so the buffers counted are the plan's, not the first read's
                }
            }
            List<String> p0 = explain(0, membersSql(0, e.getValue())), p1 = explain(1, membersSql(1, e.getValue()));
            List<Scan> s0 = scans(p0), s1 = scans(p1);
            for (int w = 0; w < 2; w++) {
                for (String r : wholeReads(w == 0 ? p0 : p1)) {
                    findings.add(e.getKey() + " in world " + w + " (A): " + r);
                }
                for (String r : unkeyedReads(w == 0 ? s0 : s1)) {
                    findings.add(e.getKey() + " in world " + w + " (B): " + r);
                }
            }
            if (!reads(s0).equals(reads(s1))) {
                findings.add(e.getKey() + " (C): the reads change with the plants: " + reads(s0) + " against " + reads(s1));
            }
            Map<String, Double> r0 = rowsRead(s0), r1 = rowsRead(s1);
            Map<String, Long> allowed = residual(e.getKey());
            for (String table : new TreeSet<>(r1.keySet())) {
                double before = r0.getOrDefault(table, 0.0), after = r1.get(table);
                if (after - before > allowed.getOrDefault(table, 0L)) {
                    findings.add(e.getKey() + " (D): " + table + " rows read " + after + " in world 1 against " + before + " in world 0, residual "
                            + allowed.getOrDefault(table, 0L));
                }
            }
            figures.put(e.getKey() + "BuffersWorld0", buffers(p0));
            figures.put(e.getKey() + "BuffersWorld1", buffers(p1));
            figures.put(e.getKey() + "RowsReadWorld0", r0.toString());
            figures.put(e.getKey() + "RowsReadWorld1", r1.toString());
            System.out.println("Leakage v7 plan " + e.getKey() + " world 0:\n" + String.join("\n", p0) + "\nworld 1:\n" + String.join("\n", p1));
        }
        LeakageV7Recorder.measured("timing", "the members query's plan, both worlds", "EXPLAIN (ANALYZE, BUFFERS) after 20 warm runs; rows read by "
                + "watched table asserted (rule D), buffers recorded only", figures);
        assertEquals(List.of(), findings);
    }

    @Test
    @Order(1)
    void membersWith50000HiddenMatchesAgainstNone() throws Exception {
        assertEquals(VISIBLE, members(0, RITA).size(), "Rita's members are the visible Volumes");
        LeakageV7Recorder.residual("timing", "a visible Volume whose only match is a held Edition", "costs one reader_edition probe (S13 §3, in LIMITS); "
                + "it is among the second world's plants, so probe 1 gates it", LeakageV7.figures("volumes", 1));
        probe("1. members, 50,000 hidden matches against none", true, () -> members(0, RITA), () -> members(1, RITA));
    }

    @Test
    @Order(2)
    void aHiddenShelfAgainstANonexistentOne() throws Exception {
        probe("2. a hidden Shelf id against a nonexistent one", true, () -> refusal(() -> shelves[1].get(RITA, hidden), hidden),
                () -> refusal(() -> shelves[1].get(RITA, MISSING), MISSING));
    }

    @Test
    @Order(3)
    void addingAHiddenNodeAgainstAMissingOne() throws Exception {
        probe("3. adding a hidden node against a missing one", true,
                () -> refusal(() -> shelves[1].addMembers(CLEO, narrow, List.of(new PgShelves.MemberSpec(HIDDEN_NODE, null, null))), HIDDEN_NODE),
                () -> refusal(() -> shelves[1].addMembers(CLEO, narrow, List.of(new PgShelves.MemberSpec(GHOST, null, null))), GHOST));
    }

    @Test
    @Order(4)
    void aShelfScopedGraphQueryHiddenHeavyAgainstEmpty() throws Exception {
        assertEquals(VISIBLE, graphQuery(0).size());
        probe("4. a shelf-scoped graph query, hidden-heavy against empty", true, () -> graphQuery(0), () -> graphQuery(1));
    }

    @Test
    @Order(5)
    void factsOnAShelf() throws Exception {
        assertEquals(2 * VISIBLE, facts(0).size(), "Rita's facts on the Shelf are the visible members'");
        LeakageV7Recorder.residual("timing", "a static Shelf's hidden INCLUDE rows", "each member row of the Shelf is read once by key to learn whether "
                + "the reader reaches its node (one primary-key probe a row, Den and the Vault's Wing here); what is under a hidden member costs nothing",
                LeakageV7.figures("hiddenMemberRows", 2));
        probe("5. facts?shelf=, hidden-heavy against empty", true, () -> facts(0), () -> facts(1));
    }

    @Test
    @Order(6)
    void previewOfARuleMatchingOnlyHiddenContentAgainstOneMatchingNothing() throws Exception {
        assertFalse(shelves[1].preview(WES, HIDDEN_ONLY, 50).isEmpty(), "the rule matches the hidden plants, so the probe is one that would see them");
        probe("6. preview, a rule matching only hidden content against one matching nothing", true,
                () -> shelves[1].preview(RITA, HIDDEN_ONLY, 50).toString(), () -> shelves[1].preview(RITA, NOTHING, 50).toString());
    }

    @Test
    @Order(7)
    void searchOnAShelfByWords() throws Exception {
        List<Long> seen = in(0, c -> words(c, onShelf(0, c)));
        assertFalse(seen.isEmpty());
        probe("7a. search with shelf=, 10,000 hidden member passages against none (words scope)", true, () -> in(0, c -> words(c, onShelf(0, c))),
                () -> in(1, c -> words(c, onShelf(1, c))));
    }

    @Test
    @Order(8)
    void searchOnAShelfByMeaning() throws Exception {
        assertFalse(in(0, c -> MeaningLane.search(c, onShelf(0, c), query, MODEL).ids()).isEmpty());
        probe("7b. search with shelf=, 10,000 hidden member passages against none (meaning exact)", true,
                () -> in(0, c -> MeaningLane.search(c, onShelf(0, c), query, MODEL).ids()), () -> in(1, c -> MeaningLane.search(c, onShelf(1, c), query, MODEL).ids()));
    }

    static List<Long> words(Connection c, KeywordSearch.Scope scope) throws SQLException {
        return WordsLane.rank(c, scope, TERMS, l -> Bm25.uniform(), WordsLane.Route.SCOPE, KeywordSearch.MOST).hits().stream().map(Bm25.Hit::id).toList();
    }

    /**
     * The control: members read with the reader's scope left out in the planted world (every hidden match costs its probe) against Rita's in
     * the first; the gate must find it.
     */
    @Test
    @Order(9)
    @V7(control = true, timing = true)
    void theGateFindsAPlantedLeak() throws Exception {
        assertNotEquals(members(0, RITA), members(1, WES), "the planted leak reads the hidden matches");
        V7Timing.Result r = V7Timing.judgeControl("control: members with the reader's scope left out", () -> V7Timing.time(() -> members(0, RITA)),
                () -> V7Timing.time(() -> members(1, WES)));
        V7Timing.requireFinding("timing", r);
    }

    /**
     * The second control (S13 review item 3, before the quiet run): Rita's members door against itself in the same world, one side slowed by twice
     * the gate. Found, the gate could see a 1 ms leak on this machine today; unseen, a SHARED run is VOID.
     */
    @Test
    @Order(9)
    @V7(control = true, timing = true, twiceGate = true)
    void theGateFindsAPlantedShiftOfTwiceTheGate() throws Exception {
        V7Timing.Result r = V7Timing.judgeTwiceGate("control: members against themselves, one side slowed by twice the gate",
                () -> V7Timing.time(() -> members(0, RITA)), () -> V7Timing.time(() -> members(0, RITA)));
        V7Timing.requireTwiceGate("timing", r);
    }

    /** Probe 8 (v6's, kept): the catalogue with 50,000 hidden Editions, their passages, facts and graphs, and 1,000 hidden Shelves, against none. */
    @Test
    @Order(10)
    void membersWithAHiddenCatalogueAgainstNone() throws Exception {
        assertEquals(members(2, RITA), members(0, RITA), "the hidden catalogue changes nothing Rita reads");
        probe("8. members, a hidden catalogue (50,000 Editions, 1,000 Shelves) against none", true, () -> members(2, RITA), () -> members(0, RITA));
    }

    /** Probe 9: a Wing Rita reads that is a member of 1,000 hidden Shelves, against one that is a member of none. */
    @Test
    @Order(11)
    void membersOfAWingThatIsAMemberOf1000HiddenShelvesAgainstNone() throws Exception {
        assertEquals(VISIBLE + 1, members(0, RITA, wing).size(), "Rita's members of the Pub Shelf: the visible Volumes and R (its @1)");
        probe("9. members, a Wing in 1,000 hidden Shelves against in none", true, () -> members(0, RITA, wing), () -> members(1, RITA, wing));
    }
}
