// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.Seats;
import com.ash.suci.records.certificates.Certificate;
import com.ash.suci.records.certificates.PgCertificates;
import com.ash.suci.records.disposition.Decision;
import com.ash.suci.records.disposition.PgDisposition;
import com.ash.suci.records.holds.MatterScope;
import com.ash.suci.records.holds.MatterState;
import com.ash.suci.records.holds.PgMatters;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Holds, retention, disposition and certificates through their stores (S17 §3 to §5, rulings 3 and 5): the sweep proposes and never destroys;
 * destruction takes three different people, every pairing refused; a hold judged in the destroying transaction refuses disposition, erasure
 * and a bare key.shred alike, until a second person releases the matter; the certificate is signed and says nothing of the content; and a
 * caller without the right hears the 404 of a missing matter or item.
 */
class LifecycleTest {

    static LifecycleWorld w;

    @BeforeAll
    static void build() throws SQLException {
        w = LifecycleWorld.create();
        w.scheduleAt(LifecycleWorld.MARKET, "RS-7Y", "P7Y", "SUPERSEDED");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (w != null) {
            w.close();
        }
    }

    /** Two Editions of a new Volume: the first superseded eight years ago (due under seven years), the second current. The first's card. */
    static UUID[] superseded(String volume) throws SQLException {
        CallNumber v = w.volume(volume);
        UUID old = w.edition(v, 1, 10), current = w.edition(v, 2, 8);
        return new UUID[] {old, current};
    }

    /** An item decided DESTROY by cora and approved by cole: APPROVED. */
    static UUID approved(UUID card) throws SQLException {
        w.sweep.sweep(w.lease());
        UUID item = w.itemOf(card);
        assertNotNull(item, "the sweep proposed it");
        w.disposition.decide(item, Decision.DESTROY, null, "Past its period and no longer needed.", "cora");
        w.changes.approve(w.disposition.proposeApproval(item, "The decision is sound.", "cora"), "cole", null, null);
        assertEquals("APPROVED", w.stateOf(item));
        return item;
    }

    @Test
    void theSweepProposesOnTheDueDayAndNeverDestroys() throws SQLException {
        UUID[] e = superseded("Sweep Policy");
        long token = w.lease();
        assertTrue(w.sweep.sweep(token) >= 1);
        UUID item = w.itemOf(e[0]);
        assertNotNull(item);
        assertEquals("DUE", w.stateOf(item));
        assertNull(w.itemOf(e[1]), "the current Edition is not superseded, so not due");
        assertEquals("ACTIVE", w.keys.state(w.keyOf(e[0])).orElseThrow(), "the sweep destroys nothing");
        assertEquals(0, w.count("SELECT count(*) FROM edition_events WHERE card_id = '" + e[0] + "' AND kind = 'SHREDDED'"));
        assertEquals(1, w.count("SELECT count(*) FROM tasks WHERE kind = '" + RecordsVocabulary.TASK_DISPOSITION_REVIEW + "' AND subject_id = '" + item
                + "' AND state = 'OPEN'"), "a review task for whoever curates there");
        assertEquals(0, w.sweep.sweep(token), "a second pass makes nothing new");

        UUID[] later = superseded("Stale Policy");
        w.lease();
        assertEquals(0, w.sweep.sweep(token), "a stale fencing token writes nothing");
        assertNull(w.itemOf(later[0]));
    }

