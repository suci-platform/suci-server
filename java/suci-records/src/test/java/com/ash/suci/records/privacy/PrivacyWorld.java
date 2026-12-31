// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.keys.MasterKey;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.records.RecordsSettings;
import com.ash.suci.records.certificates.PgCertificates;
import com.ash.suci.records.holds.MatterChanges;
import com.ash.suci.records.holds.PgMatters;
import com.ash.suci.records.store.RecordsStore;
import com.ash.suci.records.walls.Barriers;
import com.ash.suci.records.walls.Insider;
import com.ash.suci.records.walls.PgWalls;
import com.ash.suci.records.walls.WallChanges;
import com.ash.suci.trust.sign.SigningKey;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;

/**
 * A fresh database for one test class of the privacy lane, built from the one schema file (needs {@code SUCI_TEST_DB_URL}, else skipped;
 * dropped on close). The Test Strategy's bank: Market Risk (its Limits Policy) behind a wall with olga inside, Credit with its procedure and a
 * client file. priya is a privacy officer who also reads Risk (so she reads Credit and not the walled Market Risk); cora and cole are
 * compliance officers (approvals, holds; cole also holds the keys, to test the seats); kim is a key custodian; olga owns the Limits Policy
 * and is inside the wall; cruz curates Credit; ivy reads Risk and holds nothing else; ada administers the Bank and manages walls. The stores
 * are wired as the server wires them, with a test master key, a real signing key, and terms that split on anything not a letter or digit.
 */
final class PrivacyWorld implements AutoCloseable {

    static final CallNumber BANK = CallNumber.parse("o=Bank");
    static final CallNumber RISK = CallNumber.parse("ou=Risk,o=Bank");
    static final CallNumber MARKET = CallNumber.parse("ou=Market Risk,ou=Risk,o=Bank");
    static final CallNumber LIMITS = CallNumber.parse("cn=Market Risk Limits Policy,ou=Market Risk,ou=Risk,o=Bank");
    static final CallNumber CREDIT = CallNumber.parse("ou=Credit,ou=Risk,o=Bank");
    static final CallNumber PROCEDURE = CallNumber.parse("cn=Credit Procedure,ou=Credit,ou=Risk,o=Bank");
    static final CallNumber CLIENT = CallNumber.parse("cn=Client File,ou=Credit,ou=Risk,o=Bank");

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

    /** Lower case, split on anything not a letter or digit: one group, no stemmer (the server passes Sprint 11's analyzer). */
    static final DsarSearch.Terms TERMS = new DsarSearch.Terms() {
        @Override
        public List<String> stemmed() {
            return List.of("en");
        }

        @Override
        public String other() {
            return "und";
        }

        @Override
        public List<String> terms(String group, String text) {
            return Arrays.stream(text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")).filter(s -> !s.isEmpty()).toList();
        }
    };

    private final String admin, user, password;
    private final String name = "suci_ptest_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    final HikariDataSource ds;
    final SigningKey signer = SigningKey.generate();
    final RecordsStore store;
    final PgAccessControl access;
    final PgAdminChanges changes;
    final PgEditionKeys keys;
    final PgMatters matters;
    final PgCertificates certificates;
    final PgWalls walls;
    final PgDsarCases cases;
    final PgDsarSearch search;
    final PgErasures erasures;

    /** Sets a server setting for every new session of the test database and renews the pool's connections (a fixed name and value). */
    void databaseSetting(String setting, String value) throws SQLException {
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("ALTER DATABASE " + name + " SET " + setting + " = " + value);
        }
        ds.getHikariPoolMXBean().softEvictConnections();
    }

