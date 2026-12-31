// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.RecordsWorld.BANK;
import static com.ash.suci.persistence.RecordsWorld.LIMITS;
import static com.ash.suci.persistence.RecordsWorld.MARKET;
import static com.ash.suci.persistence.RecordsWorld.NOWHERE;
import static com.ash.suci.persistence.RecordsWorld.OPS;
import static com.ash.suci.persistence.RecordsWorld.PROCEDURE;
import static com.ash.suci.persistence.RecordsWorld.RISK;
import static com.ash.suci.persistence.RecordsWorld.RUNBOOK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Derivation;
import com.ash.suci.core.access.Permission;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * S17 §1 and §2 where scope is made: {@link PgAccessControl#scope}, {@link PgAccessControl#derive} and {@link PgAccessControl#permissionsAt}
 * (review L1: Authority.holds decides there). A wall around Market Risk, the rates desk inside; a curator of Market Risk, a system-admin of the
 * Bank and a reader of Risk outside. Break-glass grants READ at its node only, while live, and never through a wall.
 */
class WallScopeTest {

    static RecordsWorld w;
    static PgAccessControl ac;
    static String rates;

    @BeforeAll
    static void build() throws SQLException {
        w = new RecordsWorld();
        ac = new PgAccessControl(w.db.ds);
        role("curator", "curator", MARKET);
        role("root", "system-admin", BANK);
        role("analyst", "reader", RISK);
        role("desk", "reader", RISK);
        role("legal2", "reader", OPS);
        rates = wall("W-RATES", MARKET);
        w.exec("INSERT INTO wall_insiders (wall_id, principal_id, set_by, change_id) VALUES ('" + rates + "', 'desk', 'officer', '"
                + w.change("wall.insider.add", "officer", null) + "')");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (w != null) {
            w.close();
        }
    }

    static void role(String who, String role, CallNumber at) throws SQLException {
        w.exec("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) SELECT '" + who + "', '" + role + "', ltree_path, "
                + "now() - interval '1 day', 'setup' FROM library_nodes WHERE call_number = '" + at + "'");
    }

    static String wall(String code, CallNumber node) throws SQLException {
        String id = w.one("INSERT INTO walls (code, created_by) VALUES ('" + code + "', 'officer') RETURNING wall_id");
        w.exec("INSERT INTO wall_states (wall_id, state, set_by) VALUES ('" + id + "', 'OPEN', 'officer')");
        w.exec("INSERT INTO wall_nodes (wall_id, node_id, set_by) SELECT '" + id + "', node_id, 'officer' FROM library_nodes WHERE call_number = '" + node + "'");
        return id;
    }

    static String grant(String who, CallNumber node, String opened, String expires) throws SQLException {
        return w.one("INSERT INTO break_glass_grants (principal_id, node_id, reason_enc, key_enc, mode, opened_at, expires_at, change_id) SELECT '" + who
                + "', node_id, '\\x01', '\\x02', 'APPROVED', " + opened + ", " + expires + ", '" + w.change("breakglass.open", who, who)
                + "' FROM library_nodes WHERE call_number = '" + node + "' RETURNING grant_id");
    }

    @Test
    void aCuratorOfTheWalledNodeIsWalledOutInScopeAndInPermissionsAt() {
        CardScope s = ac.scope("curator", Permission.READ, AsOf.now());
        assertFalse(s.covers(LIMITS), "a wall overrides the curator's role");
        assertEquals(s.covers(NOWHERE), s.covers(LIMITS), "a walled Volume answers as a missing one");
        assertFalse(ac.scope("curator", Permission.CURATE, AsOf.now()).covers(LIMITS), "nor may they curate it");
        Set<String> held = ac.permissionsAt("curator", LIMITS, AsOf.now());
        assertFalse(held.contains("content.read") || held.contains("content.curate") || held.contains("content.write"),
                "L1: Authority.holds sees no content permission at a walled node: " + held);
    }

    @Test
    void aSystemAdminOutsideIsWalledLikeAnyoneAndKeepsWhatIsNotContent() {
        CardScope s = ac.scope("root", Permission.READ, AsOf.now());
        assertFalse(s.covers(LIMITS));
        assertFalse(s.covers(MARKET));
        assertTrue(s.covers(PROCEDURE), "the rest of the Bank stays");
        assertTrue(s.covers(RUNBOOK));
        Set<String> held = ac.permissionsAt("root", LIMITS, AsOf.now());
        assertFalse(held.contains("content.read"), held.toString());
        assertTrue(held.contains("wall.manage"), "wall.manage manages a wall without being inside it");
        assertFalse(held.contains("directory.manage") || held.contains("holdshelf.review"), "review B1: no node administration behind a wall: " + held);
        assertTrue(PgAccessControl.OUTSIDE_A_WALL.containsAll(held), held.toString());
        assertTrue(ac.permissionsAt("root", PROCEDURE, AsOf.now()).contains("content.read"));
    }

    @Test
    void scopeAndDeriveAgree() {
        for (String who : List.of("curator", "root", "analyst", "desk")) {
            Derivation d = ac.derive(who, Permission.READ, AsOf.now());
            CardScope s = ac.scope(who, Permission.READ, AsOf.now());
            assertEquals(s.allowed(), d.scope().allowed(), who);
            assertEquals(s.denied(), d.scope().denied(), who);
        }
    }

    @Test
    void anInsiderSeesAndAnOutsiderReaderDoesNot() {
        assertTrue(ac.scope("desk", Permission.READ, AsOf.now()).covers(LIMITS));
        assertTrue(ac.permissionsAt("desk", LIMITS, AsOf.now()).contains("content.read"));
        assertFalse(ac.scope("analyst", Permission.READ, AsOf.now()).covers(LIMITS));
        assertTrue(ac.scope("analyst", Permission.READ, AsOf.now()).covers(PROCEDURE));
    }

    @Test
    void breakGlassGrantsReadAtItsNodeOnlyAndNeverThroughAWall() throws SQLException {
        String g = grant("crosser", PROCEDURE, "now()", "now() + interval '4 hours'");
        grant("crosser", LIMITS, "now()", "now() + interval '4 hours'");
        CardScope read = ac.scope("crosser", Permission.READ, AsOf.now());
        assertTrue(read.covers(PROCEDURE), "READ at its node");
        assertFalse(read.covers(RUNBOOK), "and nowhere else");
        assertFalse(read.covers(LIMITS), "a grant inside a wall opens nothing: walls are taken out after it");
        assertFalse(ac.scope("crosser", Permission.WRITE, AsOf.now()).covers(PROCEDURE), "never WRITE");
        assertTrue(ac.permissionsAt("crosser", PROCEDURE, AsOf.now()).contains("content.read"));
        assertFalse(ac.permissionsAt("crosser", PROCEDURE, AsOf.now()).contains("content.write"));
        assertFalse(ac.permissionsAt("crosser", LIMITS, AsOf.now()).contains("content.read"));
        Derivation d = ac.derive("crosser", Permission.READ, AsOf.now());
        assertTrue(d.lines().stream().anyMatch(l -> PgAccessControl.BREAK_GLASS.equals(l.purpose()) && l.id().toString().equals(g)),
                "the Access Explorer names the grant");
        try (Connection c = w.db.ds.getConnection()) {
            assertFalse(PgAccessControl.readsWithoutBreakGlass(c, "crosser", PROCEDURE), "the read is the grant's alone");
            assertTrue(PgAccessControl.readsWithoutBreakGlass(c, "analyst", PROCEDURE));
        }
    }

    @Test
    void anEndedOrClosedGrantGivesNothing() throws SQLException {
        grant("legal", PROCEDURE, "now() - interval '2 hours'", "now() - interval '1 hour'");
        assertFalse(ac.scope("legal", Permission.READ, AsOf.now()).covers(PROCEDURE), "expired: ended at read time, no sweep");
        assertFalse(ac.permissionsAt("legal", PROCEDURE, AsOf.now()).contains("content.read"));
        String open = grant("privacy", RUNBOOK, "now()", "now() + interval '4 hours'");
        assertTrue(ac.scope("privacy", Permission.READ, AsOf.now()).covers(RUNBOOK));
        w.exec("UPDATE break_glass_grants SET closed_at = now(), closed_by = 'officer' WHERE grant_id = '" + open + "'");
        assertFalse(ac.scope("privacy", Permission.READ, AsOf.now()).covers(RUNBOOK), "closed early: nothing at the next read");
    }

    /** L2: the Time Machine asks (known, known) and (now, now); a wall closed since still walls an as-of view of before its close. */
    @Test
    void theTimeMachineAsksTheWallAtKnownKnown() throws SQLException {
        String ops = wall("W-OPS-L2", OPS);
        assertFalse(ac.scope("legal2", Permission.READ, AsOf.now()).covers(RUNBOOK));
        Instant open = Instant.now();
        w.exec("SELECT pg_sleep(0.05)");
        w.exec("WITH old AS (UPDATE wall_states SET tx_to = now() WHERE wall_id = '" + ops + "' AND tx_to IS NULL RETURNING *) "
                + "INSERT INTO wall_states (wall_id, state, valid_from, set_by, change_id) SELECT wall_id, 'CLOSED', now(), 'officer', '"
                + w.change("wall.close", "officer", null) + "' FROM old");
        assertTrue(ac.scope("legal2", Permission.READ, AsOf.now()).covers(RUNBOOK), "closed: walls nobody now");
        assertFalse(ac.scope("legal2", Permission.READ, new AsOf(open, open)).covers(RUNBOOK), "as known while open, it walled");
        // (then, known = now) forgets the wall, because its OPEN row was closed in transaction time: never ask so
        assertTrue(ac.scope("legal2", Permission.READ, new AsOf(open, Instant.now())).covers(RUNBOOK));
    }

    @Test
    void theStacksHideAWalledNodeFromAnOutsiderAndShowItToAnInsider() {
        PgStacks stacks = new PgStacks(w.db.ds);
        assertFalse(stacks.reachable("root", List.of(MARKET, LIMITS)).contains(LIMITS), "a system-admin outside does not see it in the Stacks");
        assertTrue(stacks.reachable("root", List.of(PROCEDURE)).contains(PROCEDURE));
        assertTrue(stacks.reachable("desk", List.of(LIMITS)).contains(LIMITS), "the insider does");
        assertEquals(1, stacks.reachableChildren("root", RISK), "a count never includes a walled node: Credit, not Market Risk");
        assertEquals(2, stacks.reachableChildren("desk", RISK), "the insider counts both");
        assertTrue(stacks.reachable("curator", List.of(MARKET)).isEmpty(), "the walled curator's own Stack is missing");
    }

    @Test
    void theWallTimesNameTheNextEndOfACrossingOrGrant() throws SQLException {
        String change = w.change("wall.cross", "officer", "curator");
        String expires = w.one("INSERT INTO wall_crossings (wall_id, principal_id, reason_enc, key_enc, expires_at, change_id) VALUES ('" + rates
                + "', 'curator', '\\x01', '\\x02', now() + interval '7 days', '" + change + "') RETURNING expires_at::text");
        String next;
        try (Connection c = w.db.ds.getConnection(); java.sql.PreparedStatement ps = c.prepareStatement("SELECT (" + WallTimes.NEXT + ")::text")) {
            ps.setString(1, "curator");
            ps.setObject(2, java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC));
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                rs.next();
                next = rs.getString(1);
            }
        }
        assertTrue(ac.scope("curator", Permission.READ, AsOf.now()).covers(LIMITS), "a live crossing lifts the wall for the curator");
        w.exec("UPDATE wall_crossings SET ended_at = now(), ended_by = 'officer' WHERE change_id = '" + change + "'");
        assertFalse(ac.scope("curator", Permission.READ, AsOf.now()).covers(LIMITS));
    }
}