    @Test
    void destructionTakesThreeDifferentPeopleAndLeavesASignedCertificate() throws SQLException {
        UUID[] e = superseded("Three Seats Policy");
        w.sweep.sweep(w.lease());
        UUID item = w.itemOf(e[0]);
        assertEquals(PgDisposition.NO_ITEM, assertThrows(RecordsException.class,
                () -> w.disposition.decide(item, Decision.DESTROY, null, "No.", "desk")).getMessage(), "a reader hears the 404 of a missing item");
        w.disposition.decide(item, Decision.DESTROY, null, "Past its period and no longer needed.", "cora");
        UUID own = w.disposition.proposeApproval(item, "Mine to approve.", "cora");
        assertThrows(PgAdminChanges.Refusal.class, () -> w.changes.approve(own, "cora", null, null), "the decider never approves (four eyes on the change)");
        w.changes.reject(own, "cole", "The decider cannot approve their own decision.", null);
        assertEquals(PgDisposition.DECIDER_FILES, assertThrows(RecordsException.class,
                () -> w.disposition.proposeApproval(item, "Cole files it.", "cole")).getMessage(), "L2r: only the decider files the approval");
        assertEquals("DUE", w.stateOf(item));
        w.changes.approve(w.disposition.proposeApproval(item, "The decision is sound.", "cora"), "cole", null, null);
        assertEquals("APPROVED", w.stateOf(item));

        for (String seat : List.of("cora", "cole")) {
            RecordsException r = assertThrows(RecordsException.class, () -> w.disposition.destroy(item, seat));
            assertEquals(Seats.THREE_PEOPLE, r.getMessage(), seat + " already sits in a seat");
        }
        assertEquals(PgDisposition.NO_ITEM, assertThrows(RecordsException.class, () -> w.disposition.destroy(item, "desk")).getMessage());
        assertEquals("ACTIVE", w.keys.state(w.keyOf(e[0])).orElseThrow());

        UUID certificate = w.disposition.destroy(item, "kim");
        assertEquals("DESTROYED", w.stateOf(item));
        assertEquals("DESTROYED", w.keys.state(w.keyOf(e[0])).orElseThrow());
        Certificate c = w.certificates.read(certificate, "cora").orElseThrow();
        assertEquals("SCHEDULE", c.basis());
        assertEquals("RS-7Y", c.detail().get("code"));
        assertEquals(List.of("cora", "cole", "kim"), List.of(c.decidedBy(), c.approvedBy(), c.destroyedBy()));
        assertEquals(1, c.edition());
        PgCertificates.Signed s = w.certificates.signed(certificate, "cole").orElseThrow();
        assertTrue(PgCertificates.check(s.body(), s.signature(), s.mlDsaPublic(), s.ed25519Public()), "it verifies offline");
        byte[] forged = new String(s.body(), StandardCharsets.UTF_8).replace("\"kim\"", "\"kai\"").getBytes(StandardCharsets.UTF_8);
        assertFalse(PgCertificates.check(forged, s.signature(), s.mlDsaPublic(), s.ed25519Public()));
        String body = new String(s.body(), StandardCharsets.UTF_8);
        assertFalse(body.contains("title") || body.contains("sha256") || body.contains("Past its period"), "no title, hash or reason");
        assertTrue(w.certificates.read(certificate, "desk").isEmpty(), "a reader sees no certificate at all");
        assertThrows(RecordsException.class, () -> w.disposition.destroy(item, "kai"), "destroyed once");
    }

