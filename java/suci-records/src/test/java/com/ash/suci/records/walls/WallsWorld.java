// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.keys.MasterKey;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.records.RecordsSettings;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;

/**
 * A fresh database for one test class of the walls lane, built from the one schema file (needs {@code SUCI_TEST_DB_URL}, else skipped;
 * dropped on close): the Test Strategy's bank (Market Risk with its Limits Policy, Credit with its procedure), two administrators who manage
 * walls and ask for break-glass, two compliance officers who approve and review, the rates desk, a Credit analyst, a curator of Market Risk,
 * and an agent. The stores are wired as the server wires them, with a test master key.
 */
final class WallsWorld implements AutoCloseable {

    static final CallNumber BANK = CallNumber.parse("o=Bank");
    static final CallNumber RISK = CallNumber.parse("ou=Risk,o=Bank");
    static final CallNumber MARKET = CallNumber.parse("ou=Market Risk,ou=Risk,o=Bank");
    static final CallNumber LIMITS = CallNumber.parse("cn=Market Risk Limits Policy,ou=Market Risk,ou=Risk,o=Bank");
    static final CallNumber CREDIT = CallNumber.parse("ou=Credit,ou=Risk,o=Bank");
    static final CallNumber PROCEDURE = CallNumber.parse("cn=Credit Procedure,ou=Credit,ou=Risk,o=Bank");

    /** A development master key for the tests: wrapping reverses the bytes (never for real keys). */
    static final MasterKey TEST_KEY = new MasterKey() {
        @Override
        public byte[] wrap(byte[] dataKey) {
            return reversed(dataKey);
        }

        @Override
        public byte[] unwrap(byte[] wrapped) {
            return reversed(wrapped);
        }
    };

    private final String admin, user, password;
    private final String name = "suci_wtest_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    final HikariDataSource ds;
    final PgAccessControl access;
    final PgAdminChanges changes;
    final Barriers barriers;
    final PgWalls walls;
    final PgCrossings crossings;
    final PgBreakGlass breakGlass;
    final PgWallScope scope;

    private WallsWorld() throws SQLException {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, password)) {
            SchemaFile.build(c);
        }
        ds = Database.open(new SuciConfig.Database(url, user, password, 6), "walls-test");
        PgDirectory dir = new PgDirectory(ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK, NodeType.WING, "Risk");
        dir.add(MARKET, NodeType.STACK, "Market Risk");
        dir.add(LIMITS, NodeType.VOLUME, "Limits");
        dir.add(CREDIT, NodeType.STACK, "Credit");
        dir.add(PROCEDURE, NodeType.VOLUME, "Procedure");
        exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('ada', 'USER', 'Admin Ada'), ('abe', 'USER', 'Admin Abe'), "
                + "('cora', 'USER', 'Compliance Cora'), ('cole', 'USER', 'Compliance Cole'), ('desk', 'USER', 'Rates desk'), ('analyst', 'USER', 'Credit analyst'), "
                + "('curator', 'USER', 'Market curator'), ('desks', 'GROUP', 'Rates desks'), ('desk2', 'USER', 'Rates desk 2')");
        exec("INSERT INTO principals (principal_id, kind, display_name, sponsor) VALUES ('adabot', 'AGENT', 'Ada bot', 'ada')");
        exec("INSERT INTO group_members (group_id, member_id, valid_from, tx_from) VALUES ('desks', 'desk2', now() - interval '1 day', now() - interval '1 day')");
        exec("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        exec("INSERT INTO key_rings (ring_id, provider, master_ref, scope_path, created_by) VALUES ('r', 'LOCAL', 'k', 'Bank', 'test')");
        role("ada", "admin", BANK);
        role("abe", "admin", BANK);
        role("cora", "compliance-officer", null);
        role("cole", "compliance-officer", null);
        role("desk", "reader", RISK);
        role("desk2", "reader", RISK);
        role("analyst", "reader", RISK);
        role("curator", "curator", MARKET);
        access = new PgAccessControl(ds);
        changes = new PgAdminChanges(ds, WallChanges.all("n1", RecordsSettings.DEFAULT), "n1", true);
        barriers = new Barriers(ds, "n1", (provider, ref) -> TEST_KEY);
        walls = new PgWalls(barriers, changes);
        crossings = new PgCrossings(barriers, changes, RecordsSettings.DEFAULT);
        breakGlass = new PgBreakGlass(barriers, changes, RecordsSettings.DEFAULT);
        scope = new PgWallScope(ds);
    }

    static WallsWorld create() throws SQLException {
        Assumptions.assumeTrue(System.getenv("SUCI_TEST_DB_URL") != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        return new WallsWorld();
    }

    void role(String who, String role, CallNumber at) throws SQLException {
        exec("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) VALUES ('" + who + "', '" + role + "', '"
                + (at == null ? "" : at.ltree()) + "'::ltree, now() - interval '1 day', 'setup')");
    }

    /** Whether the principal reads the node now, by the one scope every door uses. */
    boolean reads(String who, CallNumber node) {
        return access.scope(who, Permission.READ, AsOf.now()).covers(node);
    }

    /** An Edition of {@code volume}; its DN (the target of a content read's audit line). */
    String edition(CallNumber volume, int version) throws SQLException {
        String dn = "v=" + version + "," + volume;
        exec("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, protection, lake_format, "
                + "lake_snapshot_ref, edition_graph_uri) SELECT node_id, " + version + ", '" + dn + "', repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', "
                + "'s', 'urn:dn:" + UUID.randomUUID() + "' FROM library_nodes WHERE call_number = '" + volume + "'");
        return dn;
    }

    void exec(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    String one(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    long count(String sql) throws SQLException {
        return Long.parseLong(one(sql));
    }

    private static byte[] reversed(byte[] in) {
        byte[] out = new byte[in.length];
        for (int i = 0; i < in.length; i++) {
            out[i] = in[in.length - 1 - i];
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
