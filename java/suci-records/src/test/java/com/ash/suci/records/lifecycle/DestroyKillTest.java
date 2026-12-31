// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.ash.suci.core.CallNumber;
import com.ash.suci.records.disposition.Decision;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Leakage v11 §10, beside the verdict: a destruction killed at a random point, 20 times, each on a fresh approved item. The kill is the
 * database's: every other busy backend of the world's pool is terminated ({@code pg_terminate_backend}) after a random delay within twice a
 * destruction's measured length, so the destroying transaction dies wherever it is. Afterwards the Edition is either DESTROYED with exactly one
 * certificate (item DESTROYED, key DESTROYED, one SHREDDED event) or untouched (item APPROVED, key ACTIVE, no certificate, no SHREDDED event);
 * an untouched one is then destroyed again and must end DESTROYED with one certificate. Anything in between is a finding.
 */
class DestroyKillTest {

    static final int RUNS = 20;
    static LifecycleWorld w;

    @BeforeAll
    static void build() throws SQLException {
        w = LifecycleWorld.create();
        w.scheduleAt(LifecycleWorld.MARKET, "RS-KILL", "P7Y", "SUPERSEDED");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (w != null) {
            w.close();
        }
    }

    /** An APPROVED item for the older of two Editions of a new Volume (superseded eight years ago): {item, card}. */
    static UUID[] approved(String name) throws SQLException {
        CallNumber v = w.volume(name);
        UUID old = w.edition(v, 1, 10);
        w.edition(v, 2, 8);
        w.sweep.sweep(w.lease());
        UUID item = w.itemOf(old);
        assertNotNull(item, "the sweep proposed it");
        w.disposition.decide(item, Decision.DESTROY, null, "Past its period and no longer needed.", "cora");
        w.changes.approve(w.disposition.proposeApproval(item, "The decision is sound.", "cora"), "cole", null, null);
        assertEquals("APPROVED", w.stateOf(item));
        return new UUID[] {item, old};
    }

    /** Terminates every other busy backend of this database; how many. */
    static int kill() throws SQLException {
        try (Connection c = w.ds.getConnection(); Statement st = c.createStatement()) {
            var rs = st.executeQuery("SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid() "
                    + "AND state IS DISTINCT FROM 'idle'");
            rs.next();
            return rs.getInt(1);
        }
    }

    /** {@link #read}, asked again while the pool hands back connections the kill closed (at most ten times). */
    static String outcome(UUID item, UUID card) throws Exception {
        SQLException last = null;
        for (int i = 0; i < 10; i++) {
            try {
                return read(item, card);
            } catch (SQLException e) {
                last = e;
                Thread.sleep(200);
            }
        }
        throw last;
    }

    /** What is left of the Edition: "DESTROYED" (whole destruction), "UNTOUCHED", or what is between. */
    static String read(UUID item, UUID card) throws SQLException {
        String itemState = w.stateOf(item), keyState = w.keys.state(w.keyOf(card)).orElseThrow();
        long certificates = w.count("SELECT count(*) FROM destruction_certificates WHERE card_id = '" + card + "'");
        long shredded = w.count("SELECT count(*) FROM edition_events WHERE card_id = '" + card + "' AND kind = 'SHREDDED'");
        if ("DESTROYED".equals(itemState) && "DESTROYED".equals(keyState) && certificates == 1 && shredded == 1) {
            return "DESTROYED";
        }
        if ("APPROVED".equals(itemState) && "ACTIVE".equals(keyState) && certificates == 0 && shredded == 0) {
            return "UNTOUCHED";
        }
        return "item " + itemState + ", key " + keyState + ", certificates " + certificates + ", SHREDDED events " + shredded;
    }

    @Test
    void aDestructionKilledAnywhereIsWholeOrUntouched() throws Exception {
        UUID[] calibrate = approved("Kill Calibration");
        long t = System.nanoTime();
        w.disposition.destroy(calibrate[0], "kim");
        long length = Math.max(2_000_000L, System.nanoTime() - t);
        assertEquals("DESTROYED", outcome(calibrate[0], calibrate[1]), "a destruction left alone");

        Random random = new Random(20261231L);
        List<String> wrong = new ArrayList<>();
        int whole = 0, untouched = 0;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < RUNS; i++) {
                UUID[] x = approved("Kill " + i);
                Future<Object> destroying = pool.submit(() -> {
                    try {
                        return w.disposition.destroy(x[0], "kim");
                    } catch (Throwable e) {
                        return e;
                    }
                });
                long delay = (long) (random.nextDouble() * 2 * length);
                TimeUnit.NANOSECONDS.sleep(delay);
                int killed = kill();
                Object answered = destroying.get(120, TimeUnit.SECONDS);
                w.ds.getHikariPoolMXBean().softEvictConnections();    // the pool drops the connections the kill closed
                String after = outcome(x[0], x[1]);
                switch (after) {
                    case "DESTROYED" -> whole++;
                    case "UNTOUCHED" -> {
                        untouched++;
                        w.disposition.destroy(x[0], "kim");
                        String again = outcome(x[0], x[1]);
                        if (!"DESTROYED".equals(again)) {
                            wrong.add("run " + i + ": untouched after the kill, then destroyed again: " + again);
                        }
                    }
                    default -> wrong.add("run " + i + " (killed " + killed + " backends after " + delay / 1000 + " µs; the destroy answered " + answered + "): " + after);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        System.out.println("DestroyKillTest: whole " + whole + ", untouched " + untouched + " of " + RUNS);
        assertEquals(List.of(), wrong);
    }
}
