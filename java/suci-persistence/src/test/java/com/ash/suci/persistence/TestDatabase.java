// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import com.ash.suci.core.config.SuciConfig;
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

    /**
     * Drops what earlier runs left: a test JVM that is killed never drops its databases. Only names tests make, untouched for thirty minutes, with
     * nobody connected; in the background, so no test waits, and what is not reached is left for the next run.
     */
    static int sweep(String admin, String user, String password, String kind, String age) throws SQLException {
        int dropped = 0;
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            java.util.List<String> old = new java.util.ArrayList<>();
            try (java.sql.ResultSet rs = st.executeQuery("SELECT datname FROM pg_database d WHERE datname ~ '^suci_" + kind + "_[0-9a-f]{12}$' "
                    + "AND NOT EXISTS (SELECT 1 FROM pg_stat_activity a WHERE a.datname = d.datname) "
                    + "AND (pg_stat_file('base/' || oid || '/PG_VERSION', true)).modification < now() - interval '" + age + "' ORDER BY oid")) {
                while (rs.next()) {
                    old.add(rs.getString(1));
                }
            }
            for (String name : old) {
                try {
                    st.execute("DROP DATABASE IF EXISTS " + name);        // not FORCE: one that came into use since is left alone
                    dropped++;
                } catch (SQLException inUse) {
                    // somebody connected: leave it
                }
            }
        }
        return dropped;
    }

    /** One sweep for each test JVM. */
    private static final class Sweep {
        private static final Thread THREAD = Thread.ofPlatform().daemon().name("suci-test-sweep").start(() -> {
            for (String url : new java.util.LinkedHashSet<>(java.util.Arrays.asList(System.getenv("SUCI_TEST_DB_URL"), System.getenv("SUCI_TEST_RELAY_DB_URL")))) {
                try {
                    if (url != null) {
                        sweep(url, System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"), System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", ""), "[a-z0-9]+", "30 minutes");
                    }
                } catch (SQLException e) {
                    // the sweep is a courtesy: the tests do not depend on it
                }
            }
        });

        static void start() {
            THREAD.getName();                                        // loads the class, once
        }
    }

    /** A fresh database, or the test is skipped when no server is configured. */
    public static TestDatabase create() throws SQLException {
        Assumptions.assumeTrue(System.getenv("SUCI_TEST_DB_URL") != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        Sweep.start();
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
