// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import static com.ash.suci.records.walls.WallsWorld.LIMITS;
import static com.ash.suci.records.walls.WallsWorld.MARKET;
import static com.ash.suci.records.walls.WallsWorld.PROCEDURE;
import static com.ash.suci.records.walls.WallsWorld.RISK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.Permission;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.ReviewOutcome;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Break-glass through its store (S17 §2): a person asks, a second person opens it, it grants READ at one node and nothing more, never
 * through a wall, ends when closed (and when it expires, WallScopeTest), is reviewed afterwards by someone who is neither, and EMERGENCY is
 * refused while it is off (review L15). An administrator reads no content of their own, so what they read here is the grant's alone.
 */
class PgBreakGlassTest {

    static WallsWorld w;

    @BeforeAll
    static void build() throws SQLException {
        w = WallsWorld.create();
        w.walls.open("W-RATES", List.of(MARKET), "The rates desk is behind a wall during the deal.", "abe");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (w != null) {
            w.close();
        }
    }

    @Test
    void aGrantNeedsASecondPersonGrantsReadOnlyAndIsReviewedAfter() throws SQLException {
        assertFalse(w.reads("ada", PROCEDURE), "an administrator reads no content");
        UUID change = w.breakGlass.request(PROCEDURE, "An incident needs the credit procedure tonight.", BreakGlassMode.APPROVED, "ada");
        assertFalse(w.reads("ada", PROCEDURE), "nothing before a second person opens it");
        assertEquals(403, assertThrows(PgAdminChanges.Refusal.class, () -> w.changes.approve(change, "ada", null, null)).status(), "never herself");
        int other = assertThrows(PgAdminChanges.Refusal.class, () -> w.changes.approve(change, "abe", null, null)).status();
        assertTrue(other == 403 || other == 404, "an administrator does not hold breakglass.approve: " + other);
        assertEquals("An incident needs the credit procedure tonight.", w.breakGlass.reason(change, "cora"), "the approver reads the sealed reason");
        w.changes.approve(change, "cora", null, null);

        assertTrue(w.reads("ada", PROCEDURE), "READ at its node");
        assertTrue(new com.ash.suci.persistence.PgStacks(w.ds).reachable("ada", List.of(PROCEDURE)).contains(PROCEDURE),
                "ruling 5: the requester's role already shows the node in the Stacks");
        assertFalse(w.access.scope("ada", Permission.WRITE, AsOf.now()).covers(PROCEDURE), "never WRITE");
        assertFalse(w.access.permissionsAt("ada", PROCEDURE, AsOf.now()).contains("content.curate"));
        List<BreakGlassGrant> mine = w.breakGlass.mine("ada");
        assertEquals(1, mine.size(), "the console's banner");
        UUID grant = mine.getFirst().id();
        assertEquals(PROCEDURE, mine.getFirst().node());
        assertEquals(1, w.count("SELECT count(*) FROM tasks WHERE kind = 'breakglass.review' AND subject_id = '" + grant + "' AND state = 'OPEN'"));

        // a content read under the grant is marked with it; the reviewer sees what was read
        String dn = w.edition(PROCEDURE, 1);
        new PgAudit(w.ds, "n1").record("ada", PgAudit.CONTENT_READ, dn, "ALLOWED", false);
        assertEquals(grant.toString(), w.one("SELECT detail->>'breakGlass' FROM audit_log WHERE principal_id = 'ada' AND action = 'content.read'"));

        assertEquals(RecordsException.Kind.REFUSED, assertThrows(RecordsException.class,
                () -> w.breakGlass.review(grant, ReviewOutcome.JUSTIFIED, "It was needed.", "cole")).kind(), "reviewed after it ends");
        w.breakGlass.close(grant, "ada");
        assertFalse(w.reads("ada", PROCEDURE), "closed: nothing at the next read");
        assertTrue(w.breakGlass.mine("ada").isEmpty());
        assertEquals(List.of(PROCEDURE), w.breakGlass.readUnder(grant, "cole"));
        assertEquals(RecordsException.Kind.MISSING, assertThrows(RecordsException.class, () -> w.breakGlass.readUnder(grant, "ada")).kind(),
                "the person does not review their own reads");
        assertEquals(RecordsException.Kind.REFUSED, assertThrows(RecordsException.class,
                () -> w.breakGlass.review(grant, ReviewOutcome.JUSTIFIED, "It was needed.", "cora")).kind(), "not by its approver");
        assertTrue(w.breakGlass.unreviewed("cole").stream().anyMatch(g -> g.id().equals(grant)));
        w.breakGlass.review(grant, ReviewOutcome.JUSTIFIED, "The incident needed the procedure for one hour.", "cole");
        assertEquals(1, w.count("SELECT count(*) FROM tasks WHERE kind = 'breakglass.review' AND subject_id = '" + grant + "' AND state = 'DONE'"));
        assertEquals(RecordsException.Kind.REFUSED, assertThrows(RecordsException.class,
                () -> w.breakGlass.review(grant, ReviewOutcome.NOT_JUSTIFIED, "Again.", "cora")).kind(), "reviewed once");
    }

