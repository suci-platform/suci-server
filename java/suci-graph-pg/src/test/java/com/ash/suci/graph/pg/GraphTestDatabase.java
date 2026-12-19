// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.SchemaFile;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;

/**
 * A fresh database for one test class, built from the one schema file (as suci-persistence's TestDatabase): needs {@code SUCI_TEST_DB_URL},
 * {@code SUCI_TEST_DB_USER} and {@code SUCI_TEST_DB_PASSWORD}; without them the tests are skipped. Dropped on close.
 */
public final class GraphTestDatabase implements AutoCloseable {

    private final String admin;
    private final String user;
    private final String password;
    private final String name = "suci_gtest_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    public final String url;
    public final HikariDataSource ds;

    private GraphTestDatabase(int pool) throws SQLException {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, password)) {
            SchemaFile.build(c);
        }
        ds = Database.open(new SuciConfig.Database(url, user, password, pool), "graph-test");
    }

    public static GraphTestDatabase create() throws SQLException {
        return create(4);
    }

    public static GraphTestDatabase create(int pool) throws SQLException {
        Assumptions.assumeTrue(System.getenv("SUCI_TEST_DB_URL") != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        return new GraphTestDatabase(pool);
    }

    /**
     * Defines the Domain KG {@code urn:kg:<slug>} at {@code at} (and that node, if the test has not made it): since Sprint 9 a DOMAIN graph
     * belongs to a KG, and its place is the KG's node (reference data) or its Edition's Volume (a slice), never what the writer passes.
     */
    public static void domainKg(Connection c, String slug, com.ash.suci.core.CallNumber at) throws SQLException {
        try (java.sql.PreparedStatement ps = c.prepareStatement("INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) "
                + "VALUES (?, ?::ltree, ?, ?, ?) ON CONFLICT DO NOTHING")) {
            ps.setString(1, at.toString());
            ps.setString(2, at.ltree());
            ps.setArray(3, c.createArrayOf("text", at.typesRootFirst().toArray()));
            ps.setString(4, at.depth() == 1 ? "LIBRARY" : "WING");
            ps.setString(5, at.rdns().getFirst().value());
            ps.executeUpdate();
        }
        try (java.sql.PreparedStatement ps = c.prepareStatement("INSERT INTO domain_kgs (slug, iri, display_name, node_id, created_by) "
                + "SELECT ?, 'urn:kg:' || ?, ?, node_id, 'test' FROM library_nodes WHERE ltree_path = ?::ltree ON CONFLICT DO NOTHING")) {
            ps.setString(1, slug);
            ps.setString(2, slug);
            ps.setString(3, slug);
            ps.setString(4, at.ltree());
            ps.executeUpdate();
        }
    }

    @Override
    public void close() throws SQLException {
        ds.close();
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }
}
