// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.cluster.Member;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The cluster epoch only grows, and changes on a departure as on an arrival (found with the 3-node kit: it used to fall). */
class ClusterViewTest {

    static Member m(String id, long started) {
        return new Member(id, "http://" + id, "0.1", Instant.ofEpochMilli(started), Instant.now(), true);
    }

    @Test
    void theEpochGrowsOnEveryChangeOfMembersAndOnlyThen() {
        List<Member> live = new ArrayList<>(List.of(m("suci-1", 1000), m("suci-2", 2000), m("suci-3", 3000)));
        Cluster cluster = (Cluster) Proxy.newProxyInstance(Cluster.class.getClassLoader(), new Class<?>[] {Cluster.class},
                (proxy, method, args) -> method.getName().equals("live") ? List.copyOf(live) : null);
        long[] clock = {10_000};
        ClusterView view = new ClusterView(cluster, Duration.ofSeconds(6), () -> clock[0]);

        long first = view.now().epoch();
        clock[0] += 5000;
        assertEquals(first, view.now().epoch(), "same members, same epoch");

        live.removeIf(x -> x.nodeId().equals("suci-3"));                  // the newest member leaves
        clock[0] += 5000;
        long afterLeave = view.now().epoch();
        assertTrue(afterLeave > first, "a departure raises the epoch too");

        live.add(m("suci-3", 25_000));                                       // it comes back (a restart)
        clock[0] = 2_000;                                                     // even with the clock set back
        long afterReturn = view.now().epoch();
        assertTrue(afterReturn > afterLeave, "never falls");

        clock[0] += 300;
        live.clear();
        assertEquals(afterReturn, view.now().epoch(), "read at most once a second");
    }
}
