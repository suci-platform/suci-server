// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** The Dock's queue and outbox: claims, take-over after a stopped node, finishing once. */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class PgDockTest {

    static final CallNumber VOLUME = CallNumber.parse("cn=Queue Test,ou=Credit,ou=Risk,o=Bank");
    static TestDatabase db;
    static PgDock dock;
    static PgEditions editions;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(CallNumber.parse("ou=Risk,o=Bank"), NodeType.WING, "Risk");
        dir.add(VOLUME.parent(), NodeType.STACK, "Credit");
        dir.add(VOLUME, NodeType.VOLUME, "Queue Test");
        try (var c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        }
        dock = new PgDock(db.ds);
        editions = new PgEditions(db.ds);
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    /** An acquisition with authorize and commit done and its extract step queued, as the Dock starts one. */
    static UUID[] acquisition() {
        UUID acq = UUID.randomUUID();
        var v = editions.volume(VOLUME).orElseThrow();
        var card = editions.commit(v, n -> new PgEditions.NewCard(UUID.randomUUID(), VOLUME + "@" + n, null, null, "a".repeat(64), new byte[] {0},
                "sk-test", "{}", "NONE", null, "delta", "library-x/suci_editions@" + n, "INTERNAL", "urn:g:" + n, "{}"), (c, n) -> {
                    Map<String, String> done = new LinkedHashMap<>();
                    done.put("authorize", "{}");
                    done.put("commit", "{}");
                    PgDock.start(c, acq, n.cardId(), v.nodeId(), "wes", "n0", done, "extract");
                });
        return new UUID[] {acq, card.cardId()};
    }

    static void sql(String update) throws SQLException {
        try (var c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(update);
        }
    }

    @Test
    void aDeadNodesClaimIsTakenBackAtOnceNotAfterItsLease() throws Exception {
        PgDock clustered = new PgDock(db.ds, Duration.ofSeconds(6));
        sql("INSERT INTO cluster_members (node_id, address, version, ready) VALUES ('k1', 'http://k1', 'dev', TRUE) ON CONFLICT (node_id) DO UPDATE "
                + "SET heartbeat_at = now(), started_at = now() - interval '1 hour'");
        UUID[] a = acquisition();
        while (true) {                                                  // other tests may have left work: take ours
            var w = clustered.claim("k1", Duration.ofMinutes(10)).orElseThrow();
            if (w.payloadJson().contains(a[0].toString())) {
                break;
            }
            sql("UPDATE work_queue SET state = 'DONE' WHERE work_id = " + w.id());
        }
        assertTrue(clustered.claim("k2", Duration.ofMinutes(10)).isEmpty(), "k1 is alive: its claim stands for its whole lease");
        sql("UPDATE cluster_members SET heartbeat_at = now() - interval '1 minute' WHERE node_id = 'k1'");          // k1 dies
        var taken = clustered.claim("k2", Duration.ofMinutes(10)).orElseThrow();
        assertTrue(taken.payloadJson().contains(a[0].toString()), "taken back within the heartbeat window, not after ten minutes");

        sql("INSERT INTO cluster_members (node_id, address, version, ready) VALUES ('k2', 'http://k2', 'dev', TRUE) ON CONFLICT (node_id) DO UPDATE "
                + "SET heartbeat_at = now()");
        sql("UPDATE cluster_members SET started_at = now() + interval '1 second' WHERE node_id = 'k2'");             // k2 restarts
        assertTrue(clustered.claim("k3", Duration.ofMinutes(10)).isPresent(), "a claim made before its node restarted died with the old process");
    }

    @Test
    void aClaimLeftByAStoppedNodeIsTakenOverAndOnlyTheNewOwnerFinishes() throws Exception {
        UUID[] a = acquisition();
        var first = dock.claim("n1", Duration.ofSeconds(60)).orElseThrow();
        assertTrue(dock.claim("n2", Duration.ofSeconds(60)).isEmpty(), "claimed work is not handed out twice");
        // n1 stops and its claim runs out: expired here, not slept for, so a slow machine cannot let it lapse before the check above
        try (var c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.executeUpdate("UPDATE work_queue SET claim_expires = now() - interval '1 second' WHERE work_id = " + first.id());
        }
        var again = dock.claim("n2", Duration.ofSeconds(60)).orElseThrow();
        assertEquals(first.id(), again.id());
        assertEquals(2, again.attempts());
        assertThrows(PgDock.LostClaim.class, () -> dock.finish(first, "n1", a[0], a[1], "extract", "{}", c -> {
        }, "publish"), "the stopped node cannot finish what n2 now owns");
        assertTrue(dock.finish(again, "n2", a[0], a[1], "extract", "{\"by\":\"n2\"}", c -> {
        }, "publish"));
        var publish = dock.claim("n3", Duration.ofSeconds(60)).orElseThrow();
        assertTrue(publish.payloadJson().contains("\"publish\""));
        assertTrue(dock.finish(publish, "n3", a[0], a[1], "publish", "{}", c -> {
        }, null));
        var done = dock.acquisition(a[0]).orElseThrow();
        assertEquals("DONE", done.state());
        assertEquals(List.of("authorize", "commit", "extract", "publish"), List.copyOf(done.steps().keySet()));
        assertEquals("n2", done.steps().get("extract").node());
        var events = dock.events(a[0], 0, 100);
        assertTrue(events.getLast().bodyJson().contains("DONE"));
        assertEquals(events.size() - 1, dock.events(a[0], events.getFirst().id(), 100).size(), "events resume after an id");
    }

    @Test
    void aStepFinishedTwiceIsRecordedOnce() {
        UUID[] a = acquisition();
        var w = dock.claim("n1", Duration.ofSeconds(60)).orElseThrow();
        assertTrue(dock.finish(w, "n1", a[0], a[1], "extract", "{}", c -> PgDock.writeExtractions(c, a[1], 1,
                List.of(new PgDock.Extraction(1, 0, "TERM", "suci:CET1Capital", "\"CET1\"", "char=0,4"))), "publish"));
        // the same step comes back (a retry after a crash just before the work row was closed): nothing is done twice
        try (var c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO work_queue (kind, payload, state, claimed_by, claim_expires) VALUES ('other.kind', '{}', 'CLAIMED', 'n1', now() + interval '1 minute')");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        long id;
        try (var c = db.ds.getConnection(); Statement st = c.createStatement(); var rs = st.executeQuery("SELECT max(work_id) FROM work_queue WHERE kind = 'other.kind'")) {
            rs.next();
            id = rs.getLong(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        assertFalse(dock.finish(new PgDock.Work(id, "{}", 1), "n1", a[0], a[1], "extract", "{}", c -> {
            throw new AssertionError("results are not written twice");
        }, "publish"));
        assertEquals(1, dock.extractions(a[1]).size());
    }

    @Test
    void aFailingStepIsRetriedThenFailsTheAcquisition() {
        UUID[] a = acquisition();
        var w = dock.claim("n1", Duration.ofSeconds(60)).orElseThrow();
        dock.failed(w, "n1", a[0], "extract", "the lake was not reachable", true, Duration.ZERO);
        var w2 = dock.claim("n1", Duration.ofSeconds(60)).orElseThrow();
        assertEquals(w.id(), w2.id());
        dock.failed(w2, "n1", a[0], "extract", "the Edition fails its checks", false, Duration.ZERO);
        var acq = dock.acquisition(a[0]).orElseThrow();
        assertEquals("FAILED", acq.state());
        assertTrue(acq.error().contains("fails its checks"));
        assertTrue(dock.events(a[0], 0, 100).stream().anyMatch(e -> e.bodyJson().contains("RETRY")));
    }
}
