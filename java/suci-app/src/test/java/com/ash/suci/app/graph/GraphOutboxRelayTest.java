// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.cluster.ClusterException;
import com.ash.suci.core.cluster.Lease;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphWriter;
import com.ash.suci.persistence.PgCluster;
import com.ash.suci.persistence.SchemaFile;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/** The outbox relay against a real PostgreSQL and a stub graph store: late commits, fencing, and a successor that resumes exactly once. */
class GraphOutboxRelayTest {

    static final Duration TTL = Duration.ofMinutes(5);
    static String admin;
    static String user;
    static String password;
    static String name;
    static PGSimpleDataSource ds;
    static PgCluster cluster;

    @BeforeAll
    static void build() throws SQLException {
        // The relay waits for the server-wide snapshot horizon, so another build's long transaction on a shared test server stalls it.
        // SUCI_TEST_RELAY_DB_URL names a PostgreSQL server of its own for these tests; without it they use the shared one.
        admin = System.getenv().getOrDefault("SUCI_TEST_RELAY_DB_URL", System.getenv("SUCI_TEST_DB_URL"));
        Assumptions.assumeTrue(admin != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_rl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
        cluster = new PgCluster(ds);
    }

    @AfterAll
    static void drop() throws SQLException {
        if (name != null) {
            try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            }
        }
    }

