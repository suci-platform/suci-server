// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import static com.ash.suci.shelves.ShelfWorld.A;
import static com.ash.suci.shelves.ShelfWorld.B;
import static com.ash.suci.shelves.ShelfWorld.C;
import static com.ash.suci.shelves.ShelfWorld.P1;
import static com.ash.suci.shelves.ShelfWorld.RISK;
import static com.ash.suci.shelves.ShelfWorld.S1;
import static com.ash.suci.shelves.ShelfWorld.cara;
import static com.ash.suci.shelves.ShelfWorld.rita;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The backfill (S13 §2) on PostgreSQL: it covers every committed card, readable or not, then switches the version in one step; readers see
 * the old rule until then; it resumes from its cursor after a claim is lost and the old holder is fenced; a rule changed during its own
 * backfill abandons it; shredded Editions are never matched; at most two run at once; and nothing it writes is a count.
 */
class ShelfBackfillTest {

    static ShelfTestDatabase db;
    static ShelfWorld w;
    static PgShelves shelves;
    static UUID a1, a2, b1, c1, s1, p1;
    static final Duration TTL = Duration.ofMinutes(1);
    static final String POLICY = "{\"and\":[{\"under\":[\"ou=Risk,o=Bank\"]},{\"meta\":{\"source\":\"collected\",\"key\":\"t\",\"op\":\"eq\",\"value\":\"policy\"}}]}";
    static final String MEMO = POLICY.replace("policy", "memo");

    @BeforeAll
    static void build() throws SQLException {
        db = ShelfTestDatabase.create();
        w = new ShelfWorld(db.ds);
        shelves = new PgShelves(db.ds, "test", TypeExpander.NONE);
        a1 = w.published(A, 1, "{\"t\":\"policy\"}");
        a2 = w.published(A, 2, "{\"t\":\"memo\"}");
        b1 = w.published(B, 1, "{\"t\":\"policy\"}");
        c1 = w.card(C, 1, "{\"t\":\"policy\"}", null, false);   // committed, never published: matched all the same
        s1 = w.published(S1, 1, "{\"t\":\"policy\"}");
        p1 = w.published(P1, 1, "{\"t\":\"policy\"}");          // outside the rule's under
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @AfterEach
    void drain() {
        ShelfBackfill b = new ShelfBackfill(db.ds, TypeExpander.NONE, "drain");
        for (Optional<ShelfBackfill.Claim> k = b.claim(TTL); k.isPresent(); k = b.claim(TTL)) {
            RuleSql.Compiled rule = b.compile(k.get());
            while (b.batch(k.get(), rule, TTL) == ShelfBackfill.Outcome.MORE) {
                // to the end
            }
        }
    }

    static UUID dynamic(String rule) {
        return shelves.create(cara(), new PgShelves.Draft("SHELF", RISK, "S " + UUID.randomUUID(), null, "DYNAMIC", rule, null)).id();
    }

    static List<String> members(Viewer v, UUID id) {
        return shelves.members(v, id, null, null, null, 200).members().stream().map(m -> m.callNumber().substring(0, 4) + "@" + m.editionNo()).toList();
    }

    static String state(UUID id) {
        return shelves.get(cara(), id).state();
    }

    static long matches(UUID id) throws SQLException {
        return w.count("SELECT count(*) FROM shelf_matches WHERE shelf_id = '" + id + "'");
    }

    static ShelfBackfill.Outcome toEnd(ShelfBackfill b, ShelfBackfill.Claim k) {
        RuleSql.Compiled rule = b.compile(k);
        ShelfBackfill.Outcome o;
        do {
            o = b.batch(k, rule, TTL);
        } while (o == ShelfBackfill.Outcome.MORE);
        return o;
    }

    @Test
    void coversEveryCommittedCardThenSwitchesOnce() throws SQLException {
        UUID id = dynamic(POLICY);
        assertEquals("PENDING", state(id));
        ShelfBackfill b = new ShelfBackfill(db.ds, TypeExpander.NONE, "n1");
        ShelfBackfill.Claim k = b.claim(TTL).orElseThrow();
        assertEquals(ShelfBackfill.Outcome.ACTIVE, toEnd(b, k));
        assertEquals("ACTIVE", state(id));
        // a1, b1, the unpublished c1 and the Secret s1 match; the Ops p1 is outside the under; a2 is a memo
        assertEquals(4, matches(id));
        assertEquals(1, w.count("SELECT count(*) FROM shelf_matches WHERE card_id = '" + c1 + "' AND shelf_id = '" + id + "'"),
                "a committed card that is not readable is matched, so a later release is right");
        // per reader: Rita sees B only (A's current Edition is a memo, C is unpublished, Secret is hidden); Cara sees B and S1
        assertEquals(List.of("cn=B@1"), members(rita(), id));
        assertEquals(List.of("cn=B@1", "cn=S@1"), members(cara(), id));
        assertEquals(1, w.count("SELECT count(*) FROM shelf_backfills WHERE shelf_id = '" + id + "' AND state = 'DONE'"));
        assertEquals(1, w.count("SELECT count(*) FROM work_queue WHERE kind = 'shelf.backfill' AND payload->>'shelfId' = '" + id + "' AND state = 'DONE'"));
        assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.backfill' AND target = '" + id + "' AND outcome = 'ALLOWED' AND detail IS NULL"),
                "audited, with no count in the line");
    }

