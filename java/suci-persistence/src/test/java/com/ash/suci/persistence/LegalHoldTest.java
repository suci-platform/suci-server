// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.RecordsWorld.LIMITS;
import static com.ash.suci.persistence.RecordsWorld.PROCEDURE;
import static com.ash.suci.persistence.RecordsWorld.RISK;
import static com.ash.suci.persistence.RecordsWorld.RUNBOOK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.core.keys.LocalMasterKey;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * S17 §0 and §3 to §5 at the schema: one function says whether a card is held (card_held), from the open matters themselves, in the
 * transaction that destroys; a hold at a Wing refuses key.shred, an approved disposition and an approved erasure, and once released each goes
 * through; a matter being opened and a destruction past its check wait for each other; and the three seats of a destruction are three
 * different people, every pairing refused, an agent counted as its sponsor.
 */
class LegalHoldTest {

    static RecordsWorld w;
    static PgEditionKeys keys;
    static final byte[] MASTER = Envelope.newKey();
    static String schedule;

    @BeforeAll
    static void build() throws SQLException {
        w = new RecordsWorld();
        keys = new PgEditionKeys(w.db.ds, (provider, ref) -> new LocalMasterKey(ref, MASTER));
        keys.addRing("bank-2026", "LOCAL", "bank-2026.key", RecordsWorld.BANK, "setup");
        schedule = w.schedule("RS-7Y");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (w != null) {
            w.close();
        }
    }

    @Test
    void aMatterHoldsByEditionVolumeNodeAndCustodianAndAReleasedOrNarrowedOneHoldsNothing() throws SQLException {
        UUID one = w.card(RUNBOOK, 1, null), two = w.card(RUNBOOK, 2, null), other = w.card(PROCEDURE, 1, null);
        assertFalse(w.held(one));
        String byCard = w.matter("M-CARD", "CARD", "card_id", one.toString());
        assertTrue(w.held(one));
        assertFalse(w.held(two), "a CARD scope holds that Edition only");
        String byVolume = w.matter("M-VOL", "VOLUME", "node_id", w.node(RUNBOOK));
        assertTrue(w.held(two), "a VOLUME scope holds every Edition of it");
        UUID later = w.card(RUNBOOK, 3, null);
        assertTrue(w.held(later), "and Editions published after the matter opened");
        assertFalse(w.held(other));
        w.exec("INSERT INTO acquisitions (acquisition_id, card_id, volume_node_id, acquired_by) VALUES (gen_random_uuid(), '" + other + "', '"
                + w.node(PROCEDURE) + "', 'desk')");
        String byCustodian = w.matter("M-CUST", "CUSTODIAN", "principal_id", "desk");
        assertTrue(w.held(other), "a custodian holds what they acquired");
        assertEquals(List.of("M-CUST"), w.strings("SELECT code FROM card_holds('" + other + "')"), "the codes, for hold.manage only");

        w.release(byCustodian);
        assertFalse(w.held(other), "a released matter holds nothing");
        w.release(byCard);
        assertTrue(w.held(one), "while another open matter still covers it");
        w.exec("UPDATE matter_scopes SET tx_to = now() WHERE matter_id = '" + byVolume + "' AND tx_to IS NULL");
        assertFalse(w.held(one), "a closed scope holds nothing");
        assertFalse(w.held(later));
        assertEquals("23514", w.state("INSERT INTO matter_scopes (matter_id, kind, card_id, added_by) VALUES ('" + byCard + "', 'CARD', '" + one + "', 'legal')"),
                "a released matter takes no new scope");
        assertEquals("42501", w.state("UPDATE legal_matters SET state = 'OPEN', released_at = NULL, released_by = NULL, change_id = NULL WHERE matter_id = '"
                + byCard + "'"), "released once, for good");
        assertEquals("42501", w.state("DELETE FROM legal_matters WHERE matter_id = '" + byCard + "'"), "never deleted");
        assertEquals("23514", w.state("UPDATE legal_matters SET state = 'RELEASED', released_at = now(), released_by = 'legal2' WHERE code = 'M-VOL'"),
                "a release carries its approved change");
        assertEquals("23514", w.state("UPDATE legal_matters SET state = 'RELEASED', released_at = now(), released_by = 'legal2', change_id = '"
                + w.proposed("matter.release", "legal", null) + "' WHERE code = 'M-VOL'"), "an approved one, not a proposal");
    }