    @BeforeEach
    void reset() throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("TRUNCATE graph_outbox RESTART IDENTITY");
            st.execute("DELETE FROM graph_positions");
            st.execute("DELETE FROM cluster_leases");
            st.execute("DELETE FROM cluster_members");
        }
        for (String n : List.of("n1", "n2")) {
            cluster.join(n, "10.0.0.1:" + n, "test");
        }
    }

    /** A graph store that remembers what it applied (once per change id, as a real one must) and refuses an older token than it has seen. */
    static final class Stub implements GraphWriter {
        final List<String> applied = new ArrayList<>();
        final List<String> deliveries = new ArrayList<>();
        final Set<String> seen = new HashSet<>();
        long newestToken;
        boolean dieAfterApplying;

        @Override
        public synchronized GraphPosition apply(List<GraphChange> changes, GraphPosition upTo, long fencingToken) {
            if (fencingToken < newestToken) {
                throw new GraphException(GraphException.Kind.FENCED, "token " + fencingToken + " is older than " + newestToken);
            }
            newestToken = fencingToken;
            for (GraphChange c : changes) {
                deliveries.add(c.changeId());
                if (seen.add(c.changeId())) {
                    applied.add(c.changeId());
                }
            }
            if (dieAfterApplying) {
                throw new IllegalStateException("the node died after the store had the changes");
            }
            return upTo;
        }
    }

    static void insert(Connection c, String changeId) throws SQLException {
        Quad q = new Quad(new Term.Iri("urn:kg:t"), new Term.Iri("http://example.org/s/" + changeId), new Term.Iri("http://example.org/p"), Term.Literal.of(changeId));
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO graph_outbox (change_id, kind, graph_iri, body) VALUES (?, 'ADD_QUADS', 'urn:kg:t', ?)")) {
            ps.setString(1, changeId);
            ps.setBytes(2, OutboxBodies.encode(new GraphChange.AddQuads(changeId, List.of(q))));
            ps.executeUpdate();
        }
    }

    static Connection open() throws SQLException {
        Connection c = ds.getConnection();
        c.setAutoCommit(false);
        return c;
    }

    static long position() throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT coalesce(max(position), 0) FROM graph_positions")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static GraphOutboxRelay relay(Stub stub, String node, int batch) {
        return new GraphOutboxRelay(ds, cluster, stub, "stub", node, batch, TTL);
    }

    @Test
    void aLowerPositionThatCommitsLastIsNotSkipped() throws Exception {
        Stub stub = new Stub();
        GraphOutboxRelay relay = relay(stub, "n1", 100);
        try (Connection low = open(); Connection high = open()) {
            insert(low, "low");              // position 1, the transaction stays open
            insert(high, "high");            // position 2
            high.commit();
            assertEquals(0, relay.runOnce().applied(), "the higher position is committed, but the lower one is still on its way");
            assertEquals(0, position());
            low.commit();
        }
        GraphOutboxRelay.Run run = relay.runOnce();
        assertEquals(2, run.applied());
        assertEquals(List.of("low", "high"), stub.applied, "in position order, the late one included");
        assertEquals(2, position());
    }

    @Test
    void aTransactionThatTookItsIdEarlyButItsPositionLateCannotMakeTheRelayJumpOverIt() throws Exception {
        Stub stub = new Stub();
        GraphOutboxRelay relay = relay(stub, "n1", 100);
        try (Connection a = open(); Connection b = open()) {
            try (Statement st = a.createStatement()) {
                st.execute("SELECT pg_current_xact_id()");      // a's transaction id is older than b's
            }
            insert(b, "first-by-position");                     // b's id is newer, its position lower
            insert(a, "second-by-position");
            a.commit();                                         // the committed row is older than the running transaction
            assertEquals(0, relay.runOnce().applied(), "position 1 is missing: wait for it");
            b.commit();
        }
        assertEquals(2, relay.runOnce().applied());
        assertEquals(List.of("first-by-position", "second-by-position"), stub.applied);
    }

    @Test
    void aGapLeftByARolledBackTransactionIsPassedOnceNothingOlderIsRunning() throws Exception {
        Stub stub = new Stub();
        GraphOutboxRelay relay = relay(stub, "n1", 100);
        try (Connection gone = open(); Connection kept = open()) {
            insert(gone, "gone");           // position 1
            insert(kept, "kept");           // position 2
            gone.rollback();
            kept.commit();
        }
        assertEquals(0, relay.runOnce().applied(), "the gap is noticed");
        assertEquals(0, relay.runOnce().applied(), "the next run's transaction id is the barrier: it is above whoever could hold the gap");
        assertEquals(1, relay.runOnce().applied(), "and passed when everything that was running then has ended");
        assertEquals(List.of("kept"), stub.applied);
        assertEquals(2, position());
    }

    @Test
    void aStaleFencingTokenIsRefusedAndThePositionsDoNotMove() throws Exception {
        Stub stub = new Stub();
        try (Connection c = open()) {
            for (int i = 1; i <= 6; i++) {
                insert(c, "c" + i);
            }
            c.commit();
        }
        GraphOutboxRelay a = relay(stub, "n1", 3);
        Lease stale = cluster.acquire(GraphOutboxRelay.LEASE, "n1", TTL).orElseThrow();
        assertEquals(3, a.runOnce(stale).applied());
        cluster.release(stale);
        Lease fresh = cluster.acquire(GraphOutboxRelay.LEASE, "n2", TTL).orElseThrow();
        assertTrue(fresh.fencingToken() > stale.fencingToken());
        assertEquals(3, relay(stub, "n2", 3).runOnce(fresh).applied());
        assertEquals(6, position());
        try (Connection c = open()) {
            insert(c, "c7");
            c.commit();
        }
        // the paused former holder wakes up with its old lease
        ClusterException e = assertThrows(ClusterException.class, () -> a.runOnce(stale));
        assertTrue(e.getMessage().startsWith("fenced"), e.getMessage());
        assertEquals(6, position(), "the stale token moved nothing");
        assertEquals(List.of("c1", "c2", "c3", "c4", "c5", "c6"), stub.deliveries, "and applied nothing");

        // the lease row alone is not the only guard: positions recorded with a newer token also refuse an older one
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("UPDATE graph_positions SET fencing_token = " + (fresh.fencingToken() + 1000));
        }
        assertThrows(ClusterException.class, () -> relay(stub, "n2", 3).runOnce(fresh));
        assertEquals(6, position());
    }

    @Test
    void theStoreRefusingTheTokenLeavesThePositionsAlone() throws Exception {
        Stub stub = new Stub();
        stub.newestToken = Long.MAX_VALUE / 2;                 // the store has seen a newer holder
        try (Connection c = open()) {
            insert(c, "x1");
            c.commit();
        }
        Lease lease = cluster.acquire(GraphOutboxRelay.LEASE, "n1", TTL).orElseThrow();
        ClusterException e = assertThrows(ClusterException.class, () -> relay(stub, "n1", 10).runOnce(lease));
        assertTrue(e.getMessage().startsWith("fenced"));
        assertEquals(0, position());
        assertTrue(stub.applied.isEmpty());
    }

    @Test
    void killingTheHolderLetsTheSuccessorResumeWithEachChangeAppliedExactlyOnce() throws Exception {
        Stub stub = new Stub();
        try (Connection c = open()) {
            for (int i = 1; i <= 10; i++) {
                insert(c, "c" + i);
            }
            c.commit();
        }
        GraphOutboxRelay a = relay(stub, "n1", 4);
        assertEquals(4, a.runOnce().applied());
        assertEquals(4, a.runOnce().applied());
        assertEquals(8, position());
        assertFalse(relay(stub, "n2", 4).runOnce().holder(), "n1 holds the lease");
        cluster.leave("n1");                                    // n1 dies: its lease is free at once
        GraphOutboxRelay b = relay(stub, "n2", 4);
        GraphOutboxRelay.Run run = b.runOnce();
        assertTrue(run.holder());
        assertEquals(2, run.applied());
        assertEquals(10, position());
        assertEquals(0, b.runOnce().applied());
        List<String> all = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            all.add("c" + i);
        }
        assertEquals(all, stub.deliveries, "every change was handed over once, in order");
        assertEquals(all, stub.applied);
    }

    @Test
    void aNodeThatDiesAfterTheStoreHasTheChangesButBeforeTheyAreRecordedCostsNoDuplicate() throws Exception {
        Stub stub = new Stub();
        try (Connection c = open()) {
            for (int i = 1; i <= 5; i++) {
                insert(c, "d" + i);
            }
            c.commit();
        }
        stub.dieAfterApplying = true;
        GraphOutboxRelay a = relay(stub, "n1", 5);
        assertThrows(IllegalStateException.class, a::runOnce);
        assertEquals(0, position(), "nothing was recorded");
        stub.dieAfterApplying = false;
        cluster.leave("n1");
        assertEquals(5, relay(stub, "n2", 5).runOnce().applied());
        assertEquals(5, position());
        assertEquals(List.of("d1", "d2", "d3", "d4", "d5"), stub.applied, "the store kept each change once, though it was offered twice");
        assertEquals(10, stub.deliveries.size());
    }

    @Test
    void withThePostgresProviderTheRelayDoesNothingAndTakesNoLease() throws Exception {
        Stub stub = new Stub();
        try (Connection c = open()) {
            insert(c, "p1");
            c.commit();
        }
        GraphOutboxRelay relay = new GraphOutboxRelay(ds, cluster, stub, "postgres", "n1", 10, TTL);
        assertFalse(relay.enabled());
        assertFalse(relay.runOnce().holder());
        assertTrue(stub.deliveries.isEmpty());
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM cluster_leases")) {
            rs.next();
            assertEquals(0, rs.getInt(1));
        }
    }

    @Test
    void anErasedBodyIsPassedOverNotApplied() throws Exception {
        Stub stub = new Stub();
        try (Connection c = open()) {
            insert(c, "e1");
            insert(c, "e2");
            c.commit();
            try (Statement st = c.createStatement()) {
                st.execute("UPDATE graph_outbox SET body = ''::bytea WHERE change_id = 'e1'");     // shredded
            }
            c.commit();
        }
        assertEquals(1, relay(stub, "n1", 10).runOnce().applied());
        assertEquals(List.of("e2"), stub.applied);
        assertEquals(2, position());
    }

    @Test
    void bodiesRoundTripThroughTheirEncoding() {
        Term.Iri g = new Term.Iri("urn:kg:t");
        List<Quad> quads = List.of(
                new Quad(g, new Term.Iri("http://e/s"), new Term.Iri("http://e/p"), new Term.Literal("café \"q\"\nline", Term.Literal.XSD_STRING, null)),
                new Quad(g, new Term.BlankNode("b1"), new Term.Iri("http://e/p"), new Term.Literal("hallo", Term.Literal.LANG_STRING, "de")),
                new Quad(g, new Term.Iri("http://e/s"), new Term.Iri("http://e/p"), new Term.Literal("5", new Term.Iri("http://www.w3.org/2001/XMLSchema#integer"), null)));
        GraphChange.AddQuads add = new GraphChange.AddQuads("c", quads);
        GraphChange back = OutboxBodies.decode("c", "ADD_QUADS", "urn:kg:t", OutboxBodies.encode(add));
        assertEquals(add, back);
        GraphChange.DropGraph drop = new GraphChange.DropGraph("d", g, "shredded");
        assertEquals(drop, OutboxBodies.decode("d", "DROP_GRAPH", "urn:kg:t", OutboxBodies.encode(drop)));
        GraphChange.CreateGraph create = new GraphChange.CreateGraph("n", new Term.Iri("urn:dn:x"), com.ash.suci.graph.model.GraphTier.EDITION, List.of());
        assertEquals(create, OutboxBodies.decode("n", "CREATE_GRAPH", "urn:dn:x", OutboxBodies.encode(create)));
    }

    /** Leaves a gap at the next position: {@code holder} takes it and stays open, while a transaction with an older id commits the next one. */
    static Connection gap(String held, String after) throws SQLException {
        Connection older = open();
        Connection holder = open();
        try (Statement st = older.createStatement()) {
            st.execute("SELECT pg_current_xact_id()");          // older's id is taken first
        }
        insert(holder, held);                                   // the lower position, a newer transaction, still running
        insert(older, after);
        older.commit();
        older.close();
        return holder;
    }

    @Test
    void aBarrierTakenForOneGapIsNeverUsedToPassAnother() throws Exception {
        Stub stub = new Stub();
        GraphOutboxRelay relay = relay(stub, "n1", 100);
        try (Connection c = open()) {
            for (int i = 1; i <= 4; i++) {
                insert(c, "c" + i);
            }
            c.commit();
        }
        try (Connection five = gap("c5", "c6")) {
            assertEquals(4, relay.runOnce().applied(), "up to the gap at 5");
            five.commit();                                       // the gap fills by itself
        }
        assertEquals(2, relay.runOnce().applied());
        try (Connection c = open()) {
            insert(c, "c7");
            insert(c, "c8");
            c.commit();
        }
        try (Connection nine = gap("c9", "c10")) {
            assertEquals(2, relay.runOnce().applied(), "7 and 8, then the new gap at 9");
            assertEquals(8, position());
            for (int k = 0; k < 3; k++) {
                assertEquals(0, relay.runOnce().applied(), "9 is still on its way: the old barrier does not pass it");
            }
            assertEquals(8, position());
            nine.commit();
        }
        assertEquals(2, relay.runOnce().applied());
        List<String> all = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            all.add("c" + i);
        }
        assertEquals(all, stub.applied, "nothing skipped, in order");
    }

    @Test
    void anUnreadableRowHoldsTheRelayBeforeItRaisesOneAlertAndDoesNotFail() throws Exception {
        Stub stub = new Stub();
        try (Connection c = open()) {
            insert(c, "u1");
            insert(c, "u2");
            insert(c, "u3");
            c.commit();
            try (Statement st = c.createStatement()) {
                st.execute("UPDATE graph_outbox SET body = '\\x1f8b00ff'::bytea WHERE change_id = 'u2'");     // not a gzip stream
            }
            c.commit();
        }
        GraphOutboxRelay relay = relay(stub, "n1", 10);
        GraphOutboxRelay.Run first = relay.runOnce();
        assertEquals(1, first.applied(), "what comes before it is applied");
        assertEquals(1, first.position());
        assertEquals(2L, relay.unreadablePosition());
        for (int k = 0; k < GraphOutboxRelay.UNREADABLE_ALERT_AFTER + 2; k++) {
            GraphOutboxRelay.Run r = relay.runOnce();                 // no exception: the ticker is not made to fail every second
            assertTrue(r.holder());
            assertEquals(0, r.applied());
        }
        assertEquals(1, position(), "never passed over: the store would miss a change");
        assertEquals(List.of("u1"), stub.applied);
        try (Connection c = open()) {                                  // repaired
            try (Statement st = c.createStatement()) {
                st.execute("UPDATE graph_outbox SET body = ''::bytea WHERE change_id = 'u2'");
            }
            c.commit();
        }
        assertEquals(1, relay.runOnce().applied());
        assertEquals(3, position());
        assertEquals(null, relay.unreadablePosition());
    }

    @Test
    void aQuadChangeDecodesWithoutItsGraphColumn() {
        Quad q = new Quad(new Term.Iri("urn:kg:t"), new Term.Iri("http://e/s"), new Term.Iri("http://e/p"), Term.Literal.of("x"));
        GraphChange.AddQuads add = new GraphChange.AddQuads("q", List.of(q));
        assertEquals(add, OutboxBodies.decode("q", "ADD_QUADS", "", OutboxBodies.encode(add)), "the graph is in each quad");
    }
}
