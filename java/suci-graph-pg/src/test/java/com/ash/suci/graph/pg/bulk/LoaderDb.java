// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import com.ash.suci.persistence.SchemaFile;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Assumptions;
import org.postgresql.ds.PGSimpleDataSource;

/** A throw-away database built from the schema file, for the loader's tests; dropped on close. Skipped when no server is configured. */
final class LoaderDb implements AutoCloseable {

    private final String admin = System.getenv("SUCI_TEST_DB_URL");
    private final String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
    private final String password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
    private final String name = "suci_ld_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    final PGSimpleDataSource ds = new PGSimpleDataSource();

    private LoaderDb() throws SQLException {
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        ds.setUrl(url);
        ds.setUser(user);
        ds.setPassword(password);
        ds.setCurrentSchema("suci");
        try (Connection c = DriverManager.getConnection(url, user, password)) {
            SchemaFile.build(c);
            try (Statement st = c.createStatement()) {
                st.execute("SET search_path = suci");
            }
            for (String slug : KGS) {                       // a DOMAIN graph belongs to a Domain KG (Sprint 9)
                com.ash.suci.graph.pg.GraphTestDatabase.domainKg(c, slug, com.ash.suci.core.CallNumber.parse("ou=W,o=Bank"));
            }
        }
    }

    /** The Domain KGs the loader tests' graphs belong to, all at ou=W,o=Bank: urn:kg:<slug> and urn:kg:<slug>/... are theirs. */
    static final List<String> KGS = List.of("d", "c", "one", "two", "named", "default", "s0", "s1", "s2", "bench");

    static LoaderDb create() throws SQLException {
        Assumptions.assumeTrue(System.getenv("SUCI_TEST_DB_URL") != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        return new LoaderDb();
    }

    DataSource source() {
        return ds;
    }

    long count(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); var rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    void run(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    @Override
    public void close() throws SQLException {
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }
}
