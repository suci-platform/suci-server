// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import static com.ash.suci.records.walls.WallsWorld.CREDIT;
import static com.ash.suci.records.walls.WallsWorld.LIMITS;
import static com.ash.suci.records.walls.WallsWorld.MARKET;
import static com.ash.suci.records.walls.WallsWorld.PROCEDURE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.ReviewOutcome;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Walls and crossings through their stores (S17 §1, ruling 8): a wall opens at once with no insiders and walls a curator and everyone else
 * out; its first insiders and every loosening wait for a second person; tightening applies at once; a non-manager hears the 404 of a missing
 * wall; a crossing is approved by wall.cross.approve and never by its person, lifts the wall only while live, and is reviewed after it ends.
 */
class PgWallsTest {

    static WallsWorld w;
    static UUID rates;

    @BeforeAll
    static void build() throws SQLException {
        w = WallsWorld.create();
        rates = w.walls.open("W-RATES", List.of(MARKET), "The rates desk is behind a wall during the deal.", "ada");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (w != null) {
            w.close();
        }
    }

    @Test
    void aWallOpensAtOnceWithNoInsidersAndWallsTheCuratorToo() throws SQLException {
        assertFalse(w.reads("curator", LIMITS), "a wall overrides the curator's role, from the moment it opens");
        assertFalse(w.reads("analyst", LIMITS));
        assertTrue(w.reads("analyst", PROCEDURE));
        assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'wall.open' AND outcome = 'ALLOWED' AND target = '" + rates + "'"));
        assertEquals(0, w.count("SELECT count(*) FROM audit_log WHERE detail::text LIKE '%during the deal%'"), "never the reason's text");
        assertEquals(1, w.count("SELECT count(*) FROM wall_states WHERE wall_id = '" + rates + "' AND state = 'OPEN' AND reason_enc IS NOT NULL "
                + "AND position('during the deal' IN encode(reason_enc, 'escape')) = 0"), "ruling 3: the reason is kept, sealed, on the OPEN row");
        UUID quiet = w.walls.open("W-QUIET", List.of(CREDIT), null, "abe");
        assertEquals(1, w.count("SELECT count(*) FROM wall_states WHERE wall_id = '" + quiet + "' AND reason_enc IS NULL"), "a reason is not required");
        w.changes.approve(w.walls.proposeClose(quiet, "The quiet wall was a test.", "abe"), "cora", null, null);
        assertEquals(List.of(MARKET), w.walls.wall(rates, "ada").orElseThrow().nodes());
    }

    @Test
    void theFirstInsidersWaitForASecondPersonWhoIsNotAmongThem() throws SQLException {
        UUID change = w.walls.proposeInsiders(rates, List.of(new Insider.Person("desk"), new Insider.Group("desks")), "The rates desk works the deal.", "ada");
        assertFalse(w.reads("desk", LIMITS), "nothing before approval");
        PgAdminChanges.Refusal own = assertThrows(PgAdminChanges.Refusal.class, () -> w.changes.approve(change, "ada", null, null));
        assertEquals(403, own.status(), "four eyes");
        w.changes.approve(change, "cora", null, null);
        assertTrue(w.reads("desk", LIMITS), "named inside");
        assertTrue(w.reads("desk2", LIMITS), "inside through the desks group");
        assertFalse(w.reads("curator", LIMITS), "still out");
        assertEquals(2, w.walls.insiders(rates, "abe").size(), "another wall manager sees the insiders");
        RecordsException hidden = assertThrows(RecordsException.class, () -> w.walls.insiders(rates, "desk"));
        RecordsException missing = assertThrows(RecordsException.class, () -> w.walls.insiders(UUID.randomUUID(), "desk"));
        assertEquals(RecordsException.Kind.MISSING, hidden.kind());
        assertEquals(missing.getMessage(), hidden.getMessage(), "an insider is not told who else is: the 404 of a missing wall");
    }

    @Test
    void removingAnInsiderAppliesAtOnceAndAddingOneWaits() throws SQLException {
        UUID first = w.walls.proposeAddInsider(rates, new Insider.Person("analyst"), "The analyst joins the deal team.", "ada");
        assertFalse(w.reads("analyst", LIMITS));
        int subject = assertThrows(PgAdminChanges.Refusal.class, () -> w.changes.approve(first, "analyst", null, null)).status();
        assertTrue(subject == 403 || subject == 404, "the subject never approves: " + subject);
        w.changes.approve(first, "cole", null, null);
        assertTrue(w.reads("analyst", LIMITS));
        w.walls.removeInsider(rates, new Insider.Person("analyst"), "abe");
        assertFalse(w.reads("analyst", LIMITS), "tightening: at once, no second person");
        assertEquals(RecordsException.Kind.MISSING, assertThrows(RecordsException.class,
                () -> w.walls.removeInsider(rates, new Insider.Person("analyst"), "abe")).kind());
    }

