// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.cluster.Lease;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphProviders;
import com.ash.suci.graph.spi.GraphStore;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * The relay feeding the {@code sparql} plugin (Sprint 12 gate): when the store is ahead of {@code graph_positions} (its last holder died
 * after the store applied a batch and before the position was recorded), the successor cuts the batch at the store's own position, so a
 * blank node is never inserted twice and a shredded Edition's statements are never sent again. The control shows a relay that cannot ask
 * the store's position re-sends them.
 */
class GraphOutboxRelaySparqlTest {

    static final Duration TTL = Duration.ofMinutes(5);
    static final Term.Iri P = new Term.Iri("http://example.org/p");
    static String admin, user, password, name;
    static PGSimpleDataSource ds;
    static PgCluster cluster;

    SparqlStoreEndpoint endpoint;
    GraphStore store;
    final List<String> delivered = new ArrayList<>();

    @BeforeAll
    static void build() throws SQLException {
        // the relay waits for the server-wide snapshot horizon: the relay's own PostgreSQL when there is one (as GraphOutboxRelayTest)
        admin = System.getenv().getOrDefault("SUCI_TEST_RELAY_DB_URL", System.getenv("SUCI_TEST_DB_URL"));
        Assumptions.assumeTrue(admin != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_rls_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
        cluster.join("n1", "10.0.0.1:n1", "test");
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
    void open() throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("TRUNCATE graph_outbox RESTART IDENTITY");
            st.execute("DELETE FROM graph_positions");
            st.execute("DELETE FROM cluster_leases");
        }
        endpoint = new SparqlStoreEndpoint();
        store = GraphProviders.named("sparql", null).open(Map.of("query-endpoint", endpoint.query().toString(), "update-endpoint",
                endpoint.update().toString(), "log-retention-days", "1"), ds);
    }

    @AfterEach
    void close() {
        store.close();
        endpoint.close();
    }

    /** The store's writer, remembering which change ids it was given. */
    GraphWriter recording() {
        return (changes, upTo, token) -> {
            changes.forEach(c -> delivered.add(c.changeId()));
            return store.writer().apply(changes, upTo, token);
        };
    }

    GraphOutboxRelay relay(boolean asksTheStore) {
        GraphWriter w = recording();
        return new GraphOutboxRelay(ds, cluster, () -> w, asksTheStore ? store::position : null, "sparql", "n1", 100, TTL);
    }

    static void outbox(GraphChange change, String kind, String graph) throws SQLException {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT INTO graph_outbox (change_id, kind, graph_iri, body) VALUES (?, ?, ?, ?)")) {
            ps.setString(1, change.changeId());
            ps.setString(2, kind);
            ps.setString(3, graph);
            ps.setBytes(4, OutboxBodies.encode(change));
            ps.executeUpdate();
        }
    }

    /** This node died after the store applied its batch and before the position was recorded. */
    static void forgetThePosition() throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("UPDATE graph_positions SET position = 0");
        }
    }

    static long recorded() throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT coalesce(max(position), 0) FROM graph_positions")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    Lease lease() {
        return cluster.acquire(GraphOutboxRelay.LEASE, "n1", TTL).orElseThrow();
    }

    @Test
    void anOverlappingBatchWithBlankNodesIsCutAtTheStoresPositionAndNothingIsDoubled() throws Exception {
        Term.Iri g = new Term.Iri("urn:kg:blank");
        outbox(new GraphChange.CreateGraph("c1", g, GraphTier.DOMAIN, List.of(new Quad(g, new Term.BlankNode("x"), P, Term.Literal.of("one")))),
                "CREATE_GRAPH", g.value());
        outbox(new GraphChange.AddQuads("c2", List.of(new Quad(g, new Term.BlankNode("y"), P, Term.Literal.of("two")))), "ADD_QUADS", g.value());
        Lease lease = lease();
        assertEquals(2, relay(true).runOnce(lease).applied());
        assertEquals(2, endpoint.count(g.value()));
        forgetThePosition();
        outbox(new GraphChange.AddQuads("c3", List.of(new Quad(g, new Term.Iri("urn:s:3"), P, Term.Literal.of("three")))), "ADD_QUADS", g.value());
        delivered.clear();
        GraphOutboxRelay.Run run = relay(true).runOnce(lease);       // a successor: a fresh cursor, from the recorded (stale) position
        assertEquals(List.of("c3"), delivered, "only what the store's position does not cover is sent");
        assertEquals(1, run.applied());
        assertEquals(3, endpoint.count(g.value()), "no blank node was inserted twice");
        assertEquals(3, recorded());
        assertEquals(3, store.position().value());
    }

    @Test
    void aShreddedEditionIsNeverSentAgainAndARelayThatCannotAskTheStoreWould() throws Exception {
        Term.Iri e = new Term.Iri("urn:dn:shredded-edition");
        // the worst case: the body is still there (a shred erases it; a relay that read it first would still hold it)
        outbox(new GraphChange.CreateGraph("create:e", e, GraphTier.EDITION, List.of(new Quad(e, new Term.Iri("urn:s:e"), P,
                Term.Literal.of("SHRED-CANARY")))), "CREATE_GRAPH", e.value());
        outbox(new GraphChange.DropGraph("drop-graph:" + e.value(), e, "shredded"), "DROP_GRAPH", e.value());
        Lease lease = lease();
        relay(true).runOnce(lease);
        assertEquals(0, endpoint.containing("SHRED-CANARY"));
        forgetThePosition();
        Term.Iri other = new Term.Iri("urn:kg:other");
        outbox(new GraphChange.CreateGraph("create:o", other, GraphTier.DOMAIN, List.of(new Quad(other, new Term.Iri("urn:s:o"), P,
                Term.Literal.of("later")))), "CREATE_GRAPH", other.value());
        delivered.clear();
        relay(true).runOnce(lease);
        assertFalse(delivered.contains("create:e"), "the shredded Edition's text was not sent again: " + delivered);
        assertEquals(List.of("create:o"), delivered);
        assertEquals(0, endpoint.containing("SHRED-CANARY"));
        // the control: the same stale position, and a relay that cannot ask the store sends the shredded text again
        forgetThePosition();
        outbox(new GraphChange.AddQuads("add:o", List.of(new Quad(other, new Term.Iri("urn:s:o2"), P, Term.Literal.of("later still")))),
                "ADD_QUADS", other.value());
        delivered.clear();
        relay(false).runOnce(lease);
        assertTrue(delivered.contains("create:e"), "the control re-sends what the store had: " + delivered);
    }
}