    /** B1: a custodian holds the Volumes they owned at any time since the scope was added; a change of owner, made at once, lifts nothing. */
    @Test
    void aChangeOfOwnerNeverLiftsACustodianHold() throws SQLException {
        UUID card = w.card(PROCEDURE, 21, null);
        String vol = w.node(PROCEDURE);
        w.exec("INSERT INTO volume_owners (node_id, principal_id, set_by, change_id) VALUES ('" + vol + "', 'curator', 'officer', gen_random_uuid())");
        String m = w.matter("M-OWNER", "CUSTODIAN", "principal_id", "curator");
        assertTrue(w.held(card), "a custodian holds the Volumes they own");
        w.exec("WITH old AS (UPDATE volume_owners SET tx_to = now() WHERE node_id = '" + vol + "' AND tx_to IS NULL RETURNING node_id) "
                + "INSERT INTO volume_owners (node_id, principal_id, set_by, change_id) SELECT node_id, 'analyst', 'officer', gen_random_uuid() FROM old");
        assertTrue(w.held(card), "a curator naming another owner does not lift the hold: only matter.release does");
        w.release(m);
        assertFalse(w.held(card));
    }

    /** §10 correctness: a hold placed at a Wing refuses key.shred, an approved disposition and an approved erasure; released, each succeeds. */
    @Test
    void aHoldAtAWingRefusesEveryDestructionUntilReleased() throws SQLException {
        EditionKey ka = keys.newEditionKey(LIMITS);
        UUID a = w.card(LIMITS, 1, ka.keyId()), b = w.card(LIMITS, 2, null), c = w.card(LIMITS, 3, null);
        String item = w.approvedItem(b, schedule, "decider", "approver");
        String erasure = w.approvedErasure(c, "privacy", "officer");
        String wing = w.matter("M-WING", "NODE", "node_id", w.node(RISK));

        var e = assertThrows(KeyException.class, () -> keys.destroy(ka.keyId(), "custodian", ShredApproval.of(w.db.ds, ka.keyId())));
        assertEquals(PgEditionKeys.LEGAL_HOLD, e.getMessage(), "key.shred");
        assertTrue(w.message(markItem(item, "custodian")).contains("refused: under legal hold"), "an approved disposition");
        assertTrue(w.message(markErased(erasure, c, "custodian")).contains("refused: under legal hold"), "an approved erasure");
        assertEquals("42501", w.state(markItem(item, "custodian")));

        w.release(wing);
        assertTrue(w.message(markItem(item, "custodian")).contains("only after its key"), "L5: never DESTROYED while the Edition is intact");
        assertEquals("42501", w.state(RecordsWorld.certificateSql(b)), "nor a certificate");
        w.shredded(b);
        w.shredded(c);
        w.exec(destroyItem(item, b, "custodian"));
        w.exec(destroyErased(erasure, c, "custodian"));
        keys.destroy(ka.keyId(), "custodian", ShredApproval.of(w.db.ds, ka.keyId()));
        assertEquals("DESTROYED", keys.state(ka.keyId()).orElseThrow());
        assertEquals(List.of("DESTROYED"), w.strings("SELECT state FROM disposition_items WHERE item_id = '" + item + "'"));
        assertEquals(List.of("DESTROYED"), w.strings("SELECT state FROM erasure_request_cards WHERE request_id = '" + erasure + "'"));
        assertEquals("42501", w.state("UPDATE disposition_items SET state = 'HELD' WHERE item_id = '" + item + "'"), "DESTROYED is final");
        assertEquals("P0001", w.state("UPDATE destruction_certificates SET body = body WHERE card_id = '" + b + "'"), "a certificate never changes");
    }

