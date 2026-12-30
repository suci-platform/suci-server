// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.SchemaFile;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;

/** A fresh database for one test class, from the one schema file, with a small Directory: o=Bank, ou=Risk, ou=Mnpi and Volumes under them. */
final class LlmTestDb implements AutoCloseable {

    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), MNPI = CallNumber.parse("ou=Mnpi,o=Bank"),
            DEALS = CallNumber.parse("ou=Deals,ou=Mnpi,o=Bank");

    private final String admin, user, password;
    final String name = "suci_llm_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    final String url;
    final List<HikariDataSource> pools = new ArrayList<>();
    final HikariDataSource ds;
    private int volumes;

    private LlmTestDb() throws SQLException {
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
        ds = pool(8);
        PgDirectory dir = new PgDirectory(ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK, NodeType.WING, "Risk");
        dir.add(MNPI, NodeType.WING, "Mnpi");
        dir.add(DEALS, NodeType.STACK, "Deals");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        }
    }

    static LlmTestDb create() throws SQLException {
        Assumptions.assumeTrue(System.getenv("SUCI_TEST_DB_URL") != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        return new LlmTestDb();
    }

    /** Another pool on the same database: what a second node would have. */
    HikariDataSource pool(int size) {
        HikariDataSource p = Database.open(new SuciConfig.Database(url, user, password, size), "llm-test-" + pools.size());
        pools.add(p);
        return p;
    }

    /** A new Volume under {@code parent} with one Edition (protection NONE); its card id. */
    synchronized UUID card(CallNumber parent) throws SQLException {
        ++volumes;
        if ("LIBRARY".equals(one("SELECT node_type FROM library_nodes WHERE call_number = '" + parent + "'"))) {
            // a Stack sits under a Wing, never straight under a Library
            CallNumber wing = CallNumber.parse("ou=W" + volumes + "," + parent);
            new PgDirectory(ds).add(wing, NodeType.WING, "W" + volumes);
            parent = wing;
        }
        if (!"STACK".equals(one("SELECT node_type FROM library_nodes WHERE call_number = '" + parent + "'"))) {
            CallNumber stack = CallNumber.parse("ou=S" + volumes + "," + parent);
            new PgDirectory(ds).add(stack, NodeType.STACK, "S" + volumes);
            parent = stack;
        }
        CallNumber v = CallNumber.parse("cn=V" + volumes + "," + parent);
        new PgDirectory(ds).add(v, NodeType.VOLUME, "V" + volumes);
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                     + "signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, 1, 'v=1," + v
                     + "', repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's1', 'urn:g:" + volumes + "' FROM library_nodes "
                     + "WHERE call_number = '" + v + "' RETURNING card_id")) {
            rs.next();
            return rs.getObject(1, UUID.class);
        }
    }

    CallNumber volumeOf(UUID card) throws SQLException {
        return CallNumber.parse(one("SELECT n.call_number FROM catalog_cards c JOIN library_nodes n ON n.node_id = c.volume_node_id WHERE c.card_id = '"
                + card + "'"));
    }

    String one(String sql) throws SQLException {
        List<String> all = all(sql);
        return all.isEmpty() ? null : all.getFirst();
    }

    List<String> all(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }

    void exec(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    @Override
    public void close() throws SQLException {
        for (HikariDataSource p : pools) {
            p.close();
        }
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }
}
