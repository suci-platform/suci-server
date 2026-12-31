// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence.epoch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.Permission;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * S17 §1: a crossing that runs out changes no row and moves no epoch, so the cached Library Card must stop at its end by itself (the bound
 * WallScope.liveUntil gives, read here through {@code WallTimes}). A card cached while the crossing is live is not served after its end.
 */
class WallCacheBoundTest {

    @Test
    void aCachedCardEndsWithTheCrossingThatLiftedTheWall() throws Exception {
        try (EpochWorld world = new EpochWorld()) {
            EpochWorld.Node n = world.node("walls", true);
            assertTrue(n.clock.awaitListening(10_000));
            CallNumber wing = world.wings.getFirst();
            CallNumber inside = CallNumber.parse("cn=V0-0," + world.stacks.getFirst());
            world.direct.assignRole("u0", "reader", wing, Instant.now().minusSeconds(3600), "root");
            String wall = one(world, "INSERT INTO walls (code, created_by) VALUES ('W-CACHE', 'root') RETURNING wall_id::text");
            exec(world, "INSERT INTO wall_states (wall_id, state, set_by) VALUES ('" + wall + "', 'OPEN', 'root')");
            exec(world, "INSERT INTO wall_nodes (wall_id, node_id, set_by) SELECT '" + wall + "', node_id, 'root' FROM library_nodes WHERE ltree_path = '"
                    + wing.ltree() + "'");
            assertFalse(await(n, inside, false), "walled: the reader's role no longer reaches inside");

            String change = one(world, "INSERT INTO admin_changes (kind, payload, proposed_by, reason, subject_principal, state, decided_by, decided_at) "
                    + "VALUES ('wall.cross', '{}', 'root', 'r', 'u0', 'APPROVED', 'u1', now()) RETURNING change_id::text");
            String ends = one(world, "INSERT INTO wall_crossings (wall_id, principal_id, reason_enc, key_enc, expires_at, change_id) VALUES ('" + wall
                    + "', 'u0', '\\x01', '\\x02', now() + interval '15 seconds', '" + change + "') RETURNING to_char(expires_at AT TIME ZONE 'UTC', "
                    + "'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')");
            assertTrue(await(n, inside, true), "live: the crossing lifts the wall once the epoch reaches this node");
            Instant end = Instant.parse(ends);
            Instant bound = n.access.boundary(n.access.read(), "u0");
            assertNotNull(bound, "the cached card has a bound");
            assertFalse(bound.isAfter(end), "the card is kept no longer than the crossing lasts: " + bound + " vs " + end);

            while (Instant.now().isBefore(end.plusMillis(500))) {
                Thread.sleep(100);
            }
            // nothing was written since: no epoch moved, yet the card read now no longer reaches inside
            assertFalse(n.access.scope("u0", Permission.READ).covers(inside), "the crossing ended at read time, with no sweep");
        }
    }

    /** Polls the cached card until it covers {@code node} as {@code want}, at most 10 s; the last answer. */
    static boolean await(EpochWorld.Node n, CallNumber node, boolean want) throws InterruptedException {
        long until = System.nanoTime() + 10_000_000_000L;
        boolean got = n.access.scope("u0", Permission.READ).covers(node);
        while (got != want && System.nanoTime() < until) {
            Thread.sleep(50);
            got = n.access.scope("u0", Permission.READ).covers(node);
        }
        return got;
    }

    static void exec(EpochWorld world, String sql) throws Exception {
        try (Connection c = world.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    static String one(EpochWorld world, String sql) throws Exception {
        try (Connection c = world.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