    /**
     * Leakage v11 ruling 3: the hold is closed in the schema as well. A SHREDDED event for a held card, and the destruction of a key any held card
     * is sealed with (named for an unheld card sharing it too), are refused whatever writes them; an unheld card's are not, and once the matter
     * is released both go through.
     */
    @Test
    void theSchemaRefusesAHeldCardsShredEventAndTheDestructionOfItsKey() throws SQLException {
        EditionKey k = keys.newEditionKey(LIMITS);
        UUID held = w.card(LIMITS, 31, k.keyId()), sharer = w.card(LIMITS, 32, k.keyId()), free = w.card(LIMITS, 33, null);
        String m = w.matter("M-FLOOR", "CARD", "card_id", held.toString());
        String destroy = "UPDATE edition_keys SET wrapped_key = NULL, state = 'DESTROYED', destroyed_at = now(), destroyed_by = 'custodian' WHERE key_id = '"
                + k.keyId() + "'";
        assertTrue(w.message(RecordsWorld.shreddedSql(held)).contains("refused: under legal hold"), "a SHREDDED event for a held card");
        assertEquals("42501", w.state(RecordsWorld.shreddedSql(held)));
        assertTrue(w.message(destroy).contains("refused: under legal hold"), "the destruction of a held card's key");
        assertEquals("42501", w.state(destroy));
        assertFalse(w.held(sharer), "the sharer is not held itself");
        w.inRollback(RecordsWorld.shreddedSql(free));
        w.inRollback(RecordsWorld.shreddedSql(sharer));
        w.release(m);
        w.inRollback(destroy, RecordsWorld.shreddedSql(held), RecordsWorld.shreddedSql(sharer));
    }

    /**
     * Ruling 3: a matter being opened waits for a destruction already past card_held, and a destruction waits for a matter being opened, then
     * sees it. Never a shredded Edition under an open matter that began before it.
     */
    @Test
    void aMatterBeingOpenedAndADestructionPastItsCheckWaitForEachOther() throws SQLException {
        UUID card = w.card(PROCEDURE, 7, null);
        try (Connection shred = w.db.ds.getConnection(); Statement s = shred.createStatement();
             Connection legal = w.db.ds.getConnection(); Statement l = legal.createStatement()) {
            shred.setAutoCommit(false);
            legal.setAutoCommit(false);
            assertEquals(List.of("f"), RecordsWorld.strings(shred, "SELECT card_held('" + card + "')"), "the destruction has judged: not held");
            String m = RecordsWorld.strings(legal, "INSERT INTO legal_matters (code, title_enc, key_enc, opened_by) VALUES ('M-RACE', '\\x01', '\\x02', 'legal') "
                    + "RETURNING matter_id").getFirst();
            l.execute("SET LOCAL lock_timeout = '300ms'");
            SQLException waited = assertThrows(SQLException.class, () -> l.execute("INSERT INTO matter_scopes (matter_id, kind, card_id, added_by) VALUES ('"
                    + m + "', 'CARD', '" + card + "', 'legal')"));
            assertEquals("55P03", waited.getSQLState(), "the matter waits for the destruction that already judged");
            legal.rollback();
            shred.commit();

            l.execute("INSERT INTO legal_matters (matter_id, code, title_enc, key_enc, opened_by) VALUES ('" + m + "', 'M-RACE', '\\x01', '\\x02', 'legal')");
            l.execute("INSERT INTO matter_scopes (matter_id, kind, card_id, added_by) VALUES ('" + m + "', 'CARD', '" + card + "', 'legal')");
            s.execute("SET LOCAL lock_timeout = '300ms'");
            SQLException blocked = assertThrows(SQLException.class, () -> s.execute("SELECT card_held('" + card + "')"));
            assertEquals("55P03", blocked.getSQLState(), "a destruction waits for a matter being opened");
            shred.rollback();
            legal.commit();
            assertEquals(List.of("t"), RecordsWorld.strings(shred, "SELECT card_held('" + card + "')"), "and then sees it");
            shred.rollback();
        }
    }

