// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The Hold Shelf's storage: holding an Edition closes its validate work without a step and quarantines it (readers stay on the Edition
 * before), and each resolution does everything it starts in one transaction, once.
 */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class PgHoldShelfTest {

    static final CallNumber VOLUME = CallNumber.parse("cn=Held Policy,ou=Credit,ou=Risk,o=Bank");
    static final CallNumber OTHER = CallNumber.parse("cn=Elsewhere,ou=Desk,ou=Ops,o=Bank");
    static final String SHA = "ab".repeat(32);
    static TestDatabase db;
    static PgDock dock;
    static PgEditions editions;
    static PgHoldShelf shelf;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(CallNumber.parse("ou=Risk,o=Bank"), NodeType.WING, "Risk");
        dir.add(VOLUME.parent(), NodeType.STACK, "Credit");
        dir.add(VOLUME, NodeType.VOLUME, "Held Policy");
        dir.add(OTHER.parent().parent(), NodeType.WING, "Ops");
        dir.add(OTHER.parent(), NodeType.STACK, "Desk");
        dir.add(OTHER, NodeType.VOLUME, "Elsewhere");
        sql("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        dock = new PgDock(db.ds);
        editions = new PgEditions(db.ds);
        shelf = new PgHoldShelf(db.ds);
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    /** An Edition whose saga waits at validate: {acquisition, card}. */
    static UUID[] acquisition(CallNumber volume) {
        UUID acq = UUID.randomUUID();
        var v = editions.volume(volume).orElseThrow();
        var card = editions.commit(v, n -> new PgEditions.NewCard(UUID.randomUUID(), volume + "@" + n, null, null, "a".repeat(64), new byte[] {0},
                "sk-test", "{}", "NONE", null, "delta", "library-x/suci_editions@" + n, "INTERNAL", "urn:g:" + UUID.randomUUID(), "{}"), (c, n) -> {
                    Map<String, String> done = new LinkedHashMap<>();
                    done.put("authorize", "{}");
                    done.put("commit", "{}");
                    PgDock.start(c, acq, n.cardId(), v.nodeId(), "wes", "n0", done, "validate");
                });
        return new UUID[] {acq, card.cardId()};
    }

    static PgDock.Work claim(UUID card) {
        for (int i = 0; i < 200; i++) {
            PgDock.Work w = dock.claim("n0", Duration.ofMinutes(5)).orElseThrow();
            if (w.payloadJson().contains(card.toString())) {
                return w;
            }
        }
        throw new AssertionError("no work for " + card);
    }

    /** An Edition held by the validate step: {acquisition, card, hold}. */
    static UUID[] held(CallNumber volume) {
        UUID[] a = acquisition(volume);
        UUID hold = dock.hold(claim(a[1]), "n0", a[0], a[1], new PgDock.Hold("SHACL", "[{\"ontologyIri\":\"urn:o\",\"versionIri\":\"urn:o/1\"}]",
                "report quoting the content", SHA, 2)).orElseThrow();
        return new UUID[] {a[0], a[1], hold};
    }

    static void sql(String update) throws SQLException {
        try (var c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(update);
        }
    }

    static String one(String query) throws SQLException {
        try (var c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(query)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    static String readerSees(CallNumber volume) throws SQLException {
        return one("SELECT reader_edition(node_id, now() + interval '1 second', now() + interval '1 second')::text FROM library_nodes WHERE call_number = '"
                + volume + "'");
    }

    static void publish(UUID card) throws SQLException {
        try (var c = db.ds.getConnection()) {
            PgDock.published(c, card, "wes", "{}");
        }
    }

    @Test
    void aHeldEditionIsQuarantinedAndReadersStayOnTheOneBefore() throws Exception {
        UUID[] first = acquisition(VOLUME);
        publish(first[1]);
        assertEquals(first[1].toString(), readerSees(VOLUME));
        UUID[] h = held(VOLUME);
        assertEquals("HELD", dock.acquisition(h[0]).orElseThrow().state());
        assertEquals("QUARANTINED", one("SELECT string_agg(kind, ',') FROM edition_events WHERE card_id = '" + h[1] + "'"));
        assertNull(one("SELECT step FROM saga_steps WHERE card_id = '" + h[1] + "' AND step = 'validate'"), "held: no step row");
        assertEquals("DONE", one("SELECT state FROM work_queue WHERE payload->>'card' = '" + h[1] + "'"), "the work is closed");
        assertEquals("0", one("SELECT count(*) FROM work_queue WHERE payload->>'card' = '" + h[1] + "' AND state <> 'DONE'"), "nothing further queued");
        assertEquals(first[1].toString(), readerSees(VOLUME), "readers stay on @N-1");

        PgHoldShelf.Hold got = shelf.get(h[2]).orElseThrow();
        assertEquals("report quoting the content", got.reportTtl());
        assertEquals("wes", got.acquiredBy());
        assertTrue(got.open());
        assertTrue(shelf.open(CallNumber.parse("o=Bank")).stream().anyMatch(x -> x.holdId().equals(h[2])));
        assertFalse(shelf.open(OTHER.parent()).stream().anyMatch(x -> x.holdId().equals(h[2])), "scoped to the subtree");
        // one open hold per card: holding it again (a retry) finds the same one
        sql("INSERT INTO work_queue (kind, partition_key, payload) VALUES ('dock.step', '" + h[1] + "', '{\"acquisition\":\"" + h[0] + "\",\"card\":\""
                + h[1] + "\",\"step\":\"validate\"}')");
        assertEquals(Optional.of(h[2]), dock.hold(claim(h[1]), "n0", h[0], h[1], new PgDock.Hold("SHACL", "[]", "x", SHA, 1)));
    }

    @Test
    void releaseQueuesTheGraphAndThePublishStepEndsTheQuarantineStrictlyLaterOnlyOnce() throws Exception {
        UUID[] first = acquisition(VOLUME);
        publish(first[1]);
        UUID[] h = held(VOLUME);
        assertTrue(shelf.released(h[2], "cora", "reviewed: the owner is named in the body"));
        assertFalse(shelf.released(h[2], "cora", "again and again"), "resolved once");
        assertFalse(shelf.withdrawn(h[2], "cora", "too late for that"));
        // the release is recorded, but the Edition has no graph yet: readers stay on the one before until the publish step
        assertNull(one("SELECT kind FROM edition_events WHERE card_id = '" + h[1] + "' AND kind = 'RELEASED'"), "not readable before its graph");
        assertEquals(first[1].toString(), readerSees(VOLUME), "released, not yet published: readers stay on @N-1");
        assertEquals(PgDock.Publication.RELEASE, dock.publication(h[1]), "the publish step ends the quarantine");
        assertEquals("cora", dock.releasedFromHold(h[1]).orElseThrow()[1], "and credits the curator");
        try (var c = db.ds.getConnection()) {
            PgDock.released(c, h[1], "cora", "{}");                     // what the publish step writes, once the graph is written
        }
        assertEquals("t", one("SELECT (SELECT at FROM edition_events WHERE card_id = '" + h[1] + "' AND kind = 'RELEASED') > "
                + "(SELECT at FROM edition_events WHERE card_id = '" + h[1] + "' AND kind = 'QUARANTINED')"));
        assertEquals(h[1].toString(), readerSees(VOLUME), "published: readers see it");
        PgHoldShelf.Hold got = shelf.get(h[2]).orElseThrow();
        assertEquals("RELEASED", got.resolution());
        assertEquals("cora", got.resolvedBy());
        assertEquals("reviewed: the owner is named in the body", got.note());
        assertEquals("RUNNING", dock.acquisition(h[0]).orElseThrow().state());
        assertTrue(dock.stepDetail(h[1], "validate").orElseThrow().contains("\"conforms\": false"), "released as it is");
        assertEquals("graph", one("SELECT payload->>'step' FROM work_queue WHERE payload->>'card' = '" + h[1] + "' AND state = 'READY'"));
        assertEquals(PgDock.Publication.NONE, dock.publication(h[1]), "a retried publish step writes nothing more");
        assertFalse(shelf.open(CallNumber.parse("o=Bank")).stream().anyMatch(x -> x.holdId().equals(h[2])), "resolved: off the open list");
        // the row is evidence: the resolution and the note are written once
        assertThrows(SQLException.class, () -> sql("UPDATE hold_shelf SET note = 'changed' WHERE hold_id = '" + h[2] + "'"));
        assertThrows(SQLException.class, () -> sql("DELETE FROM hold_shelf WHERE hold_id = '" + h[2] + "'"));
    }

    @Test
    void theNoteIsWrittenOnlyByTheUpdateThatResolves() throws Exception {
        UUID[] h = held(VOLUME);
        assertThrows(SQLException.class, () -> sql("UPDATE hold_shelf SET note = 'early words' WHERE hold_id = '" + h[2] + "'"), "not before");
        UUID other = acquisition(VOLUME)[1];
        SQLException e = assertThrows(SQLException.class, () -> sql("INSERT INTO hold_shelf (card_id, reason, report_sha256, note) VALUES ('" + other
                + "', 'SHACL', '" + SHA + "', 'a note on an open hold')"), "not on an open hold");
        assertEquals("23514", e.getSQLState(), "refused by the check, not by anything else");
        assertTrue(shelf.withdrawn(h[2], "cora", "the wrong document was uploaded"));
        assertThrows(SQLException.class, () -> sql("UPDATE hold_shelf SET note = 'changed my mind' WHERE hold_id = '" + h[2] + "'"), "not after");
        assertEquals("the wrong document was uploaded", shelf.get(h[2]).orElseThrow().note());
    }

    @Test
    void revalidatedGoesOnToTheGraphAndThePublishStepEndsTheQuarantine() throws Exception {
        UUID[] h = held(VOLUME);
        assertTrue(shelf.revalidated(h[2], "cora", "{\"conforms\":true,\"ontologies\":[]}"));
        assertEquals("REVALIDATED", shelf.get(h[2]).orElseThrow().resolution());
        assertEquals("RUNNING", dock.acquisition(h[0]).orElseThrow().state());
        assertNull(one("SELECT kind FROM edition_events WHERE card_id = '" + h[1] + "' AND kind = 'RELEASED'"), "not readable before its graph");
        assertEquals(PgDock.Publication.RELEASE, dock.publication(h[1]));
        try (var c = db.ds.getConnection()) {
            PgDock.released(c, h[1], "wes", "{}");
        }
        assertEquals(h[1].toString(), readerSees(VOLUME));
        assertEquals(PgDock.Publication.NONE, dock.publication(h[1]));
    }

    @Test
    void withdrawnIsNeverShown() throws Exception {
        UUID[] first = acquisition(OTHER);
        publish(first[1]);
        UUID[] h = held(OTHER);
        assertTrue(shelf.withdrawn(h[2], "cora", "the wrong document was uploaded"));
        assertEquals("FAILED", dock.acquisition(h[0]).orElseThrow().state());
        assertEquals(first[1].toString(), readerSees(OTHER));
        assertEquals("0", one("SELECT count(*) FROM work_queue WHERE payload->>'card' = '" + h[1] + "' AND state = 'READY'"));
    }

    @Test
    void shreddingEmptiesTheReportAndKeepsItsHash() throws Exception {
        UUID[] h = held(VOLUME);
        // the report is emptied only because the Edition was shredded: never to hide it
        assertThrows(SQLException.class, () -> sql("UPDATE hold_shelf SET report_ttl = NULL WHERE hold_id = '" + h[2] + "'"));
        try (var c = db.ds.getConnection()) {
            assertThrows(SQLException.class, () -> PgHoldShelf.emptyReports(c, List.of(h[1])));
        }
        assertEquals("report quoting the content", shelf.get(h[2]).orElseThrow().reportTtl());
        sql("INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + h[1] + "', 'SHREDDED', 'key-custodian')");
        try (var c = db.ds.getConnection()) {
            assertEquals(1, PgHoldShelf.emptyReports(c, List.of(h[1])));
        }
        PgHoldShelf.Hold got = shelf.get(h[2]).orElseThrow();
        assertNull(got.reportTtl());
        assertEquals(SHA, got.reportSha256());
        assertThrows(SQLException.class, () -> sql("UPDATE hold_shelf SET report_ttl = 'back' WHERE hold_id = '" + h[2] + "'"), "never refilled");
    }

    @Test
    void anEditionThatPassedIsNeverHeld() throws Exception {
        UUID[] a = acquisition(VOLUME);
        sql("INSERT INTO saga_steps (card_id, step, node_id) VALUES ('" + a[1] + "', 'validate', 'n0')");
        assertEquals(Optional.empty(), dock.hold(claim(a[1]), "n0", a[0], a[1], new PgDock.Hold("SHACL", "[]", "x", SHA, 1)));
        assertEquals("0", one("SELECT count(*) FROM hold_shelf WHERE card_id = '" + a[1] + "'"));
    }
}
