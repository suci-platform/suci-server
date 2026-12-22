// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgChunks;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.SchemaFile;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;

/** A fresh database for one search test class, built from the one schema file, with helpers to plant nodes and published documents. */
final class SearchDb implements AutoCloseable {

    private final String admin = System.getenv("SUCI_TEST_DB_URL");
    private final String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
    private final String password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
    private final String name;
    final HikariDataSource ds;
    final PgDirectory directory;

    private SearchDb() throws SQLException {
        this(null);
    }

    /** A new database: empty with the schema, or a copy of {@code template} (no one may be connected to it meanwhile). */
    private SearchDb(SearchDb template) throws SQLException {
        name = "suci_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            if (template == null) {
                st.execute("CREATE DATABASE " + name);
            } else {
                template.ds.close();                                   // its connections go; a copy needs the template alone
                for (int attempt = 0;; attempt++) {
                    st.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '" + template.name + "' AND pid <> pg_backend_pid()");
                    try {
                        st.execute("CREATE DATABASE " + name + " TEMPLATE " + template.name);
                        break;
                    } catch (SQLException e) {
                        if (attempt == 20) {
                            throw e;
                        }
                        try {
                            Thread.sleep(200);
                        } catch (InterruptedException i) {
                            Thread.currentThread().interrupt();
                            throw e;
                        }
                    }
                }
            }
        }
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        if (template == null) {
            try (Connection c = DriverManager.getConnection(url, user, password)) {
                SchemaFile.build(c);
            }
        }
        ds = Database.open(new SuciConfig.Database(url, user, password, 4), "test");
        directory = new PgDirectory(ds);
        if (template == null) {
            try (Connection c = ds.getConnection()) {
                run(c, "INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
            }
        }
    }

    /**
     * A copy of this database, the same row for row (ids, passage numbers and physical order too), so two worlds can differ in what is planted
     * alone. This database's pool is closed for the copy: use {@link #reopen()} for it afterwards.
     */
    SearchDb copy() throws SQLException {
        return new SearchDb(this);
    }

    /** This database again, after {@link #copy()} closed its pool. */
    SearchDb reopen() throws SQLException {
        return new SearchDb(name, admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1"));
    }

    private SearchDb(String existing, String url) {
        this.name = existing;
        ds = Database.open(new SuciConfig.Database(url, user, password, 4), "test");
        directory = new PgDirectory(ds);
    }

    static SearchDb create() throws SQLException {
        Assumptions.assumeTrue(System.getenv("SUCI_TEST_DB_URL") != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        return new SearchDb();
    }

    UUID node(String dn, NodeType type) {
        return directory.add(CallNumber.parse(dn), type, dn.split("[=,]")[1]).id();
    }

    /** A published Edition of the document {@code vol}, one passage of the given language for each list of terms. Returns the card. */
    UUID publish(Connection c, UUID vol, String lang, List<List<String>> passages) throws SQLException {
        UUID card = UUID.fromString(one(c, "INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, "
                + "protection, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT '" + vol + "', COALESCE(max(version_num), 0) + 1, gen_random_uuid()::text, "
                + "repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:g' FROM catalog_cards WHERE volume_node_id = '" + vol
                + "' RETURNING card_id::text"));
        List<PgChunks.Row> rows = new ArrayList<>();
        for (int i = 0; i < passages.size(); i++) {
            rows.add(new PgChunks.Row(i, "TEXT", lang, "", "char=" + i + "," + (i + 1), passages.get(i).size(), "s", "1", String.join(" ", passages.get(i)), null,
                    passages.get(i)));
        }
        PgChunks.write(c, card, rows, "1");
        event(c, card, "PUBLISHED");
        return card;
    }

    static void event(Connection c, UUID card, String kind) throws SQLException {
        run(c, "INSERT INTO edition_events (card_id, kind, actor, at) VALUES ('" + card + "', '" + kind + "', 'test', clock_timestamp())");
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

    static List<Long> longs(Connection c, String sql) throws SQLException {
        List<Long> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(rs.getLong(1));
            }
        }
        return out;
    }

    @Override
    public void close() throws SQLException {
        ds.close();
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }
}
