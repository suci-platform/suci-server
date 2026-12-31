// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.workflow;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.keys.MasterKey;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgHoldShelf;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.records.store.RecordsStore;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;

/**
 * A fresh database for the workflow tests (needs {@code SUCI_TEST_DB_URL}, else skipped; dropped on close): Credit and Market Risk, each with
 * a document; wes writes (and has an agent), cora and carl curate Risk, mona curates Market Risk only, ivy reads Risk, ada administers the
 * Bank and chloe (compliance) checks changes. The stores are wired as the server wires them.
 */
final class WorkflowWorld implements AutoCloseable {

    static final CallNumber BANK = CallNumber.parse("o=Bank");
    static final CallNumber RISK = CallNumber.parse("ou=Risk,o=Bank");
    static final CallNumber CREDIT = CallNumber.parse("ou=Credit,ou=Risk,o=Bank");
    static final CallNumber POLICY = CallNumber.parse("cn=Credit Policy,ou=Credit,ou=Risk,o=Bank");
    static final CallNumber MARKET = CallNumber.parse("ou=Market Risk,ou=Risk,o=Bank");
    static final CallNumber LIMITS = CallNumber.parse("cn=Limits,ou=Market Risk,ou=Risk,o=Bank");

    private static final MasterKey TEST_KEY = new MasterKey() {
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
    private final String name = "suci_flow_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    final HikariDataSource ds;
    final PgAdminChanges changes;
    final PgWorkflows workflows;
    final PgRecordTasks tasks;
    final PgDock dock;
    final PgHoldShelf shelf;

    /** An Edition on its way through the Dock, at its claimed graph step. */
    record Held(UUID card, UUID acquisition, PgDock.Work work) {
    }

    private WorkflowWorld() throws SQLException {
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
        ds = Database.open(new SuciConfig.Database(url, user, password, 6), "workflow-test");
        PgDirectory dir = new PgDirectory(ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK, NodeType.WING, "Risk");
        dir.add(CREDIT, NodeType.STACK, "Credit");
        dir.add(POLICY, NodeType.VOLUME, "Credit Policy");
        dir.add(MARKET, NodeType.STACK, "Market Risk");
        dir.add(LIMITS, NodeType.VOLUME, "Limits");
        exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('ada', 'USER', 'Ada'), ('chloe', 'USER', 'Chloe'), ('wes', 'USER', 'Wes'), "
                + "('cora', 'USER', 'Cora'), ('carl', 'USER', 'Carl'), ('mona', 'USER', 'Mona'), ('ivy', 'USER', 'Ivy')");
        exec("INSERT INTO principals (principal_id, kind, display_name, sponsor) VALUES ('wesbot', 'AGENT', 'Wes bot', 'wes')");
        exec("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        exec("INSERT INTO key_rings (ring_id, provider, master_ref, scope_path, created_by) VALUES ('r', 'LOCAL', 'k', 'Bank', 'test')");
        role("ada", "admin", BANK);
        role("chloe", "compliance-officer", null);
        role("wes", "curator", RISK);                   // wes could decide any step of another's Edition, never of his own
        role("cora", "curator", RISK);
        role("carl", "curator", RISK);
        role("mona", "curator", MARKET);
        role("ivy", "reader", RISK);
        PgAccessControl access = new PgAccessControl(ds);
        RecordsStore store = new RecordsStore(ds, "n1", (provider, ref) -> TEST_KEY);
        changes = new PgAdminChanges(ds, List.of(new WorkflowChanges(store)), "n1", true);
        dock = new PgDock(ds);
        shelf = new PgHoldShelf(ds);
        workflows = new PgWorkflows(store, changes, access, dock);
        tasks = new PgRecordTasks(store, access);
    }

    static WorkflowWorld create() throws SQLException {
        Assumptions.assumeTrue(System.getenv("SUCI_TEST_DB_URL") != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        return new WorkflowWorld();
    }

    void role(String who, String role, CallNumber at) throws SQLException {
        exec("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) VALUES ('" + who + "', '" + role + "', '"
                + (at == null ? "" : at.ltree()) + "'::ltree, now() - interval '1 day', 'setup')");
    }

    UUID builtIn() throws SQLException {
        return UUID.fromString(one("SELECT definition_id FROM workflow_definitions WHERE code = 'review-approve' AND version = 1"));
    }

    /** Binds a definition at a node as two people do. */
    void bind(CallNumber at, UUID definition) throws SQLException {
        UUID change = workflows.proposeBinding(at, definition, "New Editions here need review.", "ada");
        changes.approve(change, "chloe", "agreed", "workflow.bind");
    }

    /** An Edition of the Volume acquired by {@code author}, at its claimed graph step. */
    Held acquire(CallNumber volume, String author, int version) throws SQLException {
        UUID card = UUID.randomUUID(), acquisition = UUID.randomUUID();
        exec("INSERT INTO catalog_cards (card_id, volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, protection, "
                + "lake_format, lake_snapshot_ref, edition_graph_uri) SELECT '" + card + "', node_id, " + version + ", 'v=" + version + "," + volume
                + "', repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:dn:" + card + "' FROM library_nodes WHERE call_number = '" + volume + "'");
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            PgDock.start(c, acquisition, card, UUID.fromString(one("SELECT node_id FROM library_nodes WHERE call_number = '" + volume + "'")), author, "n1",
                    Map.of(), "graph");
            c.commit();
        }
        return new Held(card, acquisition, dock.claim("n1", Duration.ofMinutes(5)).orElseThrow());
    }

    /** The same Edition's graph step claimed once more, as a retry would. */
    Held acquireAgain(Held h) throws SQLException {
        exec("INSERT INTO work_queue (kind, partition_key, payload) SELECT kind, partition_key, payload FROM work_queue WHERE work_id = " + h.work().id());
        return new Held(h.card(), h.acquisition(), dock.claim("n1", Duration.ofMinutes(5)).orElseThrow());
    }

    boolean gate(Held h, String author) {
        return workflows.holdForReview(h.work(), "n1", h.acquisition(), h.card(), author);
    }

    UUID run(Held h) throws SQLException {
        return UUID.fromString(one("SELECT run_id FROM workflow_runs WHERE card_id = '" + h.card() + "'"));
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
