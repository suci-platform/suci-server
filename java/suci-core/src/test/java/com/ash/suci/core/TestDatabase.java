// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.db.Database;
import com.ash.suci.core.db.SchemaFile;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;

/**
 * A fresh database for one test class, built from the one schema file. Needs a PostgreSQL 17+ server with pgvector, named by
 * {@code SUCI_TEST_DB_URL} (an admin URL, e.g. {@code jdbc:postgresql://localhost:5432/postgres}), {@code SUCI_TEST_DB_USER} and
 * {@code SUCI_TEST_DB_PASSWORD}. Without them the database tests are skipped (CI always sets them).
 */
public final class TestDatabase implements AutoCloseable {

    private final String admin;
    private final String user;
    private final String password;
    private final String name = "suci_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    public final String url;
    public final HikariDataSource ds;

    private TestDatabase() throws SQLException {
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
        ds = Database.open(new SuciConfig.Database(url, user, password, 4), "test");
    }

    /** A fresh database, or the test is skipped when no server is configured. */
    public static TestDatabase create() throws SQLException {
        Assumptions.assumeTrue(System.getenv("SUCI_TEST_DB_URL") != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        return new TestDatabase();
    }

    /** A plain connection to this database (no schema set: what a careless client would get). */
    public Connection raw() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    @Override
    public void close() throws SQLException {
        ds.close();
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }
}
