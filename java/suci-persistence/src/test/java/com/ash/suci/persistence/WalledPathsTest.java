// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.RecordsWorld.BANK;
import static com.ash.suci.persistence.RecordsWorld.LIMITS;
import static com.ash.suci.persistence.RecordsWorld.MARKET;
import static com.ash.suci.persistence.RecordsWorld.NOWHERE;
import static com.ash.suci.persistence.RecordsWorld.OPS;
import static com.ash.suci.persistence.RecordsWorld.PROCEDURE;
import static com.ash.suci.persistence.RecordsWorld.RUNBOOK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Permission;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Ruling 1 at the scope function: walled_paths is the one answer to "which nodes is this principal walled off from", read where scope is made,
 * and with {@link CardScope#walledOff} a walled node is a missing node, for a system-admin as for anyone. Insiders by name and by group, an
 * agent only when every person behind it is inside, a crossing only while live, a closed wall nothing.
 */
class WalledPathsTest {

    static RecordsWorld w;
    static String rates;

    @BeforeAll
    static void build() throws SQLException {
        w = new RecordsWorld();
        rates = wall("W-RATES", MARKET);
        w.exec("INSERT INTO wall_insiders (wall_id, principal_id, set_by, change_id) VALUES ('" + rates + "', 'desk', 'officer', '"
                + w.change("wall.insider.add", "officer", null) + "')");
        w.exec("INSERT INTO wall_insiders (wall_id, group_id, set_by, change_id) VALUES ('" + rates + "', 'desks', 'officer', '"
                + w.change("wall.insider.add", "officer", null) + "')");
        w.exec("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) SELECT 'root', 'system-admin', ltree_path, "
                + "now() - interval '1 day', 'setup' FROM library_nodes WHERE call_number = '" + BANK + "'");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (w != null) {
            w.close();
        }
    }

    /** Opens a wall around one node, at once and with no insiders (ruling 8); its id. */
    static String wall(String code, CallNumber node) throws SQLException {
        String id = w.one("INSERT INTO walls (code, created_by) VALUES ('" + code + "', 'officer') RETURNING wall_id");
        w.exec("INSERT INTO wall_states (wall_id, state, set_by) VALUES ('" + id + "', 'OPEN', 'officer')");
        w.exec("INSERT INTO wall_nodes (wall_id, node_id, set_by) SELECT '" + id + "', node_id, 'officer' FROM library_nodes WHERE call_number = '" + node + "'");
        return id;
    }

    static List<String> walled(String who) throws SQLException {
        return w.strings("SELECT call_number FROM walled_paths('" + who + "', now(), now()) ORDER BY 1");
    }

    static List<String> walled(String who, String at, String known) throws SQLException {
        return w.strings("SELECT call_number FROM walled_paths('" + who + "', '" + at + "'::timestamptz, '" + known + "'::timestamptz) ORDER BY 1");
    }

    @Test
    void anOutsiderIsWalledOffAndAnInsiderByNameOrByGroupIsNot() throws SQLException {
        assertEquals(List.of(MARKET.toString()), walled("analyst"));
        assertEquals(List.of(), walled("desk"), "named inside");
        assertEquals(List.of(), walled("desk2"), "inside through the desks group");
        assertEquals(List.of(MARKET.toString()), walled("officer"), "managing a wall does not put you inside it");
    }

    @Test
    void anAgentIsInsideOnlyWhenEveryPersonBehindItIsAndNeverByACrossing() throws SQLException {
        assertEquals(List.of(), walled("deskbot"), "its sponsor is inside");
        assertEquals(List.of(MARKET.toString()), walled("analystbot"), "its sponsor is outside");
    }

    /** §10: a system-admin outside a wall gets the 404 of a missing node for everything inside it. */
    @Test
    void aSystemAdminsWholeInstallationScopeIsWalledLikeAnyoneElsesAndAWalledNodeIsAMissingOne() throws SQLException {
        assertEquals(List.of(MARKET.toString()), walled("root"), "walled_paths asks no role");
        CardScope whole = new PgAccessControl(w.db.ds).scope("root", Permission.READ, AsOf.now());
        assertTrue(whole.covers(LIMITS), "before the wall is applied, system-admin reaches everything");
        CardScope scope = whole.walledOff(walled("root").stream().map(CallNumber::parse).toList());
        assertFalse(scope.covers(LIMITS));
        assertFalse(scope.covers(MARKET));
        assertEquals(scope.covers(NOWHERE), scope.covers(LIMITS), "a walled Volume and a Volume that does not exist answer alike");
        assertTrue(scope.covers(PROCEDURE), "the rest of the installation stays");
        assertTrue(scope.covers(RUNBOOK));
    }

    @Test
    void aCrossingLiftsTheWallOnlyWhileLiveAndOnlyForItsPerson() throws SQLException {
        assertEquals(List.of(MARKET.toString()), walled("crosser"));
        assertEquals("23514", w.state("INSERT INTO wall_crossings (wall_id, principal_id, reason_enc, key_enc, expires_at, change_id) VALUES ('" + rates
                + "', 'crosser', '\\x01', '\\x02', now() + interval '1 day', '" + w.proposed("wall.cross", "officer", "crosser") + "')"),
                "B2: a proposed change opens nothing");
        String change = w.change("wall.cross", "officer", "crosser");
        String crossing = w.one("INSERT INTO wall_crossings (wall_id, principal_id, reason_enc, key_enc, expires_at, change_id) VALUES ('" + rates
                + "', 'crosser', '\\x01', '\\x02', now() + interval '1 day', '" + change + "') RETURNING crossing_id");
        assertEquals(List.of(), walled("crosser"), "live: the wall is lifted");
        assertEquals(List.of(MARKET.toString()), walled("analyst"), "for its person only");
        String live = w.one("SELECT clock_timestamp()");

        w.exec("UPDATE wall_crossings SET ended_at = now(), ended_by = 'officer' WHERE crossing_id = '" + crossing + "'");
        assertEquals(List.of(MARKET.toString()), walled("crosser"), "ended early: walled again at once");
        String now = w.one("SELECT clock_timestamp()");
        assertEquals(List.of(), walled("crosser", live, live), "as it was known while live");
        // the Time Machine asks (then, then) and (now, now) and intersects them (L2): walled now, so a past view through the crossing shows nothing
        assertEquals(List.of(MARKET.toString()), walled("crosser", now, now));
        assertEquals("42501", w.state("UPDATE wall_crossings SET ended_at = now() + interval '1 hour' WHERE crossing_id = '" + crossing + "'"),
                "ended once");
        assertEquals("23514", w.state("INSERT INTO wall_crossings (wall_id, principal_id, reason_enc, key_enc, expires_at, change_id) VALUES ('" + rates
                + "', 'deskbot', '\\x01', '\\x02', now() + interval '1 day', '" + change + "')"), "an agent never crosses");
        assertEquals("23514", w.state("INSERT INTO wall_crossings (wall_id, principal_id, reason_enc, key_enc, expires_at, change_id) VALUES ('" + rates
                + "', 'crosser', '\\x01', '\\x02', now() + interval '91 days', '" + change + "')"), "at most 90 days");
        assertEquals("42501", w.state("DELETE FROM wall_crossings WHERE crossing_id = '" + crossing + "'"), "never deleted");
        assertEquals("23505", w.state("INSERT INTO wall_crossings (wall_id, principal_id, reason_enc, key_enc, expires_at, change_id) VALUES ('" + rates
                + "', 'crosser', '\\x01', '\\x02', now() + interval '1 day', '" + change + "')"), "one approval opens one crossing");
    }

    @Test
    void breakGlassOpensOnlyItsNodeForItsWindowAndDoesNotCrossAWall() throws SQLException {
        assertEquals("23514", w.state("INSERT INTO break_glass_grants (principal_id, node_id, reason_enc, key_enc, mode, expires_at, change_id) SELECT "
                + "'analyst', node_id, '\\x01', '\\x02', 'APPROVED', now() + interval '4 hours', '" + w.proposed("breakglass.open", "analyst", "analyst")
                + "' FROM library_nodes WHERE call_number = '" + LIMITS + "'"), "B2: a proposed change opens nothing");
        String change = w.change("breakglass.open", "analyst", "analyst");
        w.exec("INSERT INTO break_glass_grants (principal_id, node_id, reason_enc, key_enc, mode, expires_at, change_id) SELECT 'analyst', node_id, "
                + "'\\x01', '\\x02', 'APPROVED', now() + interval '4 hours', '" + change + "' FROM library_nodes WHERE call_number = '" + LIMITS + "'");
        assertEquals(List.of(LIMITS.toString()), w.strings("SELECT call_number FROM break_glass_paths('analyst', now(), now())"));
        assertEquals(List.of(), w.strings("SELECT call_number FROM break_glass_paths('desk', now(), now())"));
        // the scope query adds break-glass to READ first, then takes walls out: the walled Volume stays a missing one
        CardScope withGlass = new CardScope("analyst", Permission.READ, AsOf.now(), java.util.Set.of("analyst"), List.of(LIMITS), List.of());
        assertFalse(withGlass.walledOff(walled("analyst").stream().map(CallNumber::parse).toList()).covers(LIMITS));
        assertEquals("23514", w.state("INSERT INTO break_glass_grants (principal_id, node_id, reason_enc, key_enc, mode, expires_at, change_id) SELECT 'analyst', "
                + "node_id, '\\x01', '\\x02', 'APPROVED', now() + interval '25 hours', '" + change + "' FROM library_nodes WHERE call_number = '" + LIMITS + "'"),
                "at most 24 hours");
    }

    @Test
    void aClosedWallWallsNobodyAndItsPastStaysAnswerable() throws SQLException {
        String ops = wall("W-OPS", OPS);
        assertEquals(List.of(MARKET.toString(), OPS.toString()), walled("analyst"));
        String open = w.one("SELECT clock_timestamp()");
        assertEquals("23514", w.state("INSERT INTO wall_states (wall_id, state, set_by, tx_from) VALUES ('" + ops + "', 'CLOSED', 'officer', now() + interval '1 second')"),
                "closing loosens: it carries an approved change");
        w.exec("WITH old AS (UPDATE wall_states SET tx_to = now() WHERE wall_id = '" + ops + "' AND tx_to IS NULL RETURNING *) "
                + "INSERT INTO wall_states (wall_id, state, valid_from, set_by, change_id) SELECT wall_id, 'CLOSED', now(), 'officer', '"
                + w.change("wall.close", "officer", null) + "' FROM old");
        assertEquals(List.of(MARKET.toString()), walled("analyst"), "closed: walls nobody");
        assertEquals(List.of(MARKET.toString(), OPS.toString()), walled("analyst", open, open), "as it stood while open");
    }

    /** B3: removing a node writes a successor with its approved change; adding the node back is a tightening and applies at once. */
    @Test
    void aRemovedNodeCarriesItsChangeAndCanBeAddedBack() throws SQLException {
        String desk = wall("W-DESK", RecordsWorld.DESK);
        String node = w.node(RecordsWorld.DESK);
        assertEquals("23514", w.state("WITH old AS (UPDATE wall_nodes SET tx_to = now() WHERE wall_id = '" + desk + "' AND tx_to IS NULL RETURNING *) "
                + "INSERT INTO wall_nodes (wall_id, node_id, valid_from, valid_to, set_by) SELECT wall_id, node_id, valid_from, now(), 'officer' FROM old"),
                "a removal loosens: it carries its change");
        w.exec("WITH old AS (UPDATE wall_nodes SET tx_to = now() WHERE wall_id = '" + desk + "' AND tx_to IS NULL RETURNING *) "
                + "INSERT INTO wall_nodes (wall_id, node_id, valid_from, valid_to, set_by, change_id) SELECT wall_id, node_id, valid_from, now(), 'officer', '"
                + w.change("wall.node.remove", "officer", null) + "' FROM old");
        assertFalse(walled("analyst").contains(RecordsWorld.DESK.toString()));
        w.exec("INSERT INTO wall_nodes (wall_id, node_id, set_by) VALUES ('" + desk + "', '" + node + "', 'officer')");
        assertTrue(walled("analyst").contains(RecordsWorld.DESK.toString()), "added back at once");
        w.exec("UPDATE wall_nodes SET tx_to = now() WHERE wall_id = '" + desk + "' AND tx_to IS NULL AND valid_to IS NULL");
    }

    @Test
    void theBarrierTablesBumpTheWallsEpoch() throws SQLException {
        long before = Long.parseLong(w.one("SELECT epoch FROM cache_epochs WHERE cache_name = 'walls'"));
        w.exec("INSERT INTO wall_nodes (wall_id, node_id, set_by) SELECT '" + rates + "', node_id, 'officer' FROM library_nodes WHERE call_number = '"
                + RUNBOOK + "'");
        assertTrue(Long.parseLong(w.one("SELECT epoch FROM cache_epochs WHERE cache_name = 'walls'")) > before);
        w.exec("UPDATE wall_nodes SET tx_to = now() WHERE wall_id = '" + rates + "' AND tx_to IS NULL AND node_id = (SELECT node_id FROM library_nodes "
                + "WHERE call_number = '" + RUNBOOK + "')");
    }
}