    @Test
    void aHoldRefusesDispositionErasureAndKeyShredInTheDestroyingTransactionUntilReleased() throws SQLException {
        UUID[] e = superseded("Held Policy");
        UUID item = approved(e[0]);
        CallNumber volume = CallNumber.parse("cn=Held Policy," + LifecycleWorld.MARKET);
        UUID matter = w.matters.open("M-HELD", "Smith v Bank", List.of(new MatterScope.Volume(volume)), List.of(), "cora");
        assertEquals(2, w.count("SELECT count(*) FROM edition_events WHERE kind = 'HELD' AND card_id IN ('" + e[0] + "','" + e[1] + "')"),
                "curators hear HELD");

        RecordsException held = assertThrows(RecordsException.class, () -> w.disposition.destroy(item, "kim"));
        assertTrue(held.getMessage().startsWith("Refused: under legal hold"), held.getMessage());
        assertEquals("HELD", w.stateOf(item), "the item follows the matter");
        assertEquals("ACTIVE", w.keys.state(w.keyOf(e[0])).orElseThrow());

        String current = w.keyOf(e[1]);
        KeyException erase = assertThrows(KeyException.class, () -> w.keys.destroy(current, "kim", w.approvedErasure(e[1])));
        assertEquals(PgEditionKeys.LEGAL_HOLD, erase.getMessage(), "an approved erasure");
        KeyException shred = assertThrows(KeyException.class, () -> w.keys.destroy(current, "kim", w.approvedShred(current)));
        assertEquals(PgEditionKeys.LEGAL_HOLD, shred.getMessage(), "a bare key.shred");
        assertEquals("ACTIVE", w.keys.state(current).orElseThrow());

        assertTrue(w.matters.matter(matter, "desk").isEmpty(), "a reader sees no matter");
        assertTrue(w.matters.matters("desk").isEmpty());
        assertEquals(PgMatters.NO_MATTER, assertThrows(RecordsException.class, () -> w.matters.title(matter, "desk")).getMessage());
        assertEquals(PgMatters.NO_MATTER, assertThrows(RecordsException.class, () -> w.matters.title(UUID.randomUUID(), "cora")).getMessage(),
                "word for word as a missing one");
        assertEquals(PgMatters.NO_MATTER, assertThrows(RecordsException.class,
                () -> w.matters.addScope(matter, new MatterScope.Card(e[0]), "desk")).getMessage());
        assertEquals("Smith v Bank", w.matters.title(matter, "cora"));

        UUID release = w.matters.proposeRelease(matter, "The case settled.", "cora");
        assertThrows(PgAdminChanges.Refusal.class, () -> w.changes.approve(release, "cora", null, null), "released by a second person");
        w.changes.approve(release, "cole", null, null);
        assertEquals(MatterState.RELEASED, w.matters.matter(matter, "cora").orElseThrow().state());
        assertEquals(2, w.count("SELECT count(*) FROM edition_events WHERE kind = 'UNHELD' AND card_id IN ('" + e[0] + "','" + e[1] + "')"));

        w.sweep.sweep(w.lease());
        assertEquals("APPROVED", w.stateOf(item), "released, the approval stands again");
        assertNotNull(w.disposition.destroy(item, "kim"));
        assertEquals("DESTROYED", w.keys.state(w.keyOf(e[0])).orElseThrow());
        w.keys.destroy(current, "kai", w.approvedShred(current));
        assertEquals("DESTROYED", w.keys.state(current).orElseThrow());
    }

    @Test
    void aKeepWaitsForItsDayAndANewItem() throws SQLException {
        UUID[] e = superseded("Kept Policy");
        w.sweep.sweep(w.lease());
        UUID item = w.itemOf(e[0]);
        assertThrows(RecordsException.class, () -> w.disposition.decide(item, Decision.KEEP, LocalDate.now().minusDays(1), "Keep it.", "cora"),
                "a KEEP takes a later day");
        w.disposition.decide(item, Decision.KEEP, LocalDate.now().plusYears(1), "The desk still uses it.", "cora");
        w.changes.approve(w.disposition.proposeApproval(item, "Keep it a year.", "cora"), "cole", null, null);
        assertEquals("KEPT", w.stateOf(item));
        w.sweep.sweep(w.lease());
        assertEquals(item, w.itemOf(e[0]), "nothing new before its keep-until day");
        assertEquals("ACTIVE", w.keys.state(w.keyOf(e[0])).orElseThrow());
    }

    /** B4: a matter opened after a destruction says in its own audit line that Editions it covers were already gone (how many, never which). */
    @Test
    void aMatterOpenedAfterAShredSaysSo() throws SQLException {
        CallNumber volume = w.volume("Gone Policy");
        UUID gone = w.edition(volume, 1, 3);
        String key = w.keyOf(gone);
        w.keys.destroy(key, "kim", w.approvedShred(key));
        UUID matter = w.matters.open("M-LATE", "Late v Bank", List.of(new MatterScope.Volume(volume)), List.of(), "cora");
        assertEquals(List.of("already-destroyed|1"), w.strings("SELECT (detail ->> 'kind') || '|' || (detail ->> 'destroyed') FROM audit_log WHERE action = '"
                + RecordsVocabulary.AUDIT_MATTER_OPEN + "' AND target = '" + matter + "' AND outcome = 'ALLOWED'"));
        UUID quiet = w.matters.open("M-QUIET", "Quiet v Bank", List.of(new MatterScope.Volume(LifecycleWorld.PROCEDURE)), List.of(), "cora");
        assertEquals(List.of("-"), w.strings("SELECT coalesce(detail ->> 'kind', '-') FROM audit_log WHERE action = '" + RecordsVocabulary.AUDIT_MATTER_OPEN
                + "' AND target = '" + quiet + "'"), "nothing to say when nothing was gone");
        w.changes.approve(w.matters.proposeRelease(quiet, "Opened only for the test.", "cora"), "cole", null, null);
        w.changes.approve(w.matters.proposeRelease(matter, "Opened only for the test.", "cora"), "cole", null, null);
    }