    @Test
    void addingANodeIsAtOnceAndRemovingOneWaits() {
        UUID credit = w.walls.open("W-CREDIT", List.of(PROCEDURE), "A second wall for the credit review only.", "ada");
        assertFalse(w.reads("analyst", PROCEDURE));
        w.walls.addNode(credit, CREDIT, "abe");
        assertEquals(List.of(CREDIT, PROCEDURE), w.walls.wall(credit, "ada").orElseThrow().nodes());
        UUID remove = w.walls.proposeRemoveNode(credit, PROCEDURE, "The procedure is no longer part of the review.", "ada");
        w.changes.approve(remove, "cora", null, null);
        assertEquals(List.of(CREDIT), w.walls.wall(credit, "ada").orElseThrow().nodes());
        UUID close = w.walls.proposeClose(credit, "The credit review has ended.", "abe");
        assertFalse(w.reads("analyst", PROCEDURE), "still walled until the close is approved");
        w.changes.approve(close, "cole", null, null);
        assertTrue(w.reads("analyst", PROCEDURE), "closed: walls nobody");
        assertEquals(WallState.CLOSED, w.walls.wall(credit, "ada").orElseThrow().state());
    }

    @Test
    void aNonManagerHearsTheMissingWallAndOpeningNeedsWallManage() {
        RecordsException hidden = assertThrows(RecordsException.class, () -> w.walls.proposeClose(rates, "I would like it gone now.", "curator"));
        RecordsException missing = assertThrows(RecordsException.class, () -> w.walls.proposeClose(UUID.randomUUID(), "I would like it gone now.", "curator"));
        assertEquals(RecordsException.Kind.MISSING, hidden.kind());
        assertEquals(missing.getMessage(), hidden.getMessage());
        assertTrue(w.walls.walls("curator").isEmpty());
        assertTrue(w.walls.wall(rates, "desk").isEmpty(), "an insider does not see the wall's record either");
        assertTrue(w.walls.wall(rates, "cora").isPresent(), "audit.read sees it");
        assertEquals(RecordsException.Kind.MISSING, assertThrows(RecordsException.class,
                () -> w.walls.open("W-NO", List.of(MARKET), "An analyst cannot wall a desk.", "analyst")).kind());
        assertEquals(RecordsException.Kind.MISSING, assertThrows(RecordsException.class,
                () -> w.walls.open("W-BOT", List.of(MARKET), "An agent manages no wall.", "adabot")).kind());
    }

    @Test
    void aCrossingIsApprovedByAnotherLiftsTheWallWhileLiveAndIsReviewedAfter() throws SQLException {
        UUID change = w.crossings.propose(rates, "curator", Duration.ofDays(2), "The curator must check the limits table.", "ada");
        assertFalse(w.reads("curator", LIMITS), "nothing before approval");
        int person = assertThrows(PgAdminChanges.Refusal.class, () -> w.changes.approve(change, "curator", null, null)).status();
        assertTrue(person == 403 || person == 404, "never the person crossing: " + person);
        assertEquals("The curator must check the limits table.", w.crossings.reason(change, "cora"), "the approver reads the sealed reason");
        assertEquals(0, w.count("SELECT count(*) FROM admin_changes WHERE change_id = '" + change + "' AND (reason LIKE '%limits table%' "
                + "OR payload::text LIKE '%limits table%')"), "sealed: not in the clear anywhere");
        w.changes.approve(change, "cora", null, null);
        assertTrue(w.reads("curator", LIMITS), "live: the wall is lifted for the curator");
        assertFalse(w.reads("analyst", LIMITS), "for its person only");
        List<Crossing> mine = w.crossings.mine("curator");
        assertEquals(1, mine.size());
        UUID crossing = mine.getFirst().id();
        assertEquals(1, w.count("SELECT count(*) FROM tasks WHERE kind = 'crossing.review' AND subject_id = '" + crossing + "' AND state = 'OPEN'"));
        assertEquals(RecordsException.Kind.REFUSED, assertThrows(RecordsException.class,
                () -> w.crossings.review(crossing, ReviewOutcome.JUSTIFIED, "It was needed.", "cole")).kind(), "reviewed after it ends");
        w.crossings.end(crossing, "curator");
        assertFalse(w.reads("curator", LIMITS), "ended early: walled again at the next read");
        assertEquals(RecordsException.Kind.REFUSED, assertThrows(RecordsException.class,
                () -> w.crossings.review(crossing, ReviewOutcome.JUSTIFIED, "It was needed.", "cora")).kind(), "not by its approver");
        assertTrue(w.crossings.unreviewed("cole").stream().anyMatch(x -> x.id().equals(crossing)));
        w.crossings.review(crossing, ReviewOutcome.JUSTIFIED, "The check was needed and brief.", "cole");
        assertEquals(1, w.count("SELECT count(*) FROM tasks WHERE kind = 'crossing.review' AND subject_id = '" + crossing + "' AND state = 'DONE'"));
        assertFalse(w.crossings.unreviewed("cole").stream().anyMatch(x -> x.id().equals(crossing)));
        assertEquals(RecordsException.Kind.INVALID, assertThrows(RecordsException.class,
                () -> w.crossings.propose(rates, "curator", Duration.ofDays(31), "Too long for the ceiling.", "ada")).kind(), "at most 30 days");
        assertEquals(RecordsException.Kind.INVALID, assertThrows(RecordsException.class,
                () -> w.crossings.propose(rates, "adabot", Duration.ofDays(1), "An agent gets no crossing.", "ada")).kind());
    }

    @Test
    void theScopeReaderAgreesWithTheScope() {
        assertTrue(w.scope.walled("analyst", com.ash.suci.core.access.AsOf.now()).contains(MARKET));
        assertTrue(w.scope.breakGlass("analyst", com.ash.suci.core.access.AsOf.now()).isEmpty());
    }
}
