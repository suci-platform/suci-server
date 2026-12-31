// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.lifecycle;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.keys.MasterKey;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.records.RecordsSettings;
import com.ash.suci.records.certificates.PgCertificates;
import com.ash.suci.records.disposition.DispositionChanges;
import com.ash.suci.records.disposition.PgDisposition;
import com.ash.suci.records.holds.MatterChanges;
import com.ash.suci.records.holds.PgMatters;
import com.ash.suci.records.retention.PgRetention;
import com.ash.suci.records.retention.PgRetentionSweep;
import com.ash.suci.records.retention.RetentionChanges;
import com.ash.suci.records.store.RecordsStore;
import com.ash.suci.trust.sign.SigningKey;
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

/**
 * A fresh database for one test class of the holds, retention and disposition lane, built from the one schema file (needs
 * {@code SUCI_TEST_DB_URL}, else skipped; dropped on close). The Test Strategy's bank: Market Risk with its Limits Policy, Credit with its
 * procedure. Two compliance officers (cora, cole: holds, retention, approvals, decisions), two key custodians (kim, kai), a reader of Risk who
 * may do none of this (desk), and cora's agent. The stores are wired as the server wires them, with a test master key and a real signing key.
 */
final class LifecycleWorld implements AutoCloseable {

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
    private final String name = "suci_ltest_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    final HikariDataSource ds;
    final SigningKey signer = SigningKey.generate();
    final RecordsStore store;
    final PgAdminChanges changes;
    final PgEditionKeys keys;
    final PgMatters matters;
    final PgRetention retention;
    final PgRetentionSweep sweep;
    final PgCertificates certificates;
    final PgDisposition disposition;

