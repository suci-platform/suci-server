// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.EncryptionMode;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.core.keys.LocalMasterKey;
import com.ash.suci.core.keys.Protection;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Edition keys managed in the database: wrapped data keys, policies down the tree, crypto-shredding and legal hold. */
class PgEditionKeysTest {

    static final CallNumber BANK = CallNumber.parse("o=Bank");
    static final CallNumber RISK = CallNumber.parse("ou=Risk,o=Bank");
    static final CallNumber PUBLIC = CallNumber.parse("ou=Public,o=Bank");
    static final CallNumber POLICY = CallNumber.parse("cn=Credit Policy,ou=Credit,ou=Risk,o=Bank");
    static final UUID APPROVED = UUID.randomUUID();
    static TestDatabase db;
    static PgEditionKeys keys;
    static final byte[] MASTER = Envelope.newKey();

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK, NodeType.WING, "Risk");
        dir.add(PUBLIC, NodeType.WING, "Public");
        dir.add(POLICY.parent(), NodeType.STACK, "Credit");
        keys = new PgEditionKeys(db.ds, (provider, ref) -> new LocalMasterKey(ref, MASTER));
        keys.addRing("bank-2026", "LOCAL", "bank-2026.key", BANK, "setup");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void aRingRecordsItsMasterKeysFingerprintOnceAndListsItsLocalKeys() {
        var checks = PgEditionKeys.checks(db.ds);
        assertTrue(checks.expected("bank-2026.key").isEmpty(), "nothing until first use");
        assertEquals("00112233aabbccdd", checks.record("bank-2026.key", "00112233aabbccdd"));
        assertEquals("00112233aabbccdd", checks.record("bank-2026.key", "ffffffffffffffff"), "the first fingerprint stays; a second is told the first");
        assertEquals("00112233aabbccdd", checks.expected("bank-2026.key").orElseThrow());
        assertTrue(keys.localRefs().contains("bank-2026.key"));
        assertTrue(keys.masterKeyProblems().isEmpty(), "this test's master key function opens every ring");
    }

    @Test
    void aDataKeyIsStoredOnlyWrappedAndOpensTheContent() throws SQLException {
        EditionKey k = keys.newEditionKey(POLICY);
        byte[] sealed = Envelope.seal(k.dataKey(), "Limit: 25% of capital".getBytes(StandardCharsets.UTF_8), POLICY + "@1|" + k.keyId());
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement();
             var rs = st.executeQuery("SELECT wrapped_key FROM edition_keys WHERE key_id = '" + k.keyId() + "'")) {
            rs.next();
            byte[] stored = rs.getBytes(1);
            assertFalse(java.util.Arrays.equals(stored, k.dataKey()), "never in the clear");
            assertTrue(stored.length > 32);
        }
        assertArrayEquals(k.dataKey(), keys.open(k.keyId()).dataKey());
        assertEquals("Limit: 25% of capital", new String(Envelope.open(keys.open(k.keyId()).dataKey(), sealed, POLICY + "@1|" + k.keyId()), StandardCharsets.UTF_8));
        assertThrows(KeyException.class, () -> Envelope.open(k.dataKey(), sealed, POLICY + "@2|" + k.keyId()), "bound to its Edition");
        assertFalse(k.toString().contains("[B"), "never printed");
    }

    @Test
    void policiesInheritTightenFreelyAndLoosenOnlyWithApproval() {
        assertEquals(EncryptionMode.REQUIRED, keys.modeAt(POLICY), "secure by default");
        assertThrows(KeyException.class, () -> keys.setMode(PUBLIC, EncryptionMode.NONE, "admin", null));
        keys.setMode(PUBLIC, EncryptionMode.NONE, "admin", APPROVED);
        assertEquals(Protection.NONE, keys.decide(PUBLIC.child("cn", "Basel III text"), true, false));
        assertThrows(KeyException.class, () -> keys.decide(PUBLIC.child("cn", "Staff list"), false, true), "personal data is always encrypted");
        keys.setMode(RISK, EncryptionMode.REQUIRED, "admin", null);
        assertEquals(Protection.ENVELOPE, keys.decide(POLICY, false, false));
    }

    @Test
    void shreddingWipesTheKeyForGoodButNotUnderLegalHold() throws SQLException {
        EditionKey held = keys.newEditionKey(POLICY);
        UUID card = card("cn=Held Policy,ou=Credit,ou=Risk,o=Bank", held.keyId());
        String matter;
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO principals (principal_id, kind, display_name) VALUES ('legal', 'USER', 'Legal'), ('legal2', 'USER', 'Legal 2') "
                    + "ON CONFLICT DO NOTHING");
            // S17: a hold is an open matter, read by card_held in the shred's own transaction; a matter over the Risk Wing holds the Edition
            try (var rs = st.executeQuery("INSERT INTO legal_matters (code, title_enc, key_enc, opened_by) VALUES ('M-KEYS', '\\x01', '\\x02', 'legal') "
                    + "RETURNING matter_id")) {
                rs.next();
                matter = rs.getString(1);
            }
            st.execute("INSERT INTO matter_scopes (matter_id, kind, node_id, added_by) SELECT '" + matter + "', 'NODE', node_id, 'legal' FROM library_nodes "
                    + "WHERE call_number = '" + RISK + "'");
        }
        var e = assertThrows(KeyException.class, () -> keys.destroy(held.keyId(), "custodian", ShredApproval.of(db.ds, held.keyId())));
        assertEquals(PgEditionKeys.LEGAL_HOLD, e.getMessage(), "one sentence, and no matter named to the person who asked");
        assertTrue(e.getMessage().contains("legal hold"), e.getMessage());
        assertThrows(KeyException.class, () -> keys.destroy(held.keyId(), "custodian", null), "needs approval");

        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            String change;
            try (var rs = st.executeQuery("INSERT INTO admin_changes (kind, payload, proposed_by, reason, state, decided_by, decided_at) VALUES ('matter.release', '{}', "
                    + "'legal', 'settled', 'APPROVED', 'legal2', now()) RETURNING change_id")) {
                rs.next();
                change = rs.getString(1);
            }
            st.execute("UPDATE legal_matters SET state = 'RELEASED', released_at = now(), released_by = 'legal2', change_id = '" + change + "' WHERE matter_id = '"
                    + matter + "'");
        }
        keys.destroy(held.keyId(), "custodian", ShredApproval.of(db.ds, held.keyId()));
        assertEquals("DESTROYED", keys.state(held.keyId()).orElseThrow());
        assertThrows(KeyException.class, () -> keys.open(held.keyId()));
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement();
             var rs = st.executeQuery("SELECT count(*) FROM edition_events WHERE card_id = '" + card + "' AND kind = 'SHREDDED'")) {
            rs.next();
            assertEquals(1, rs.getInt(1), "the Edition records its shredding");
        }
    }

    @Test
    void aHeldEventAloneHoldsNothingTheMattersDecide() throws SQLException {
        EditionKey k = keys.newEditionKey(POLICY);
        UUID card = card("cn=Event Only,ou=Credit,ou=Risk,o=Bank", k.keyId());
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            // HELD on edition_events is the record curators hear on the feed, written after a matter; it is never what a shred reads
            st.execute("INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', 'HELD', 'legal')");
        }
        keys.destroy(k.keyId(), "custodian", ShredApproval.of(db.ds, k.keyId()));
        assertEquals("DESTROYED", keys.state(k.keyId()).orElseThrow());
    }

    @Test
    void oneKeyPerDataSubjectAndErasureIsFinal() {
        EditionKey a = keys.subjectKey("subject:emp-1042", POLICY);
        assertEquals(a.keyId(), keys.subjectKey("subject:emp-1042", POLICY).keyId());
        keys.destroy(a.keyId(), "custodian", ShredApproval.of(db.ds, a.keyId()));
        assertThrows(KeyException.class, () -> keys.subjectKey("subject:emp-1042", POLICY), "an erased subject is not silently re-keyed");
    }

    /**
     * S17 review L13: a bare key.shred is a destruction too, so it needs three different people: the change's proposer and approver never
     * destroy, the change names its key, and a change that is not approved, of another kind or for another key destroys nothing.
     */
    @Test
    void aBareKeyShredNeedsThreeDifferentPeople() throws SQLException {
        EditionKey k = keys.newEditionKey(POLICY);
        card("cn=Three People,ou=Credit,ou=Risk,o=Bank", k.keyId());
        UUID change = ShredApproval.of(db.ds, k.keyId());
        for (String seat : new String[] {ShredApproval.PROPOSER, ShredApproval.APPROVER}) {
            var e = assertThrows(KeyException.class, () -> keys.destroy(k.keyId(), seat, change), seat);
            assertEquals(PgEditionKeys.THREE_PEOPLE, e.getMessage());
        }
        assertEquals(PgEditionKeys.THREE_PEOPLE, assertThrows(KeyException.class, () -> keys.destroy(k.keyId(), "custodian", APPROVED)).getMessage(),
                "a change that is not there");
        EditionKey other = keys.newEditionKey(POLICY);
        assertEquals(PgEditionKeys.THREE_PEOPLE, assertThrows(KeyException.class, () -> keys.destroy(k.keyId(), "custodian", ShredApproval.of(db.ds,
                other.keyId()))).getMessage(), "a key.shred of another key");
        UUID proposed, wrongKind;
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            try (var rs = st.executeQuery("INSERT INTO admin_changes (kind, payload, proposed_by, reason) VALUES ('key.shred', jsonb_build_object('keyId', '"
                    + k.keyId() + "'), '" + ShredApproval.PROPOSER + "', 'r') RETURNING change_id")) {
                rs.next();
                proposed = rs.getObject(1, UUID.class);
            }
            try (var rs = st.executeQuery("INSERT INTO admin_changes (kind, payload, proposed_by, reason, state, decided_by, decided_at) VALUES ('role.assign', "
                    + "jsonb_build_object('keyId', '" + k.keyId() + "'), '" + ShredApproval.PROPOSER + "', 'r', 'APPROVED', '" + ShredApproval.APPROVER
                    + "', now()) RETURNING change_id")) {
                rs.next();
                wrongKind = rs.getObject(1, UUID.class);
            }
        }
        assertThrows(KeyException.class, () -> keys.destroy(k.keyId(), "custodian", proposed), "a proposal is not an approval");
        assertThrows(KeyException.class, () -> keys.destroy(k.keyId(), "custodian", wrongKind), "nor a change of another kind");
        assertEquals("ACTIVE", keys.state(k.keyId()).orElseThrow(), "every refusal left the key whole");
        keys.destroy(k.keyId(), "custodian", change);
        assertEquals("DESTROYED", keys.state(k.keyId()).orElseThrow(), "the third person destroys it");
    }

    private static UUID card(String volume, String keyId) throws SQLException {
        CallNumber v = CallNumber.parse(volume);
        new PgDirectory(db.ds).add(v, NodeType.VOLUME, "Held");
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL') ON CONFLICT DO NOTHING");
        }
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement();
             var rs = st.executeQuery("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, "
                     + "protection, key_id, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, 1, 'v=1," + volume.replace("'", "''")
                     + "', repeat('a', 64), '\\x00', 'sk-test', '{}', 'ENVELOPE', '" + keyId + "', 'delta', 's1', 'urn:g' FROM library_nodes WHERE call_number = '"
                     + v + "' RETURNING card_id")) {
            rs.next();
            return rs.getObject(1, UUID.class);
        }
    }
}
