// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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
 * Owner's rule: an Edition (and a document) may have an effective time, before which readers do not see it, and an expiry, after which
 * they do not; nothing is deleted. Timeline used here (2027): @1 from Jan; @2 committed in Feb, effective 1 Mar; @3 committed in Apr,
 * effective 1 May, expires 1 Sep.
 */
class VisibilityWindowTest {

    static TestDatabase db;
    static String volume;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        CallNumber doc = CallNumber.parse("cn=Limits Policy,ou=Limits,ou=Risk,o=Bank");
        dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(doc.parent().parent(), NodeType.WING, "Risk");
        dir.add(doc.parent(), NodeType.STACK, "Limits");
        dir.add(doc, NodeType.VOLUME, "Limits Policy");
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            ResultSet rs = st.executeQuery("SELECT node_id FROM library_nodes WHERE call_number = '" + doc + "'");
            rs.next();
            volume = rs.getString(1);
            card(c, 1, "2027-01-02", null, null);
            card(c, 2, "2027-02-10", "2027-03-01", null);
            card(c, 3, "2027-04-10", "2027-05-01", "2027-09-01");
        }
    }

    static void card(Connection c, int v, String committed, String effective, String expires) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL') ON CONFLICT DO NOTHING");
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, committed_at, effective_at, expires_at, "
                + "sha256, signature, signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) VALUES (?::uuid, ?, ?, "
                + "?::timestamptz, ?::timestamptz, ?::timestamptz, repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:g')")) {
            ps.setString(1, volume);
            ps.setInt(2, v);
            ps.setString(3, "v=" + v + ",cn=Limits Policy");
            ps.setString(4, committed);
            ps.setString(5, effective);
            ps.setString(6, expires);
            ps.executeUpdate();
        }
        // as the Dock does at the end of the saga: readers see an Edition only once it is published (here, as it was committed)
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor, at) SELECT card_id, 'PUBLISHED', 'dock', "
                + "committed_at FROM catalog_cards WHERE volume_node_id = ?::uuid AND version_num = ?")) {
            ps.setString(1, volume);
            ps.setInt(2, v);
            ps.executeUpdate();
        }
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    /** The version number a reader sees at {@code at}, as known at {@code knownAt}; null for nothing. */
    static Integer seen(String at, String knownAt) throws SQLException {
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT cc.version_num FROM catalog_cards cc WHERE cc.card_id = reader_edition(?::uuid, ?::timestamptz, ?::timestamptz)")) {
            ps.setString(1, volume);
            ps.setString(2, at);
            ps.setString(3, knownAt);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : null;
            }
        }
    }

    @Test
    void anEditionAppearsOnlyFromItsEffectiveTime() throws SQLException {
        assertEquals(1, seen("2027-02-15", "2027-12-31"), "@2 is published but not yet effective: readers still see @1");
        assertEquals(2, seen("2027-03-01", "2027-12-31"));
        assertEquals(2, seen("2027-04-20", "2027-12-31"), "@3 is published but not yet effective");
        assertEquals(3, seen("2027-05-01", "2027-12-31"));
    }

    @Test
    void anExpiredEditionIsHiddenNotDeletedAndDoesNotBringBackTheOldOne() throws SQLException {
        assertNull(seen("2027-09-01", "2027-12-31"), "@3 expired: readers see nothing, not @2");
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM catalog_cards WHERE volume_node_id = '" + volume + "'")) {
            rs.next();
            assertEquals(3, rs.getInt(1), "every Edition is still there");
        }
    }

    @Test
    void theTimeMachineAnswersAsTheSystemKnewIt() throws SQLException {
        assertEquals(1, seen("2027-03-15", "2027-02-01"), "known on 1 Feb, before @2 was committed");
        assertEquals(2, seen("2027-03-15", "2027-03-20"));
    }

    @Test
    void theDocumentsOwnWindowHidesEveryEdition() throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO volume_windows (volume_node_id, expires_at, tx_from, set_by) VALUES ('" + volume
                    + "', '2027-06-01', '2027-05-15', 'curator')");
        }
        assertEquals(3, seen("2027-05-20", "2027-12-31"));
        assertNull(seen("2027-06-02", "2027-12-31"), "the document has expired");
        assertEquals(3, seen("2027-06-02", "2027-05-01"), "known before the document's expiry was set");
    }
}
