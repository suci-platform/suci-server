// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Readers' search copy ({@code chunk_index}) holds the passages of exactly the Editions the publication rule shows now: after every change, in
 * its transaction, for changes made at once by several writers, and across window boundaries (hidden at the boundary, refreshed by the sweep).
 */
class ChunkIndexTest {

    /** What readers may search now. */
    static final String SERVED = "SELECT chunk_id FROM chunk_index WHERE window_to IS NULL OR window_to > clock_timestamp()";
    /** What the publication rule shows now. */
    static final String RULE = "SELECT k.chunk_id FROM catalog_chunks k JOIN catalog_cards cc USING (card_id) WHERE cc.card_id = "
            + "reader_edition(cc.volume_node_id, clock_timestamp(), clock_timestamp())";
    static final int VOLUMES = 6;

    static TestDatabase db;
    static final List<String> VOLS = new ArrayList<>();

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        try (Connection c = open(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES ('o=Bank', 'o_Bank', ARRAY['o'], 'LIBRARY', 'Bank')");
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
            for (int i = 0; i < VOLUMES + 1; i++) {
                st.execute("INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES ('cn=V" + i + ",o=Bank', 'o_Bank.cn_V" + i
                        + "', ARRAY['o','cn'], 'VOLUME', 'V')");
                VOLS.add(one(c, "SELECT node_id::text FROM library_nodes WHERE call_number = 'cn=V" + i + ",o=Bank'"));
            }
        }
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static Connection open() throws SQLException {
        Connection c = db.raw();
        try (Statement st = c.createStatement()) {
            st.execute("SET search_path = suci");
        }
        return c;
    }

    static String one(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    static void run(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    /** A new Edition of {@code vol} with two passages; its window opens and shuts after these many milliseconds (null: no bound). */
    static String edition(Connection c, String vol, Integer from, Integer to) throws SQLException {
        String card = one(c, "INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, protection, "
                + "lake_format, lake_snapshot_ref, edition_graph_uri, effective_at, expires_at) SELECT '" + vol + "', COALESCE(max(version_num), 0) + 1, gen_random_uuid()::text, "
                + "repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:g', " + in(from) + ", " + in(to) + " FROM catalog_cards WHERE volume_node_id = '" + vol
                + "' RETURNING card_id::text");
        List<PgChunks.Row> rows = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            rows.add(new PgChunks.Row(i, "TEXT", "und", "", "char=0,1", 1, "s", "1", "x", null));
        }
        PgChunks.write(c, UUID.fromString(card), rows, "1");
        return card;
    }

    static String in(Integer ms) {
        return ms == null ? "NULL::timestamptz" : "clock_timestamp() + interval '" + ms + " milliseconds'";
    }

    static void event(Connection c, String card, String kind) throws SQLException {
        run(c, "INSERT INTO edition_events (card_id, kind, actor, at) VALUES ('" + card + "', '" + kind + "', 'test', clock_timestamp())");
    }

    static String missing(Connection c) throws SQLException {
        return one(c, "SELECT count(*) FROM (" + RULE + " EXCEPT " + SERVED + ") x");
    }

    /** Documents whose {@code passages} is not the number of their passages in the copy (search chooses its route by it). */
    static String miscounted(Connection c) throws SQLException {
        return one(c, "SELECT count(*) FROM chunk_index_documents d WHERE d.passages <> (SELECT count(*) FROM chunk_index i WHERE i.volume_node_id = d.volume_node_id)");
    }

    /** Rows and documents whose scope keys are not where the document sits, and rows whose language group is not their language's. */
    static String miskeyed(Connection c) throws SQLException {
        return one(c, "SELECT (SELECT count(*) FROM chunk_index i, chunk_index_keys(i.volume_node_id) k WHERE (i.wing_node_id, i.shelf_node_id) IS DISTINCT FROM "
                + "(k.wing, k.shelf) OR i.lang_group <> CASE WHEN i.lang IN ('en', 'fr', 'de') THEN i.lang ELSE 'und' END) + (SELECT count(*) FROM chunk_index_documents d, "
                + "chunk_index_keys(d.volume_node_id) k WHERE d.passages > 0 AND (d.library_id, d.wing_node_id, d.shelf_node_id) IS DISTINCT FROM (k.library, k.wing, k.shelf))");
    }

    @Test
    void aMoveTakesTheScopeKeysWithItInItsTransaction() throws Exception {
        PgDirectory dir = new PgDirectory(db.ds);
        PgStacks stacks = new PgStacks(db.ds);
        dir.add(CallNumber.parse("o=Mv"), NodeType.LIBRARY, "Mv");
        for (String w : List.of("ou=A,o=Mv", "ou=B,o=Mv")) {
            dir.add(CallNumber.parse(w), NodeType.WING, "W");
        }
        dir.add(CallNumber.parse("ou=S,ou=A,o=Mv"), NodeType.STACK, "S");
        dir.add(CallNumber.parse("ou=T,ou=B,o=Mv"), NodeType.STACK, "T");
        String vol = dir.add(CallNumber.parse("cn=D,ou=S,ou=A,o=Mv"), NodeType.VOLUME, "D").id().toString();
        try (Connection c = open()) {
            event(c, edition(c, vol, null, null), "PUBLISHED");
            String keys = "SELECT DISTINCT w.call_number || ' ' || s.call_number FROM chunk_index i JOIN library_nodes w ON w.node_id = i.wing_node_id "
                    + "JOIN library_nodes s ON s.node_id = i.shelf_node_id WHERE i.volume_node_id = '" + vol + "'";
            assertEquals("ou=A,o=Mv ou=S,ou=A,o=Mv", one(c, keys));
            assertEquals("2", one(c, "SELECT passages FROM chunk_index_documents d WHERE d.volume_node_id = '" + vol + "' AND d.wing_node_id = (SELECT node_id FROM "
                    + "library_nodes WHERE call_number = 'ou=A,o=Mv')"));
            stacks.move(CallNumber.parse("ou=S,ou=A,o=Mv"), CallNumber.parse("ou=S,ou=B,o=Mv"), "u");
            assertEquals("ou=B,o=Mv ou=S,ou=B,o=Mv", one(c, keys), "a Stack moved to another Wing takes its documents' rows");
            stacks.move(CallNumber.parse("cn=D,ou=S,ou=B,o=Mv"), CallNumber.parse("cn=D,ou=T,ou=B,o=Mv"), "u");
            assertEquals("ou=B,o=Mv ou=T,ou=B,o=Mv", one(c, keys), "a document moved to another Stack");
            assertEquals("0", miskeyed(c));
        }
    }

    static String leaked(Connection c) throws SQLException {
        return one(c, "SELECT count(*) FROM (" + SERVED + " EXCEPT " + RULE + ") x");
    }

    @Test
    void theCopyFollowsThePublicationRuleThroughRandomChanges() throws SQLException {
        long seed = 20261221L;
        Random r = new Random(seed);
        int shown = 0;
        try (Connection c = open()) {
            List<String> cards = new ArrayList<>();
            for (int i = 0; i < 300; i++) {
                String vol = VOLS.get(r.nextInt(VOLUMES));
                int what = cards.isEmpty() ? 0 : r.nextInt(10);
                c.setAutoCommit(false);
                if (what < 4) {
                    String card = edition(c, vol, null, null);
                    cards.add(card);
                    if (r.nextInt(4) > 0) {
                        event(c, card, "PUBLISHED");
                    }
                } else if (what < 9) {
                    event(c, cards.get(r.nextInt(cards.size())), List.of("PUBLISHED", "QUARANTINED", "RELEASED", "SHREDDED", "HELD").get(what - 4));
                } else {
                    run(c, "UPDATE volume_windows SET tx_to = clock_timestamp() WHERE volume_node_id = '" + vol + "' AND tx_to IS NULL");
                    run(c, "INSERT INTO volume_windows (volume_node_id, expires_at, set_by, tx_from) VALUES ('" + vol + "', now() + interval '"
                            + (r.nextBoolean() ? "1 day" : "-1 day") + "', 'u', clock_timestamp())");
                }
                String at = "seed " + seed + ", change " + i + " (" + what + "): ";
                assertEquals("0", leaked(c), at + "nothing hidden is served, before the commit");
                assertEquals("0", missing(c), at + "nothing shown is missing");
                assertEquals("0", miscounted(c), at + "each document's count is what the copy holds");
                assertEquals("0", miskeyed(c), at + "every row has its document's scope keys");
                if (r.nextInt(5) == 0) {
                    c.rollback();
                    cards.removeIf(k -> !exists(c, k));
                    assertEquals("0", leaked(c), at + "after a rollback");
                    assertEquals("0", missing(c), at + "after a rollback");
                    assertEquals("0", miscounted(c), at + "after a rollback");
                } else {
                    c.commit();
                }
                shown += Integer.parseInt(one(c, "SELECT count(*) FROM chunk_index"));
            }
        }
        assertTrue(shown > 300, "the test had something to serve: " + shown);
    }

    static boolean exists(Connection c, String card) {
        try {
            return one(c, "SELECT 1 FROM catalog_cards WHERE card_id = '" + card + "'") != null;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aChangeThatWaitedForAnotherSeesIt() throws Exception {
        String vol = VOLS.get(VOLUMES);
        try (Connection a = open(); Connection b = open(); Connection see = open(); ExecutorService pool = Executors.newSingleThreadExecutor()) {
            String one = edition(a, vol, null, null);
            event(a, one, "PUBLISHED");
            String two = edition(a, vol, null, null);
            b.setAutoCommit(false);
            one(b, "SELECT now()");                                 // b's transaction, and its now(), begin first
            a.setAutoCommit(false);
            event(a, two, "PUBLISHED");
            Future<Void> waits = pool.submit((Callable<Void>) () -> {
                event(b, one, "QUARANTINED");
                b.commit();
                return null;
            });
            long until = System.nanoTime() + 5_000_000_000L;
            while (!"1".equals(one(see, "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'"))) {
                assertTrue(System.nanoTime() < until, "b waits for a's document");
                Thread.sleep(10);
            }
            a.commit();
            waits.get();
            assertEquals("0", leaked(see));
            assertEquals("0", missing(see), "the second Edition, committed while b waited, is still served");
            assertEquals(two, one(see, "SELECT DISTINCT cc.card_id::text FROM chunk_index i JOIN catalog_cards cc USING (card_no) WHERE i.volume_node_id = '" + vol + "'"));
            see.setAutoCommit(true);
            run(see, "DELETE FROM catalog_chunks WHERE card_id = '" + two + "'");
            assertEquals("0", one(see, "SELECT count(*) FROM chunk_index WHERE volume_node_id = '" + vol + "'"), "a deleted passage leaves the copy with it");
            run(see, "SELECT chunk_index_refresh('" + vol + "')");
            assertEquals("0", one(see, "SELECT passages FROM chunk_index_documents WHERE volume_node_id = '" + vol + "'"), "and the next refresh counts none");
        }
    }

    @Test
    void whereSearchIsOffNothingIsKeptOrWrittenEvenByAWriterAlreadyAtWork() throws Exception {
        try (Connection c = open(); Connection writer = open(); ExecutorService pool = Executors.newSingleThreadExecutor()) {
            for (String n : List.of("Mnpi|cn=Mnpi,o=Bank|o_Bank.cn_Mnpi|WING", "S|cn=S,cn=Mnpi,o=Bank|o_Bank.cn_Mnpi.cn_S|VOLUME", "T|cn=T,o=Bank|o_Bank.cn_T|VOLUME")) {
                String[] f = n.split("\\|");
                run(c, "INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES ('" + f[1] + "', '" + f[2]
                        + "', array_fill('cn'::text, ARRAY[nlevel('" + f[2] + "'::ltree)]), '" + f[3] + "', '" + f[0] + "')");
            }
            String in = one(c, "SELECT node_id::text FROM library_nodes WHERE display_name = 'S'"), out = one(c, "SELECT node_id::text FROM library_nodes WHERE display_name = 'T'");
            event(c, edition(c, in, null, null), "PUBLISHED");
            event(c, edition(c, out, null, null), "PUBLISHED");
            String count = "SELECT count(*) FROM catalog_chunks JOIN catalog_cards cc USING (card_id) WHERE cc.volume_node_id = '";
            assertEquals("2", one(c, count + in + "'"));
            writer.setAutoCommit(false);
            edition(writer, in, null, null);                        // written, not committed yet
            Future<Void> off = pool.submit((Callable<Void>) () -> {
                run(c, "INSERT INTO search_off (node_id, set_by, reason) SELECT node_id, 'u', 'inside information' FROM library_nodes WHERE display_name = 'Mnpi'");
                return null;
            });
            Thread.sleep(300);
            assertTrue(!off.isDone(), "it waits for the writer");
            writer.commit();
            off.get();
            assertEquals("0", one(c, count + in + "'"), "both Editions' passages are gone");
            assertEquals("0", one(c, "SELECT count(*) FROM chunk_index WHERE volume_node_id = '" + in + "'"));
            event(c, edition(c, in, null, null), "PUBLISHED");
            assertEquals("0", one(c, count + in + "'"), "and none is written");
            assertEquals("2", one(c, "SELECT count(*) FROM chunk_index WHERE volume_node_id = '" + out + "'"), "the document beside it is untouched");
            run(c, "UPDATE library_nodes SET ltree_path = 'o_Bank.cn_Mnpi.cn_T', call_number = 'cn=T,cn=Mnpi,o=Bank', rdn_types = ARRAY['o','cn','cn'] WHERE display_name = 'T'");
            run(c, "SELECT search_off_apply('" + out + "')");
            assertEquals("0", one(c, count + out + "'"), "moved to where search is off");
        }
    }

    @Test
    void aWindowThatShutsHidesAtOnceAndTheSweepShowsWhatOpened() throws Exception {
        try (Connection c = open()) {
            run(c, "INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES ('cn=W,o=Bank', 'o_Bank.cn_W', ARRAY['o','cn'], 'VOLUME', 'W')");
            String vol = one(c, "SELECT node_id::text FROM library_nodes WHERE call_number = 'cn=W,o=Bank'");
            String served = "SELECT count(*) FROM (" + SERVED + " AND FALSE UNION ALL SELECT chunk_id FROM chunk_index WHERE volume_node_id = '" + vol
                    + "' AND (window_to IS NULL OR window_to > clock_timestamp())) x";
            String first = edition(c, vol, null, null);
            event(c, first, "PUBLISHED");
            String next = edition(c, vol, 1500, 3000);
            event(c, next, "PUBLISHED");
            assertEquals("2", one(c, served), "the first Edition until the next takes effect");
            assertEquals("0", one(c, "SELECT chunk_index_sweep(100)"), "nothing is due");
            Thread.sleep(1600);
            assertEquals("0", one(c, served), "past the boundary the old one is not served, sweep or no sweep");
            assertEquals("1", one(c, "SELECT chunk_index_sweep(100)"));
            assertEquals(next, one(c, "SELECT DISTINCT cc.card_id::text FROM chunk_index i JOIN catalog_cards cc USING (card_no) WHERE i.volume_node_id = '" + vol + "'"));
            assertEquals("2", one(c, served));
            Thread.sleep(1600);
            assertEquals("0", one(c, served), "expired");
            assertEquals("1", one(c, "SELECT chunk_index_sweep(100)"));
            assertEquals("0", one(c, "SELECT count(*) FROM chunk_index WHERE volume_node_id = '" + vol + "'"), "and an expired Edition brings nothing back");
            assertEquals("0", one(c, "SELECT passages FROM chunk_index_documents WHERE volume_node_id = '" + vol + "'"));
            assertEquals("0", one(c, "SELECT chunk_index_sweep(100)"));
        }
    }
}