    @Test
    void readersKeepTheOldRuleUntilTheSwitchAndAResumedBackfillIsFenced() throws SQLException {
        UUID id = dynamic(MEMO);
        drain();
        assertEquals(List.of("cn=A@2"), members(cara(), id), "the memo rule is live");
        shelves.changeRule(cara(), id, "DYNAMIC", POLICY, null);
        ShelfBackfill n1 = new ShelfBackfill(db.ds, TypeExpander.NONE, "n1", 2);
        ShelfBackfill.Claim k1 = n1.claim(TTL).orElseThrow();
        RuleSql.Compiled rule = n1.compile(k1);
        assertEquals(ShelfBackfill.Outcome.MORE, n1.batch(k1, rule, TTL));
        assertEquals(List.of("cn=A@2"), members(cara(), id), "half a backfill is never read: the old rule still answers");
        // n1 stalls; its claim runs out and n2 takes the work over from the cursor
        w.exec("UPDATE work_queue SET claim_expires = now() - interval '1 second' WHERE work_id = " + k1.workId());
        ShelfBackfill n2 = new ShelfBackfill(db.ds, TypeExpander.NONE, "n2", 2);
        ShelfBackfill.Claim k2 = n2.claim(TTL).orElseThrow();
        assertEquals(k1.workId(), k2.workId());
        assertTrue(k2.fencing() > k1.fencing());
        long cursor = w.count("SELECT cursor_card_no FROM shelf_backfills WHERE shelf_id = '" + id + "' AND version = " + k2.version());
        assertTrue(cursor > 0, "the cursor kept n1's batch");
        assertEquals(ShelfBackfill.Outcome.FENCED, n1.batch(k1, rule, TTL), "the old holder writes nothing more");
        assertEquals(cursor, w.count("SELECT cursor_card_no FROM shelf_backfills WHERE shelf_id = '" + id + "' AND version = " + k2.version()));
        assertEquals(ShelfBackfill.Outcome.ACTIVE, toEnd(n2, k2));
        assertEquals(List.of("cn=B@1", "cn=S@1"), members(cara(), id));
        assertEquals(1, w.count("SELECT count(*) FROM shelf_versions WHERE shelf_id = '" + id + "' AND state = 'ACTIVE' AND tx_to IS NULL"));
    }

    @Test
    void aRuleChangedDuringItsBackfillAbandonsIt() throws SQLException {
        UUID id = dynamic(POLICY);
        ShelfBackfill b = new ShelfBackfill(db.ds, TypeExpander.NONE, "n1", 2);
        ShelfBackfill.Claim k = b.claim(TTL).orElseThrow();
        RuleSql.Compiled rule = b.compile(k);
        assertEquals(ShelfBackfill.Outcome.MORE, b.batch(k, rule, TTL));
        shelves.changeRule(cara(), id, "DYNAMIC", MEMO, null);
        assertEquals(ShelfBackfill.Outcome.ABANDONED, b.batch(k, rule, TTL));
        assertEquals(1, w.count("SELECT count(*) FROM shelf_backfills WHERE shelf_id = '" + id + "' AND version = " + k.version() + " AND state = 'ABANDONED'"));
        assertEquals("PENDING", state(id), "the new version waits for its own backfill");
        drain();
        assertEquals("ACTIVE", state(id));
        assertEquals(List.of("cn=A@2"), members(cara(), id));
    }

    @Test
    void aShreddedEditionIsNeverMatched() throws SQLException {
        UUID gone = w.published(B, 2, "{\"t\":\"policy\"}");
        w.event(gone, "SHREDDED");
        UUID id = dynamic(POLICY);
        drain();
        assertEquals(0, w.count("SELECT count(*) FROM shelf_matches WHERE card_id = '" + gone + "'"));
        assertEquals(1, w.count("SELECT count(*) FROM shelf_matches WHERE card_id = '" + b1 + "' AND shelf_id = '" + id + "'"));
    }

    @Test
    void aCardCommittedAfterTheRuleChangeIsCoveredByTheClaim() throws SQLException {
        UUID id = dynamic(POLICY);
        UUID late = w.card(C, 2, "{\"t\":\"policy\"}", null, false);   // after the version's upper bound was taken
        drain();
        assertEquals(1, w.count("SELECT count(*) FROM shelf_matches WHERE card_id = '" + late + "' AND shelf_id = '" + id + "'"));
    }

