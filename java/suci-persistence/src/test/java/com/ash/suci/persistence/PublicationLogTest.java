// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Schema 0.19.0 (Sprint 10): {@code catalog_cards.card_no}, the append-only {@code publication_log} written by the changing transaction, the
 * notifications on {@code suci_visibility} and {@code suci_graph}, and {@link OutboxCursor} reading the log in position order without
 * skipping a late commit. On the relay's own PostgreSQL ({@code SUCI_TEST_RELAY_DB_URL}): a cursor waits for the server-wide snapshot
 * horizon, which another build's long transaction on the shared server would hold back.
 */
class PublicationLogTest {

    static String admin;
    static String user;
    static String password;
    static String name;
    static String url;
    static PGSimpleDataSource ds;
    static String volume;
    static String other;
    static String third;

    @BeforeAll
    static void build() throws SQLException {
        admin = System.getenv().getOrDefault("SUCI_TEST_RELAY_DB_URL", System.getenv("SUCI_TEST_DB_URL"));
        Assumptions.assumeTrue(admin != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_pl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, password)) {
            SchemaFile.build(c);
        }
        ds = new PGSimpleDataSource();
        ds.setUrl(url);
        ds.setUser(user);
        ds.setPassword(password);
        ds.setCurrentSchema("suci");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES "
                    + "('o=Bank', 'o_Bank', ARRAY['o'], 'LIBRARY', 'Bank'), ('cn=A,o=Bank', 'o_Bank.cn_A', ARRAY['o','cn'], 'VOLUME', 'A'), "
                    + "('cn=B,o=Bank', 'o_Bank.cn_B', ARRAY['o','cn'], 'VOLUME', 'B'), "
                    + "('cn=C,o=Bank', 'o_Bank.cn_C', ARRAY['o','cn'], 'VOLUME', 'C')");
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
            volume = PublicationRuleTest.nodeId(st, com.ash.suci.core.CallNumber.parse("cn=A,o=Bank"));
            other = PublicationRuleTest.nodeId(st, com.ash.suci.core.CallNumber.parse("cn=B,o=Bank"));
            third = PublicationRuleTest.nodeId(st, com.ash.suci.core.CallNumber.parse("cn=C,o=Bank"));
        }
    }

    @AfterAll
    static void drop() throws SQLException {
        if (name != null) {
            try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            }
        }
    }

    static int version;

    @BeforeEach
    void cards() throws SQLException {
        try (Connection c = ds.getConnection()) {
            for (int i = 0; i < 3; i++) {
                version++;
                for (String vol : List.of(volume, other, third)) {
                    PublicationRuleTest.card(c, vol, version, "2027-01-01T00:00Z");
                }
            }
        }
    }

    @Test
    void cardNumbersAreDenseUniqueAndNeverGivenByTheWriter() throws SQLException {
        List<Long> nos = longs("SELECT card_no FROM catalog_cards ORDER BY card_no");
        assertEquals(nos.size(), new TreeSet<>(nos).size());
        for (int i = 1; i < nos.size(); i++) {
            assertEquals(nos.get(i - 1) + 1, nos.get(i), "dense: " + nos);
        }
        SQLException e = assertThrows(SQLException.class, () -> exec("INSERT INTO catalog_cards (card_no, volume_node_id, version_num, edition_dn, sha256, "
                + "signature, signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) VALUES (1, '" + volume
                + "', 999, 'x', repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:g')"));
        assertEquals("428C9", e.getSQLState(), "GENERATED ALWAYS: " + e.getMessage());
    }

    @Test
    void editionEventsAndWindowsAreLoggedInTheirTransactionAndAnnounced() throws SQLException {
        try (Connection listen = DriverManager.getConnection(url, user, password); Statement l = listen.createStatement()) {
            l.execute("LISTEN suci_visibility");
            long head = head();
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                event(c, version - 2, "PUBLISHED");
                event(c, version - 1, "PUBLISHED");
                event(c, version - 1, "HELD");                        // logged for curators (S12); a reader sees no change
                event(c, version - 1, "QUARANTINED");
                assertEquals(head + 4, head(c), "written by the changing transaction");
                c.commit();
            }
            exec("INSERT INTO volume_windows (volume_node_id, expires_at, set_by) VALUES ('" + other + "', now() + interval '1 day', 'u')");
            exec("UPDATE volume_windows SET tx_to = now() WHERE volume_node_id = '" + other + "' AND tx_to IS NULL");
            List<String> rows = new ArrayList<>();
            try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                    "SELECT kind, volume_node_id::text, card_id IS NOT NULL, tx_id IS NOT NULL FROM publication_log WHERE position > " + head + " ORDER BY position")) {
                while (rs.next()) {
                    rows.add(rs.getString(1) + " " + (rs.getString(2).equals(volume) ? "A" : "B") + " " + rs.getBoolean(3) + " " + rs.getBoolean(4));
                }
            }
            assertEquals(List.of("PUBLISHED A true true", "PUBLISHED A true true", "HELD A true true", "QUARANTINED A true true", "WINDOW B false true",
                    "WINDOW B false true"), rows);
            Set<String> heard = new TreeSet<>();
            long until = System.currentTimeMillis() + 5_000;
            while (heard.size() < 2 && System.currentTimeMillis() < until) {
                PGNotification[] ns = listen.unwrap(PGConnection.class).getNotifications(500);
                if (ns != null) {
                    for (PGNotification n : ns) {
                        heard.add(n.getParameter().equals(volume) ? "A" : n.getParameter().equals(other) ? "B" : n.getParameter());
                    }
                }
            }
            assertEquals(Set.of("A", "B"), heard, "each document announced on suci_visibility");
        }
    }

    @Test
    void theLogIsAppendOnly() throws SQLException {
        try (Connection c = ds.getConnection()) {
            event(c, version, "PUBLISHED");
        }
        assertThrows(SQLException.class, () -> exec("UPDATE publication_log SET kind = 'SHREDDED'"));
        assertThrows(SQLException.class, () -> exec("DELETE FROM publication_log"));
        assertThrows(SQLException.class, () -> exec("TRUNCATE publication_log"));
    }

    @Test
    void anOutboxWriteIsAnnouncedWithItsHighestPosition() throws SQLException {
        try (Connection listen = DriverManager.getConnection(url, user, password); Statement l = listen.createStatement()) {
            l.execute("LISTEN suci_graph");
            exec("INSERT INTO graph_outbox (change_id, kind, graph_iri, body) SELECT 'c-' || g || '-' || gen_random_uuid(), 'ADD_QUADS', 'urn:kg:t', '\\x00' "
                    + "FROM generate_series(1, 3) g");
            long top = longs("SELECT max(position) FROM graph_outbox").getFirst();
            PGNotification[] ns = null;
            long until = System.currentTimeMillis() + 5_000;
            while ((ns == null || ns.length == 0) && System.currentTimeMillis() < until) {
                ns = listen.unwrap(PGConnection.class).getNotifications(500);
            }
            assertNotNull(ns);
            assertEquals(1, ns.length, "one notification per statement");
            assertEquals(Long.toString(top), ns[0].getParameter());
        }
    }

    @Test
    void theCursorNeverSkipsAPositionThatCommitsLateAndPassesARolledBackGap() throws SQLException {
        OutboxCursor<String> cursor = new OutboxCursor<>("publication_log", "kind", rs -> rs.getString(2));
        long start = head();
        try (Connection low = open(); Connection high = open(); Connection gone = open()) {
            event(low, volume, version - 2, "PUBLISHED");                    // start + 1, still running
            event(gone, other, version - 1, "PUBLISHED");                   // start + 2, will roll back
            event(high, third, version, "QUARANTINED");                     // start + 3
            high.commit();
            try (Connection r = ds.getConnection()) {
                assertEquals(List.of(), cursor.next(r, start, 100), "start + 1 is still on its way");
            }
            low.commit();
            gone.rollback();
        }
        try (Connection r = ds.getConnection()) {
            List<OutboxCursor.Entry<String>> got = cursor.next(r, start, 100);
            assertEquals(1, got.size(), "the late one, then the gap is noticed: " + got);
            assertEquals(start + 1, got.getFirst().position());
            assertEquals(start + 2, cursor.waitingAt());
            got = cursor.next(r, start + 1, 100);
            assertEquals(List.of(start + 3), got.stream().map(OutboxCursor.Entry::position).toList(), "and passed once nothing older is running");
            assertEquals("QUARANTINED", got.getFirst().row());
            assertEquals(null, cursor.waitingAt());
            assertTrue(OutboxCursor.head(r, "publication_log") >= start + 3);
        }
        assertThrows(IllegalArgumentException.class, () -> new OutboxCursor<>("graph_outbox; drop table x", "", rs -> null));
    }

    @Test
    void aGapHeldByTheNewestTransactionIsWaitedForByAReaderInAutocommit() throws SQLException {
        aGapHeldByTheNewestTransactionIsWaitedFor(true);
    }

    @Test
    void aGapHeldByTheNewestTransactionIsWaitedForByAReaderInItsOwnTransaction() throws SQLException {
        aGapHeldByTheNewestTransactionIsWaitedFor(false);
    }

    /** The gap's transaction began after the one that committed, and nothing has ended since: it is above every finished transaction id. */
    private static void aGapHeldByTheNewestTransactionIsWaitedFor(boolean autocommit) throws SQLException {
        OutboxCursor<String> cursor = new OutboxCursor<>("publication_log", "kind", rs -> rs.getString(2));
        long start = head();
        try (Connection older = open(); Connection reader = open(); Connection newest = open()) {
            xid(older);
            if (!autocommit) {
                xid(reader);                                         // as the relay: its own id is taken before the gap's
            }
            event(newest, other, version - 1, "PUBLISHED");                 // start + 1, still running
            event(older, third, version, "QUARANTINED");                    // start + 2
            older.commit();
            reader.setAutoCommit(autocommit);
            for (int i = 0; i < 4; i++) {
                assertEquals(List.of(), cursor.next(reader, start, 100), "start + 1 is still on its way, read " + i);
                if (!autocommit) {
                    reader.commit();
                    xid(reader);
                }
            }
            newest.commit();
            if (!autocommit) {
                reader.commit();
            }
            assertEquals(List.of(start + 1, start + 2), cursor.next(reader, start, 100).stream().map(OutboxCursor.Entry::position).toList());
        }
    }

    /** A position is never held by a transaction without an id, which no snapshot would show: the id is taken first. */
    @Test
    void aWriterHasItsTransactionIdBeforeItTakesAPosition() throws SQLException {
        for (String insert : List.of("INSERT INTO publication_log (kind, volume_node_id) SELECT 'WINDOW', NULL::uuid WHERE false",
                "INSERT INTO graph_outbox (change_id, kind, graph_iri, body) SELECT 'x', 'DROP_GRAPH', 'urn:x', ''::bytea WHERE false")) {
            try (Connection c = open(); Statement st = c.createStatement()) {
                st.executeUpdate(insert);
                try (ResultSet rs = st.executeQuery("SELECT pg_current_xact_id_if_assigned()::text")) {
                    rs.next();
                    assertNotNull(rs.getString(1), insert);
                }
                c.rollback();
            }
        }
    }

    private static void xid(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("SELECT pg_current_xact_id()");
        }
    }

    private static Connection open() throws SQLException {
        Connection c = ds.getConnection();
        c.setAutoCommit(false);
        return c;
    }

    private static void event(Connection c, int v, String kind) throws SQLException {
        event(c, volume, v, kind);
    }

    /** Transactions open at once write about different documents: writers of one document take turns (chunk_index_refresh). */
    private static void event(Connection c, String vol, int v, String kind) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor) SELECT card_id, ?, 'test' FROM catalog_cards "
                + "WHERE volume_node_id = ?::uuid AND version_num = ?")) {
            ps.setString(1, kind);
            ps.setString(2, vol);
            ps.setInt(3, v);
            assertEquals(1, ps.executeUpdate());
        }
    }

    private static long head() throws SQLException {
        try (Connection c = ds.getConnection()) {
            return head(c);
        }
    }

    private static long head(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COALESCE(max(position), 0) FROM publication_log")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void exec(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static List<Long> longs(String sql) throws SQLException {
        List<Long> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getLong(1));
            }
        }
        return out;
    }
}