    private PrivacyWorld() throws SQLException {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
            // CONFIGURATION: Sūci's sessions never log statement parameters (the DSAR search refuses otherwise)
            st.execute("ALTER DATABASE " + name + " SET log_parameter_max_length = 0");
        }
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, password)) {
            SchemaFile.build(c);
        }
        ds = Database.open(new SuciConfig.Database(url, user, password, 6), "privacy-test");
        PgDirectory dir = new PgDirectory(ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK, NodeType.WING, "Risk");
        dir.add(MARKET, NodeType.STACK, "Market Risk");
        dir.add(LIMITS, NodeType.VOLUME, "Limits");
        dir.add(CREDIT, NodeType.STACK, "Credit");
        dir.add(PROCEDURE, NodeType.VOLUME, "Procedure");
        dir.add(CLIENT, NodeType.VOLUME, "Client File");
        exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('priya', 'USER', 'Privacy Priya'), ('cora', 'USER', 'Compliance Cora'), "
                + "('cole', 'USER', 'Compliance Cole'), ('kim', 'USER', 'Key custodian Kim'), ('olga', 'USER', 'Owner Olga'), ('cruz', 'USER', 'Credit curator'), "
                + "('ivy', 'USER', 'Reader Ivy'), ('ada', 'USER', 'Admin Ada')");
        exec("INSERT INTO principals (principal_id, kind, display_name, sponsor) VALUES ('priyabot', 'AGENT', 'Priya bot', 'priya')");
        role("priya", "privacy-officer", null);
        role("priya", "reader", RISK);
        role("cora", "compliance-officer", null);
        role("cole", "compliance-officer", null);
        role("cole", "key-custodian", null);
        role("kim", "key-custodian", null);
        role("olga", "reader", RISK);
        role("cruz", "curator", CREDIT);
        role("ivy", "reader", RISK);
        role("ada", "admin", BANK);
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
        access = new PgAccessControl(ds);
        List<ChangeHandler> handlers = new ArrayList<>(WallChanges.all("n1", RecordsSettings.DEFAULT));
        handlers.add(new MatterChanges(store));
        handlers.add(new DsarChanges(store, RecordsSettings.DEFAULT));
        handlers.add(new ErasureChanges(store));
        changes = new PgAdminChanges(ds, handlers, "n1", true);
        matters = new PgMatters(store, changes);
        certificates = new PgCertificates(store, signer);
        walls = new PgWalls(new Barriers(ds, "n1", (provider, ref) -> TEST_KEY), changes);
        cases = new PgDsarCases(store, changes, access);
        search = new PgDsarSearch(store, access, TERMS);
        erasures = new PgErasures(store, changes, keys, certificates);
        // Market Risk behind a wall, olga inside it (approved by a second person), and olga the Limits Policy's owner
        UUID wall = walls.open("W-MARKET", List.of(MARKET), "The rates desk works a deal.", "ada");
        changes.approve(walls.proposeInsiders(wall, List.of(new Insider.Person("olga")), "Olga owns the limits.", "ada"), "cora", null, null);
        exec("INSERT INTO volume_owners (node_id, principal_id, set_by, change_id) SELECT node_id, 'olga', 'ada', gen_random_uuid() FROM library_nodes "
                + "WHERE call_number = '" + LIMITS + "'");
    }

    static PrivacyWorld create() throws SQLException {
        Assumptions.assumeTrue(System.getenv("SUCI_TEST_DB_URL") != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        return new PrivacyWorld();
    }

    void role(String who, String role, CallNumber at) throws SQLException {
        exec("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) VALUES ('" + who + "', '" + role + "', '"
                + (at == null ? "" : at.ltree()) + "'::ltree, now() - interval '1 day', 'setup')");
    }

    /** Whether the principal reads the node now, by the one scope every door uses. */
    boolean reads(String who, CallNumber node) {
        return access.scope(who, Permission.READ, AsOf.now()).covers(node);
    }

    /** A new Volume under {@code parent}. */
    CallNumber volume(CallNumber parent, String label) throws SQLException {
        CallNumber v = CallNumber.parse("cn=" + label + "," + parent);
        new PgDirectory(ds).add(v, NodeType.VOLUME, label);
        return v;
    }

    /** A published Edition of {@code volume} under its own new key; its card id. */
    UUID edition(CallNumber volume, int version) throws SQLException {
        String keyId = keys.newEditionKey(volume).keyId();
        UUID card = UUID.fromString(one("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, "
                + "protection, key_id, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, " + version + ", 'v=" + version + "," + volume
                + "', repeat('a', 64), '\\x00', '" + signer.keyId() + "', '{}', 'ENVELOPE', '" + keyId + "', 'delta', 's', 'urn:dn:" + UUID.randomUUID()
                + "' FROM library_nodes WHERE call_number = '" + volume + "' RETURNING card_id"));
        exec("INSERT INTO edition_events (card_id, kind, actor, at) VALUES ('" + card + "', 'PUBLISHED', 'setup', now() - interval '1 day')");
        return card;
    }

    /** A passage of the card whose stored terms are {@code words} (split on spaces), its text sealed (a placeholder: the search never reads it). */
    void passage(UUID card, int ordinal, String words) throws SQLException {
        String[] terms = words.toLowerCase(Locale.ROOT).split(" ");
        StringBuilder lex = new StringBuilder();
        for (int i = 0; i < terms.length; i++) {
            lex.append('\'').append(terms[i]).append("':").append(i + 1).append(' ');
        }
        exec("INSERT INTO catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, chunker_version, content_enc, lex, "
                + "lex_length) SELECT card_id, card_no, " + ordinal + ", 'TEXT', 'en', '', 'char=0,10', " + terms.length + ", repeat('b', 64), 'c1', '\\x01'::bytea, '"
                + lex.toString().replace("'", "''") + "'::tsvector, " + terms.length + " FROM catalog_cards WHERE card_id = '" + card + "'");
    }

    /** A Tier 2 entity mention of the card. */
    void mention(UUID card, int ordinal, String text) throws SQLException {
        exec("INSERT INTO extractions (card_id, tier, ordinal, kind, label, value, span_ref) VALUES ('" + card + "', 2, " + ordinal + ", 'ENTITY', 'PERSON', "
                + "jsonb_build_object('text', '" + text + "'::text, 'score', 0.9), 'char=0,8')");
    }

    /** A Tier 1 fact of the card, its text as written. */
    void fact(UUID card, int ordinal, String text) throws SQLException {
        exec("INSERT INTO facts (card_id, tier, ordinal, kind, value_text, span_ref, extractor) VALUES ('" + card + "', 1, " + ordinal + ", 'COUNT', '" + text
                + "', 'char=0,8', 't1')");
    }

    /** A statement in the card's Edition graph whose object is the literal {@code text}. */
    void literal(UUID card, String text) throws SQLException {
        long base = 9_000_000_000L + (long) (Math.random() * 1_000_000) * 10;
        exec("INSERT INTO rdf_terms (term_id, kind, lexical, term_hash) VALUES (" + base + ", 1, 'http://www.w3.org/2001/XMLSchema#string', "
                + "decode(md5(random()::text), 'hex')) ON CONFLICT DO NOTHING");
        exec("INSERT INTO rdf_terms (term_id, kind, lexical, datatype_id, term_hash) VALUES (" + (base + 1) + ", 3, '" + text + "', " + base
                + ", decode(md5(random()::text), 'hex'))");
        exec("INSERT INTO rdf_terms (term_id, kind, lexical, term_hash) VALUES (" + (base + 2) + ", 1, 'urn:x:client', decode(md5(random()::text), 'hex')), ("
                + (base + 3) + ", 1, 'urn:x:name', decode(md5(random()::text), 'hex'))");
        exec("INSERT INTO rdf_graphs (iri, tier, card_id, ltree_path) SELECT cc.edition_graph_uri, 'EDITION', cc.card_id, n.ltree_path FROM catalog_cards cc "
                + "JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE cc.card_id = '" + card + "'");
        exec("INSERT INTO rdf_quads (g, s, p, o) SELECT graph_id, " + (base + 2) + ", " + (base + 3) + ", " + (base + 1) + " FROM rdf_graphs WHERE card_id = '"
                + card + "'");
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