    private LifecycleWorld() throws SQLException {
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
        ds = Database.open(new SuciConfig.Database(url, user, password, 6), "records-test");
        PgDirectory dir = new PgDirectory(ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK, NodeType.WING, "Risk");
        dir.add(MARKET, NodeType.STACK, "Market Risk");
        dir.add(LIMITS, NodeType.VOLUME, "Limits");
        dir.add(CREDIT, NodeType.STACK, "Credit");
        dir.add(PROCEDURE, NodeType.VOLUME, "Procedure");
        exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('cora', 'USER', 'Compliance Cora'), ('cole', 'USER', 'Compliance Cole'), "
                + "('kim', 'USER', 'Key custodian Kim'), ('kai', 'USER', 'Key custodian Kai'), ('desk', 'USER', 'Rates desk'), ('privacy', 'USER', 'Privacy'), "
                + "('retention-sweep', 'SERVICE', 'Retention sweep')");
        exec("INSERT INTO principals (principal_id, kind, display_name, sponsor) VALUES ('corabot', 'AGENT', 'Cora bot', 'cora')");
        role("cora", "compliance-officer");
        role("cole", "compliance-officer");
        role("kim", "key-custodian");
        role("kai", "key-custodian");
        role("cora", "key-custodian");
        role("cole", "key-custodian");
        exec("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) VALUES ('desk', 'reader', '" + RISK.ltree()
                + "'::ltree, now() - interval '1 day', 'setup')");
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, "
                + "provider) VALUES (?, 'n1', ?, ?, 'LOCAL')")) {
            SigningKey.PublicKeys pk = signer.publicKeys();
            ps.setString(1, signer.keyId());
            ps.setBytes(2, pk.mlDsa());
            ps.setBytes(3, pk.ed25519());
            ps.executeUpdate();
        }
        keys = new PgEditionKeys(ds, (provider, ref) -> TEST_KEY);
        keys.addRing("r", "LOCAL", "k", BANK, "setup");
        store = new RecordsStore(ds, "n1", (provider, ref) -> TEST_KEY);
        changes = new PgAdminChanges(ds, List.of(new MatterChanges(store), RetentionChanges.scheduleSet(store), RetentionChanges.bind(store),
                new DispositionChanges(store)), "n1", true);
        matters = new PgMatters(store, changes);
        retention = new PgRetention(store, changes, RecordsSettings.DEFAULT);
        sweep = new PgRetentionSweep(store, RecordsSettings.DEFAULT);
        certificates = new PgCertificates(store, signer);
        disposition = new PgDisposition(store, changes, keys, certificates, RecordsSettings.DEFAULT);
    }

    static LifecycleWorld create() throws SQLException {
        Assumptions.assumeTrue(System.getenv("SUCI_TEST_DB_URL") != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        return new LifecycleWorld();
    }

    /** A platform role at the installation (scope ''). */
    void role(String who, String role) throws SQLException {
        exec("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) VALUES ('" + who + "', '" + role
                + "', ''::ltree, now() - interval '1 day', 'setup')");
    }

    /** An Edition of {@code volume} under its own new key, published {@code yearsAgo} years ago; its card id. */
    UUID edition(CallNumber volume, int version, int yearsAgo) throws SQLException {
        String keyId = keys.newEditionKey(volume).keyId();
        UUID card = UUID.fromString(one("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, "
                + "protection, key_id, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, " + version + ", 'v=" + version + "," + volume
                + "', repeat('a', 64), '\\x00', '" + signer.keyId() + "', '{}', 'ENVELOPE', '" + keyId + "', 'delta', 's', 'urn:dn:" + UUID.randomUUID()
                + "' FROM library_nodes WHERE call_number = '" + volume + "' RETURNING card_id"));
        exec("INSERT INTO edition_events (card_id, kind, actor, at) VALUES ('" + card + "', 'PUBLISHED', 'setup', now() - interval '" + yearsAgo + " years')");
        return card;
    }

    /** A new Volume under Market Risk, for one test's Editions. */
    CallNumber volume(String name) throws SQLException {
        CallNumber v = CallNumber.parse("cn=" + name + "," + MARKET);
        new PgDirectory(ds).add(v, NodeType.VOLUME, name);
        return v;
    }

    /** An approved erasure of {@code card}, proposed by privacy and approved by cole: the change's id. */
    UUID approvedErasure(UUID card) throws SQLException {
        String change = one("INSERT INTO admin_changes (kind, payload, proposed_by, reason, state, decided_by, decided_at) VALUES ('erasure.approve', '{}', "
                + "'privacy', 'r', 'APPROVED', 'cole', now()) RETURNING change_id");
        String r = one("INSERT INTO erasure_requests (basis, proposed_by) VALUES ('ORDER', 'privacy') RETURNING request_id");
        exec("INSERT INTO erasure_request_cards (request_id, card_id) VALUES ('" + r + "', '" + card + "')");
        exec("UPDATE erasure_requests SET state = 'APPROVED', approved_by = 'cole', approved_at = now(), change_id = '" + change + "' WHERE request_id = '" + r + "'");
        return UUID.fromString(change);
    }

    /** An approved key.shred of {@code keyId}, proposed by cora and approved by cole: the change's id. */
    UUID approvedShred(String keyId) throws SQLException {
        return UUID.fromString(one("INSERT INTO admin_changes (kind, payload, proposed_by, reason, state, decided_by, decided_at) VALUES ('key.shred', "
                + "jsonb_build_object('keyId', '" + keyId + "'::text), 'cora', 'r', 'APPROVED', 'cole', now()) RETURNING change_id"));
    }

    String keyOf(UUID card) throws SQLException {
        return one("SELECT key_id FROM catalog_cards WHERE card_id = '" + card + "'");
    }

    /** A schedule, approved by a second officer and bound at {@code node}: its id. */
    UUID scheduleAt(CallNumber node, String code, String period, String trigger) throws SQLException {
        UUID change = retention.proposeSchedule(new com.ash.suci.records.retention.RetentionSchedule(null, 0, code, null,
                java.time.Period.parse(period), com.ash.suci.records.retention.RetentionTrigger.valueOf(trigger), null,
                com.ash.suci.records.retention.RetentionAction.REVIEW, "SEC 17a-4(b)(4)"), "Records of this desk are kept for their period.", "cora");
        changes.approve(change, "cole", null, null);
        UUID schedule = UUID.fromString(one("SELECT schedule_id FROM retention_schedules WHERE code = '" + code + "' AND tx_to IS NULL"));
        changes.approve(retention.proposeBinding(node, schedule, "This desk keeps its records by this schedule.", "cora"), "cole", null, null);
        return schedule;
    }

    /** Holds the sweep's lease: its fencing token. */
    long lease() throws SQLException {
        exec("DELETE FROM cluster_leases WHERE lease_name = 'retention-sweep'");
        return Long.parseLong(one("INSERT INTO cluster_leases (lease_name, expires_at) VALUES ('retention-sweep', now() + interval '1 hour') RETURNING fencing_token"));
    }

    UUID itemOf(UUID card) throws SQLException {
        String s = one("SELECT item_id FROM disposition_items WHERE card_id = '" + card + "' ORDER BY created_at DESC LIMIT 1");
        return s == null ? null : UUID.fromString(s);
    }

    String stateOf(UUID item) throws SQLException {
        return one("SELECT state FROM disposition_items WHERE item_id = '" + item + "'");
    }

    void exec(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    String one(String sql) throws SQLException {
        List<String> all = strings(sql);
        return all.isEmpty() ? null : all.getFirst();
    }

    List<String> strings(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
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