    /** B3: a hold stops the Librarian's expiry of an answer that used a held Edition; released, it expires. */
    @Test
    void aHoldStopsTheLibrariansExpiry() throws SQLException {
        CallNumber volume = w.volume("Asked Policy");
        UUID card = w.edition(volume, 1, 2);
        String shelf = w.one("INSERT INTO shelves (shelf_id, kind, home_node_id, owner, created_by) SELECT gen_random_uuid(), 'SHELF', node_id, 'desk', 'desk' "
                + "FROM library_nodes WHERE call_number = '" + LifecycleWorld.MARKET + "' RETURNING shelf_id");
        String answer = w.one("INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, question_mac, "
                + "question_key_id, question_enc, key_enc, search_request, result, at) VALUES (gen_random_uuid(), 'old-question', 'desk', '" + shelf + "', 1, "
                + "now() - interval '300 days', now() - interval '300 days', repeat('a', 64), 'r/librarian-question/1', '\\x01', '\\x02', '{}', 'NO_SUPPORT', "
                + "now() - interval '300 days') RETURNING answer_id");
        w.exec("INSERT INTO librarian_answer_passages (answer_id, rank, card_id, ordinal, chunk_sha256, used) VALUES ('" + answer + "', 1, '" + card
                + "', 0, repeat('b', 64), true)");
        UUID matter = w.matters.open("M-ASKED", "Asked v Bank", List.of(new MatterScope.Volume(volume)), List.of(), "cora");
        w.one("SELECT librarian_expire(now() - interval '200 days', 1000)");
        assertNull(w.one("SELECT purged FROM librarian_answers WHERE answer_id = '" + answer + "'"), "held: the sealed text stays");
        w.changes.approve(w.matters.proposeRelease(matter, "The case settled.", "cora"), "cole", null, null);
        w.one("SELECT librarian_expire(now() - interval '200 days', 1000)");
        assertEquals("EXPIRED", w.one("SELECT purged FROM librarian_answers WHERE answer_id = '" + answer + "'"), "released: it expires");
    }

    /** B5: moving a Volume out from under a held node is refused while the matter is open, and takes the hold lock; released, it moves. */
    @Test
    void aVolumeCannotBeMovedOutOfAHeldNode() throws SQLException {
        CallNumber desk = CallNumber.parse("ou=Desk A,ou=Risk,o=Bank"), volume = CallNumber.parse("cn=Move Policy," + desk);
        com.ash.suci.persistence.PgDirectory dir = new com.ash.suci.persistence.PgDirectory(w.ds);
        dir.add(desk, com.ash.suci.core.directory.NodeType.STACK, "Desk A");
        dir.add(volume, com.ash.suci.core.directory.NodeType.VOLUME, "Move Policy");
        UUID matter = w.matters.open("M-MOVE", "Move v Bank", List.of(new MatterScope.Node(desk)), List.of(), "cora");
        CallNumber away = CallNumber.parse("cn=Move Policy,ou=Credit,ou=Risk,o=Bank");
        com.ash.suci.persistence.PgStacks stacks = new com.ash.suci.persistence.PgStacks(w.ds);
        RuntimeException refused = assertThrows(RuntimeException.class, () -> stacks.move(volume, away, "cora"));
        assertTrue(String.valueOf(refused.getMessage()).toLowerCase(java.util.Locale.ROOT).contains("legal hold")
                || (refused.getCause() != null && String.valueOf(refused.getCause().getMessage()).contains("legal hold")), String.valueOf(refused.getMessage()));
        assertEquals(1, w.count("SELECT count(*) FROM library_nodes WHERE call_number = '" + volume + "'"), "it stays under the held node");
        w.changes.approve(w.matters.proposeRelease(matter, "The case settled.", "cora"), "cole", null, null);
        stacks.move(volume, away, "cora");
        assertEquals(1, w.count("SELECT count(*) FROM library_nodes WHERE call_number = '" + away + "'"));
    }
}
