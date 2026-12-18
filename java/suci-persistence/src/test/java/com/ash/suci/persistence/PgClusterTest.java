// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.cluster.ClusterException;
import com.ash.suci.core.cluster.Lease;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Membership and fenced leases between several servers sharing one database. */
class PgClusterTest {

    static final Duration LONG = Duration.ofMinutes(5);
    static TestDatabase db;
    static PgCluster cluster;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        cluster = new PgCluster(db.ds);
        for (String n : List.of("a", "b", "c", "d", "e", "f", "g", "h")) {
            cluster.join(n, "10.0.0." + n + ":8080", "0.1.0");
        }
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void eightServersRaceForOneLeaseAndExactlyOneWins() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<Optional<Lease>>> tries = new ArrayList<>();
        for (String n : List.of("a", "b", "c", "d", "e", "f", "g", "h")) {
            tries.add(pool.submit(() -> cluster.acquire("merkle-seal", n, LONG)));
        }
        List<Lease> won = new ArrayList<>();
        for (Future<Optional<Lease>> f : tries) {
            f.get().ifPresent(won::add);
        }
        pool.shutdown();
        assertEquals(1, won.size(), "exactly one holder");
        Lease l = won.getFirst();
        assertEquals(l.fencingToken(), cluster.acquire("merkle-seal", l.holder(), LONG).orElseThrow().fencingToken(), "the holder re-acquiring keeps its token");
        assertEquals(l.fencingToken(), cluster.renew(l, LONG).orElseThrow().fencingToken());
    }

    @Test
    void anExpiredLeasePassesOnWithAHigherTokenAndTheOldHolderIsFenced() throws Exception {
        Lease old = cluster.acquire("retention-sweep", "a", Duration.ofMillis(200)).orElseThrow();
        assertTrue(cluster.acquire("retention-sweep", "b", LONG).isEmpty(), "held and live");
        Thread.sleep(400);
        Lease next = cluster.acquire("retention-sweep", "b", LONG).orElseThrow();
        assertTrue(next.fencingToken() > old.fencingToken(), "tokens only grow");
        assertTrue(cluster.renew(old, LONG).isEmpty(), "the old holder learns it lost the lease");
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            assertThrows(ClusterException.class, () -> PgCluster.fence(c, old), "a paused former holder cannot write");
            PgCluster.fence(c, next);
            c.commit();
        }
        cluster.release(next);
        assertTrue(cluster.acquire("retention-sweep", "c", LONG).isPresent(), "released: free at once");
    }

    @Test
    void aSilentServerIsReapedItsLeasesFreedAndItMustRejoin() throws SQLException {
        cluster.join("zombie", "10.0.0.99:8080", "0.1.0");
        cluster.ready("zombie", true);
        Lease l = cluster.acquire("outbox-relay-3", "zombie", LONG).orElseThrow();
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("UPDATE cluster_members SET heartbeat_at = now() - interval '1 minute' WHERE node_id = 'zombie'");
        }
        assertFalse(cluster.live(Duration.ofSeconds(30)).stream().anyMatch(m -> m.nodeId().equals("zombie")));
        assertEquals(1, cluster.reap(Duration.ofSeconds(30)));
        assertFalse(cluster.heartbeat("zombie"), "reaped: it must rejoin");
        assertTrue(cluster.renew(l, LONG).isEmpty(), "and its leases are gone");
        Lease taken = cluster.acquire("outbox-relay-3", "a", LONG).orElseThrow();
        assertTrue(taken.fencingToken() > l.fencingToken());
        assertTrue(cluster.join("zombie", "10.0.0.99:8080", "0.1.0").heartbeatAt() != null);
        assertFalse(cluster.live(Duration.ofSeconds(30)).stream().filter(m -> m.nodeId().equals("zombie")).findFirst().orElseThrow().ready(),
                "a rejoined server starts not ready");
    }

    @Test
    void leavingReleasesLeasesAndUnknownNodesAreRefused() {
        cluster.join("leaver", "10.0.0.98:8080", "0.1.0");
        Lease l = cluster.acquire("graph-writer", "leaver", LONG).orElseThrow();
        cluster.leave("leaver");
        assertTrue(cluster.renew(l, LONG).isEmpty());
        assertTrue(cluster.acquire("graph-writer", "b", LONG).isPresent());
        assertThrows(ClusterException.class, () -> cluster.acquire("x", "nobody", LONG));
        assertThrows(ClusterException.class, () -> cluster.ready("nobody", true));
    }
}