    @Test
    void aWalledNodeIsTheMissingNodeAndAGrantAboveTheWallOpensNothingBehindIt() {
        RecordsException walled = assertThrows(RecordsException.class,
                () -> w.breakGlass.request(LIMITS, "An incident needs the limits table tonight.", BreakGlassMode.APPROVED, "ada"));
        RecordsException missing = assertThrows(RecordsException.class, () -> w.breakGlass.request(CallNumber.parse("cn=Nope," + MARKET),
                "An incident needs the limits table tonight.", BreakGlassMode.APPROVED, "ada"));
        assertEquals(RecordsException.Kind.MISSING, walled.kind(), "review B3: the request door does not tell a walled node from a missing one");
        assertEquals(missing.getMessage(), walled.getMessage());
        UUID change = w.breakGlass.request(RISK, "An incident needs the whole risk wing tonight.", BreakGlassMode.APPROVED, "ada");
        w.changes.approve(change, "cole", null, null);
        assertTrue(w.reads("ada", PROCEDURE), "the grant opens the Wing");
        assertFalse(w.reads("ada", LIMITS), "break-glass never crosses a wall, by the rule of the scope query");
        assertFalse(w.access.permissionsAt("ada", LIMITS, AsOf.now()).contains("content.read"), "nor does Authority.holds");
        UUID grant = w.breakGlass.mine("ada").stream().filter(g -> g.node().equals(RISK)).findFirst().orElseThrow().id();
        w.breakGlass.close(grant, "cole");
    }

    @Test
    void emergencyIsRefusedWhileOffAndAnAgentNeverBreaksTheGlass() {
        RecordsException off = assertThrows(RecordsException.class,
                () -> w.breakGlass.request(PROCEDURE, "Nobody is awake to approve this.", BreakGlassMode.EMERGENCY, "ada"));
        assertEquals(RecordsException.Kind.REFUSED, off.kind());
        assertEquals(PgBreakGlass.EMERGENCY_OFF, off.getMessage());
        assertEquals(RecordsException.Kind.MISSING, assertThrows(RecordsException.class,
                () -> w.breakGlass.request(PROCEDURE, "A reader learns nothing of the setting.", BreakGlassMode.EMERGENCY, "analyst")).kind(),
                "review L5w: the right is checked before the setting is told");
        RecordsException agent = assertThrows(RecordsException.class,
                () -> w.breakGlass.request(PROCEDURE, "An agent asks for itself.", BreakGlassMode.APPROVED, "adabot"));
        assertEquals(RecordsException.Kind.MISSING, agent.kind(), "v11 ruling 1: an agent hears the missing node");
        assertEquals(PgWalls.NO_NODE, agent.getMessage());
        RecordsException hidden = assertThrows(RecordsException.class,
                () -> w.breakGlass.request(PROCEDURE, "A reader may not ask for this.", BreakGlassMode.APPROVED, "analyst"));
        assertEquals(RecordsException.Kind.MISSING, hidden.kind(), "without breakglass.request: the 404 of a missing node");
        RecordsException grant = assertThrows(RecordsException.class, () -> w.breakGlass.close(UUID.randomUUID(), "analyst"));
        assertEquals(PgBreakGlass.NO_GRANT, grant.getMessage());
    }
}
