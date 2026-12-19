// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Schema 0.17.0 (Sprint 8): committing an Edition is not enough for readers; the Dock must publish it (PUBLISHED) or a curator release it
 * from the Hold Shelf (RELEASED), and a quarantine (not yet released) or shredding hides it again, so readers stay on the one before.
 * Also the Hold Shelf's write-once rule and the SCIM provisioner's isolation, which the database enforces whoever writes.
 *
 * <p>Timeline (2027): @1 committed 1 Jan, published 1 Jan 01:00; @2 committed 1 Feb, published 1 Feb 01:00; @3 committed 1 Mar, held
 * (QUARANTINED) 1 Mar 01:00, released 10 Mar; @4 committed 1 Apr and never published.
 */
class PublicationRuleTest {

    static TestDatabase db;
    static String volume;
    static String other;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        CallNumber doc = CallNumber.parse("cn=Credit Policy,ou=Credit,ou=Risk,o=Bank");
        CallNumber doc2 = CallNumber.parse("cn=Other,ou=Credit,ou=Risk,o=Bank");
        dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(doc.parent().parent(), NodeType.WING, "Risk");
        dir.add(doc.parent(), NodeType.STACK, "Credit");
        dir.add(doc, NodeType.VOLUME, "Credit Policy");
        dir.add(doc2, NodeType.VOLUME, "Other");
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            volume = nodeId(st, doc);
            other = nodeId(st, doc2);
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
            card(c, volume, 1, "2027-01-01T00:00Z");
            card(c, volume, 2, "2027-02-01T00:00Z");
            card(c, volume, 3, "2027-03-01T00:00Z");
            card(c, volume, 4, "2027-04-01T00:00Z");
            event(c, volume, 1, "PUBLISHED", "2027-01-01T01:00Z");
            event(c, volume, 2, "PUBLISHED", "2027-02-01T01:00Z");
            event(c, volume, 3, "QUARANTINED", "2027-03-01T01:00Z");
            event(c, volume, 3, "RELEASED", "2027-03-10T00:00Z");
            card(c, other, 1, "2027-01-01T00:00Z");
            card(c, other, 2, "2027-02-01T00:00Z");
            event(c, other, 1, "PUBLISHED", "2027-01-01T00:00Z");
            event(c, other, 2, "PUBLISHED", "2027-02-01T00:00Z");
            event(c, other, 2, "QUARANTINED", "2027-03-01T00:00Z");
            event(c, other, 2, "RELEASED", "2027-04-01T00:00Z");
            event(c, other, 2, "SHREDDED", "2027-05-01T00:00Z");
        }
    }

    static String nodeId(Statement st, CallNumber cn) throws SQLException {
        try (ResultSet rs = st.executeQuery("SELECT node_id FROM library_nodes WHERE call_number = '" + cn + "'")) {
            rs.next();
            return rs.getString(1);
        }
    }

    static void card(Connection c, String vol, int v, String committed) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, committed_at, sha256, signature, "
                + "signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) VALUES (?::uuid, ?, ?, ?::timestamptz, "
                + "repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:g')")) {
            ps.setString(1, vol);
            ps.setInt(2, v);
            ps.setString(3, "v=" + v + "," + vol);
            ps.setString(4, committed);
            ps.executeUpdate();
        }
    }

    static void event(Connection c, String vol, int v, String kind, String at) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor, at) SELECT card_id, ?, 'test', ?::timestamptz "
                + "FROM catalog_cards WHERE volume_node_id = ?::uuid AND version_num = ?")) {
            ps.setString(1, kind);
            ps.setString(2, at);
            ps.setString(3, vol);
            ps.setInt(4, v);
            ps.executeUpdate();
        }
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    /** The version a reader of {@code vol} sees, at and as known at {@code knownAt}; null for nothing. */
    static Integer seen(String vol, String knownAt) throws SQLException {
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT cc.version_num FROM catalog_cards cc WHERE cc.card_id = reader_edition(?::uuid, ?::timestamptz, ?::timestamptz)")) {
            ps.setString(1, vol);
            ps.setString(2, knownAt);
            ps.setString(3, knownAt);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : null;
            }
        }
    }

    @Test
    void readersSeeOnlyWhatWasPublishedOrReleased() throws SQLException {
        assertNull(seen(volume, "2027-01-01T00:30Z"), "@1 committed, not yet published: nothing");
        assertEquals(1, seen(volume, "2027-01-01T01:00Z"), "published at that instant");
        assertEquals(1, seen(volume, "2027-02-01T00:30Z"), "@2 committed, not yet published: still @1");
        assertEquals(2, seen(volume, "2027-02-15T00:00Z"));
        assertEquals(2, seen(volume, "2027-03-05T00:00Z"), "@3 held: readers stay on @2");
        assertEquals(3, seen(volume, "2027-03-10T00:00Z"), "@3 released");
        assertEquals(3, seen(volume, "2027-12-31T00:00Z"), "@4 never published: readers stay on @3");
    }

    @Test
    void aQuarantineHidesAPublishedEditionAndShreddingHidesItForGood() throws SQLException {
        assertEquals(2, seen(other, "2027-02-15T00:00Z"));
        assertEquals(1, seen(other, "2027-03-15T00:00Z"), "a published @2 quarantined: back to @1");
        assertEquals(2, seen(other, "2027-04-15T00:00Z"), "released again");
        assertEquals(1, seen(other, "2027-05-15T00:00Z"), "shredded: never shown again");
    }

    @Test
    void aHoldIsOnlyResolvedOnce() throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            String card = "(SELECT card_id FROM catalog_cards WHERE volume_node_id = '" + volume + "' AND version_num = 4)";
            st.execute("INSERT INTO hold_shelf (card_id, reason, report_ttl, report_sha256, violations) VALUES (" + card + ", 'SHACL', 'report', repeat('b', 64), 1)");
            assertThrows(SQLException.class, () -> st.execute("INSERT INTO hold_shelf (card_id, reason, report_sha256) VALUES (" + card
                    + ", 'SHACL', repeat('b', 64))"), "one open hold per card");
            assertThrows(SQLException.class, () -> st.execute("UPDATE hold_shelf SET violations = 0"));
            st.execute("UPDATE hold_shelf SET resolved_at = now(), resolution = 'WITHDRAWN', resolved_by = 'curator', note = 'not wanted any more'");
            assertThrows(SQLException.class, () -> st.execute("UPDATE hold_shelf SET resolution = 'RELEASED'"), "resolved once");
            assertThrows(SQLException.class, () -> st.execute("UPDATE hold_shelf SET note = 'second thoughts'"), "noted once");
            assertThrows(SQLException.class, () -> st.execute("UPDATE hold_shelf SET report_ttl = 'other'"));
            assertThrows(SQLException.class, () -> st.execute("UPDATE hold_shelf SET report_ttl = NULL"), "only shredding empties the report");
            st.execute("INSERT INTO edition_events (card_id, kind, actor, at) VALUES (" + card + ", 'SHREDDED', 'custodian', '2099-01-01T00:00Z')");
            st.execute("UPDATE hold_shelf SET report_ttl = NULL");                       // shredding empties the report
            assertThrows(SQLException.class, () -> st.execute("DELETE FROM hold_shelf"));
        }
    }

    @Test
    void theProvisionerRoleGoesOnlyToAServiceThatHoldsNothingElse() throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO principals (principal_id, kind, display_name) VALUES ('scim-entra', 'SERVICE', 'Entra'), ('alice', 'USER', 'Alice'), "
                    + "('bob', 'USER', 'Bob')");
            String assign = "INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) VALUES ('%s', '%s', 'bank', now(), 'bob')";
            assertThrows(SQLException.class, () -> st.execute(assign.formatted("alice", "provisioner")), "not to a person");
            st.execute(assign.formatted("scim-entra", "provisioner"));
            assertThrows(SQLException.class, () -> st.execute(assign.formatted("scim-entra", "reader")), "no content rights beside it");
            ResultSet rs = st.executeQuery("SELECT count(*) FROM role_permissions WHERE permission = 'scim.provision'");
            rs.next();
            assertEquals(1, rs.getInt(1), "only the provisioner role carries scim.provision (not even system-admin)");
            st.execute("INSERT INTO principals (principal_id, kind, display_name, user_name) VALUES ('p1', 'USER', 'P1', 'Carol@Bank.example')");
            assertThrows(SQLException.class, () -> st.execute("INSERT INTO principals (principal_id, kind, display_name, user_name) VALUES "
                    + "('p2', 'USER', 'P2', 'carol@bank.example')"), "userName is unique ignoring case");
        }
    }
}