    @Test
    void atMostTwoBackfillsRunAtOnce() {
        dynamic(POLICY);
        dynamic(POLICY);
        dynamic(MEMO);
        ShelfBackfill.Claim one = new ShelfBackfill(db.ds, TypeExpander.NONE, "n1").claim(TTL).orElseThrow();
        ShelfBackfill.Claim two = new ShelfBackfill(db.ds, TypeExpander.NONE, "n2").claim(TTL).orElseThrow();
        assertTrue(new ShelfBackfill(db.ds, TypeExpander.NONE, "n3").claim(TTL).isEmpty(), "a third waits");
        ShelfBackfill n1 = new ShelfBackfill(db.ds, TypeExpander.NONE, "n1");
        assertEquals(ShelfBackfill.Outcome.ACTIVE, toEnd(n1, one));
        ShelfBackfill n3 = new ShelfBackfill(db.ds, TypeExpander.NONE, "n3");
        ShelfBackfill.Claim three = n3.claim(TTL).orElseThrow(() -> new AssertionError("the third runs once one finishes"));
        assertEquals(ShelfBackfill.Outcome.ACTIVE, toEnd(new ShelfBackfill(db.ds, TypeExpander.NONE, "n2"), two));
        assertEquals(ShelfBackfill.Outcome.ACTIVE, toEnd(n3, three));
    }

    @Test
    void aFailedBackfillIsTriedAgainLaterAndGivenUpAudited() throws SQLException {
        UUID id = dynamic(POLICY);
        ShelfBackfill b = new ShelfBackfill(db.ds, TypeExpander.NONE, "n1");
        ShelfBackfill.Claim k = b.claim(TTL).orElseThrow();
        b.failed(k, "The backfill failed and will be tried again.");
        assertEquals(1, w.count("SELECT count(*) FROM work_queue WHERE work_id = " + k.workId() + " AND state = 'READY' AND available_at > now()"));
        w.exec("UPDATE work_queue SET attempts = " + ShelfBackfill.MAX_ATTEMPTS + ", available_at = now() WHERE work_id = " + k.workId());
        assertTrue(b.claim(TTL).isEmpty(), "past the attempts it is not run again");
        assertEquals(1, w.count("SELECT count(*) FROM work_queue WHERE work_id = " + k.workId() + " AND state = 'FAILED'"));
        assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.backfill' AND target = '" + id + "' AND outcome = 'FAILED'"));
        assertEquals("PENDING", state(id), "readers keep the rule they had");
    }

    @Test
    void aRenameCommittedWhileTheLastBatchWaitsStillSwitches() throws Exception {
        UUID id = dynamic(POLICY);
        ShelfBackfill b = new ShelfBackfill(db.ds, TypeExpander.NONE, "n1");
        ShelfBackfill.Claim k = b.claim(TTL).orElseThrow();
        RuleSql.Compiled rule = b.compile(k);
        try (java.sql.Connection rename = db.ds.getConnection()) {
            rename.setAutoCommit(false);
            // what PgShelves.update does: the Shelf's lock, then every open row closed and written again with the new name
            ShelfVersions.lockShelf(rename, id);
            try (java.sql.PreparedStatement ps = rename.prepareStatement("WITH old AS (UPDATE shelf_versions SET tx_to = now() WHERE shelf_id = ? "
                    + "AND tx_to IS NULL AND state IN ('ACTIVE', 'PENDING') RETURNING *) INSERT INTO shelf_versions (shelf_id, version, name, description, "
                    + "mode, rule, rule_sha256, compiled_for, expires_at, state, active_from, created_by, valid_from) SELECT shelf_id, version, 'Renamed', "
                    + "description, mode, rule, rule_sha256, compiled_for, expires_at, state, active_from, created_by, valid_from FROM old")) {
                ps.setObject(1, id);
                ps.executeUpdate();
            }
            java.util.concurrent.CompletableFuture<ShelfBackfill.Outcome> last = java.util.concurrent.CompletableFuture.supplyAsync(() -> b.batch(k, rule, TTL));
            untilABackendWaitsForALock();
            rename.commit();
            assertEquals(ShelfBackfill.Outcome.ACTIVE, last.get(30, java.util.concurrent.TimeUnit.SECONDS), "the batch reads the renamed rows, not none");
        }
        assertEquals("ACTIVE", state(id));
        assertEquals("Renamed", shelves.get(cara(), id).name());
        assertEquals(0, w.count("SELECT count(*) FROM shelf_versions WHERE shelf_id = '" + id + "' AND state = 'PENDING' AND tx_to IS NULL"), "nothing stranded");
        assertEquals(1, w.count("SELECT count(*) FROM shelf_backfills WHERE shelf_id = '" + id + "' AND state = 'DONE'"));
    }

    static void untilABackendWaitsForALock() throws Exception {
        for (int i = 0; i < 200; i++) {
            if (w.count("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'") > 0) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("the last batch never waited for the rename");
    }

    @Test
    void theDockIsSeenWaiting() throws SQLException {
        ShelfBackfill b = new ShelfBackfill(db.ds, TypeExpander.NONE, "n1");
        assertEquals(false, b.dockWaiting());
        w.exec("INSERT INTO work_queue (kind, payload) VALUES ('dock.step', '{}')");
        assertEquals(true, b.dockWaiting());
        w.exec("UPDATE work_queue SET state = 'DONE' WHERE kind = 'dock.step'");
    }
}