    /** Ruling 5, §10: destruction with one person in two of the three seats is refused, each pairing; an agent sits where its sponsor sits. */
    @Test
    void theThreeSeatsOfADestructionAreThreeDifferentPeople() throws SQLException {
        UUID d1 = w.card(PROCEDURE, 11, null), d2 = w.card(PROCEDURE, 12, null);
        w.shredded(d1);
        w.shredded(d2);
        String item = one("INSERT INTO disposition_items (card_id, schedule_id, schedule_version, due_on) VALUES ('" + d1 + "', '" + schedule + "', 1, current_date) "
                + "RETURNING item_id");
        String decide = "UPDATE disposition_items SET decision = 'DESTROY', decided_by = 'decider', decided_at = now() WHERE item_id = '" + item + "'";
        assertEquals("23514", w.state(decide, approve(item, "decider")), "the decider does not approve");
        assertEquals("23514", w.state(decide, approve(item, "deciderbot")), "nor does the decider's agent");
        w.exec(decide);
        w.exec(approve(item, "approver"));
        assertEquals("23514", w.state(destroyItem(item, d1, "decider")), "the decider does not destroy");
        assertEquals("23514", w.state(destroyItem(item, d1, "approver")), "the approver does not destroy");
        assertEquals("23514", w.state(destroyItem(item, d1, "deciderbot")), "nor an agent of the decider");
        assertEquals("42501", w.state("UPDATE disposition_items SET decided_by = 'custodian' WHERE item_id = '" + item + "'"), "a decision is written once");
        w.exec(destroyItem(item, d1, "custodian"));

        String r = one("INSERT INTO erasure_requests (basis, proposed_by) VALUES ('ORDER', 'privacy') RETURNING request_id");
        w.exec("INSERT INTO erasure_request_cards (request_id, card_id) VALUES ('" + r + "', '" + d2 + "')");
        assertEquals("23514", w.state(approveErasure(r, "privacy")), "the proposer does not approve");
        assertEquals("23514", w.state("UPDATE erasure_requests SET state = 'APPROVED', approved_by = 'officer', approved_at = now(), change_id = '"
                + w.changeDecidedBy("erasure.approve", "privacy", null, "legal") + "' WHERE request_id = '" + r + "'"), "the approver is the change's");
        w.exec(approveErasure(r, "officer"));
        assertEquals("23514", w.state(destroyErased(r, d2, "privacy")), "the proposer does not destroy");
        assertEquals("23514", w.state(destroyErased(r, d2, "officer")), "the approver does not destroy");
        w.exec(destroyErased(r, d2, "custodian"));
        assertEquals("42501", w.state("UPDATE erasure_request_cards SET destroyed_by = 'legal' WHERE request_id = '" + r + "'"), "destroyed once");
    }

    // ------------------------------------------------------------------------------------------------------------------------- helpers

    private static String one(String sql) throws SQLException {
        return w.one(sql);
    }

    /** {@code who} approves the change and the item; the change is proposed by legal, so only the item's seats can refuse it. */
    private static String approve(String item, String who) throws SQLException {
        return "UPDATE disposition_items SET state = 'APPROVED', approved_by = '" + who + "', approved_at = now(), change_id = '"
                + w.changeDecidedBy("disposition.approve", "legal", null, who) + "' WHERE item_id = '" + item + "'";
    }

    private static String approveErasure(String request, String who) throws SQLException {
        return "UPDATE erasure_requests SET state = 'APPROVED', approved_by = '" + who + "', approved_at = now(), change_id = '"
                + w.changeDecidedBy("erasure.approve", "legal", null, who) + "' WHERE request_id = '" + request + "'";
    }

    /** Marks an item DESTROYED with no certificate: what the trigger refuses before the constraints are read. */
    private static String markItem(String item, String who) {
        return "UPDATE disposition_items SET state = 'DESTROYED', destroyed_by = '" + who + "', destroyed_at = now() WHERE item_id = '" + item + "'";
    }

    private static String markErased(String request, UUID card, String who) {
        return "UPDATE erasure_request_cards SET state = 'DESTROYED', destroyed_by = '" + who + "', destroyed_at = now() WHERE request_id = '" + request
                + "' AND card_id = '" + card + "'";
    }

    /** Marks an item DESTROYED with a new certificate, in one statement. */
    private static String destroyItem(String item, UUID card, String who) {
        return "WITH cert AS (" + RecordsWorld.certificateSql(card) + ") UPDATE disposition_items SET state = 'DESTROYED', destroyed_by = '" + who
                + "', destroyed_at = now(), certificate_id = (SELECT certificate_id FROM cert) WHERE item_id = '" + item + "'";
    }

    private static String destroyErased(String request, UUID card, String who) {
        return "WITH cert AS (" + RecordsWorld.certificateSql(card) + ") UPDATE erasure_request_cards SET state = 'DESTROYED', destroyed_by = '" + who
                + "', destroyed_at = now(), certificate_id = (SELECT certificate_id FROM cert) WHERE request_id = '" + request + "' AND card_id = '" + card + "'";
    }
}
