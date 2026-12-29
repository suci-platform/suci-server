// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * The one horizon (Sprint 12 foundation): {@link OutboxCursor#horizon} and the stateless {@link OutboxCursor#next(Connection, long, int,
 * OutboxCursor.Pending)} wait for a late commit and pass a rolled-back gap exactly as the relay's cursor does, with the gap carried as a value
 * between calls on different connections (as the change feed carries it in its cursor), and the horizon never looks past its window. On the
 * relay's own PostgreSQL ({@code SUCI_TEST_RELAY_DB_URL}), since a cursor waits for the server-wide snapshot horizon.
 */
class OutboxHorizonTest {

    static String admin;
    static String user;
    static String password;
    static String name;
    static PGSimpleDataSource ds;

    @BeforeAll
    static void build() throws SQLException {
        admin = System.getenv().getOrDefault("SUCI_TEST_RELAY_DB_URL", System.getenv("SUCI_TEST_DB_URL"));
        Assumptions.assumeTrue(admin != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_hz_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, password)) {
            SchemaFile.build(c);
        }
        ds = new PGSimpleDataSource();
        ds.setUrl(url);
        ds.setUser(user);
        ds.setPassword(password);
        ds.setCurrentSchema("suci");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (name != null) {
            try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            }
        }
    }

    @Test
    void theHorizonWaitsForALateCommitAndPassesARolledBackGapWithTheGapCarriedAsAValue() throws SQLException {
        long start = head();
        try (Connection low = open(); Connection gone = open(); Connection high = open()) {
            write(low, "a");                                                 // start + 1, still running
            write(gone, "b");                                                // start + 2, will roll back
            write(high, "c");                                                // start + 3
            high.commit();
            OutboxCursor.Horizon h;
            try (Connection r = ds.getConnection()) {
                h = OutboxCursor.horizon(r, "publication_log", start, 5_000, null);
            }
            assertEquals(start, h.upTo(), "start + 1 is still on its way, so nothing after it is settled either");
            low.commit();
            gone.rollback();
        }
        OutboxCursor.Pending carried;
        try (Connection r = ds.getConnection()) {
            OutboxCursor.Horizon h = OutboxCursor.horizon(r, "publication_log", start, 5_000, null);
            assertEquals(start + 1, h.upTo(), "the late one, then the gap is noticed");
            assertEquals(start + 2, h.pending().position());
            carried = h.pending();
        }
        try (Connection r = ds.getConnection()) {                            // the next call, on another connection
            OutboxCursor.Horizon h = OutboxCursor.horizon(r, "publication_log", start + 1, 5_000, carried);
            assertEquals(start + 3, h.upTo(), "passed once nothing older than the barrier is running");
            assertNull(h.pending());
        }
    }

    @Test
    void theStatelessReadAgreesWithTheHorizon() throws SQLException {
        OutboxCursor<String> cursor = new OutboxCursor<>("publication_log", "subject", rs -> rs.getString(2));
        long start = head();
        try (Connection low = open(); Connection high = open()) {
            write(low, "x");
            write(high, "y");
            high.commit();
            try (Connection r = ds.getConnection()) {
                OutboxCursor.Step<String> step = cursor.next(r, start, 100, null);
                assertEquals(List.of(), step.rows(), "the later commit waits behind the running one");
                assertEquals(start, OutboxCursor.horizon(r, "publication_log", start, 100, step.pending()).upTo());
            }
            low.commit();
        }
        try (Connection r = ds.getConnection()) {
            OutboxCursor.Step<String> step = cursor.next(r, start, 100, null);
            assertEquals(List.of("x", "y"), step.rows().stream().map(OutboxCursor.Entry::row).toList());
            assertNull(step.pending());
            assertEquals(start + 2, OutboxCursor.horizon(r, "publication_log", start, 100, null).upTo());
        }
        assertNull(cursor.waitingAt(), "the stateless read leaves the cursor's own gap alone");
    }

    @Test
    void theHorizonNeverLooksPastItsWindow() throws SQLException {
        long start = head();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO publication_log (kind, subject) SELECT 'ONTOLOGY_PUBLISHED', 'w' || g FROM generate_series(1, 7) g");
            assertEquals(start + 3, OutboxCursor.horizon(c, "publication_log", start, 3, null).upTo());
            assertEquals(start + 7, OutboxCursor.horizon(c, "publication_log", start + 3, 3_000, null).upTo());
            assertEquals(start + 7, OutboxCursor.horizon(c, "publication_log", start + 7, 10, null).upTo(), "nothing more: where it was");
        }
        try (Connection c = ds.getConnection()) {
            assertThrows(IllegalArgumentException.class, () -> OutboxCursor.horizon(c, "publication_log", start, 0, null));
            assertThrows(IllegalArgumentException.class, () -> OutboxCursor.horizon(c, "publication_log; drop table x", start, 10, null));
        }
    }

    @Test
    void aGapWiderThanTheWindowIsWaitedOutAndPassed() throws Exception {
        long start = head();
        try (Connection rolled = open(); Statement st = rolled.createStatement()) {
            st.execute("INSERT INTO publication_log (kind, subject) SELECT 'ONTOLOGY_PUBLISHED', 'gone' || g FROM generate_series(1, 10) g");
            rolled.rollback();
        }
        try (Connection c = ds.getConnection()) {
            write(c, "past-the-gap");
            long last = head();
            OutboxCursor.Horizon h = OutboxCursor.horizon(c, "publication_log", start, 3, null);
            assertEquals(start, h.upTo(), "the gap is first waited out");
            assertEquals(start + 1, h.pending().position());
            long end = System.nanoTime() + 60_000_000_000L;
            while (h.upTo() == start && System.nanoTime() < end) {
                Thread.sleep(20);                                // other transactions on a shared server may hold the barrier a moment
                h = OutboxCursor.horizon(c, "publication_log", start, 3, h.pending());
            }
            assertEquals(last, h.upTo(), "then passed, though it is wider than the window");
            assertNull(h.pending());
        }
    }

    private static void write(Connection c, String subject) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO publication_log (kind, subject) VALUES ('ONTOLOGY_PUBLISHED', ?)")) {
            ps.setString(1, subject);
            ps.executeUpdate();
        }
    }

    private static Connection open() throws SQLException {
        Connection c = ds.getConnection();
        c.setAutoCommit(false);
        return c;
    }

    private static long head() throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COALESCE(max(position), 0) FROM publication_log")) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
