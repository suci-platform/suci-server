// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.cluster.Rendezvous.Node;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RendezvousTest {

    static List<Node> nodes(int n) {
        List<Node> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(new Node("s" + i, 1));
        }
        return out;
    }

    static Map<String, Integer> counts(Map<Integer, String> a) {
        Map<String, Integer> c = new HashMap<>();
        a.values().forEach(v -> c.merge(v, 1, Integer::sum));
        return c;
    }

    @Test
    void spreadsEvenlyAndRespectsCapacity() {
        Map<String, Integer> c = counts(Rendezvous.assign(4096, nodes(8)));
        c.values().forEach(v -> assertTrue(Math.abs(v - 512) < 100, "near 512: " + c));
        List<Node> weighted = new ArrayList<>(nodes(3));
        weighted.add(new Node("big", 2));
        Map<String, Integer> w = counts(Rendezvous.assign(5000, weighted));
        assertTrue(w.get("big") > 1.6 * w.get("s0"), "double capacity, about double the work: " + w);
    }

    @Test
    void aJoinOrALeaveMovesOnlyWhatItMust() {
        Map<Integer, String> before = Rendezvous.assign(4096, nodes(8));
        Map<Integer, String> joined = Rendezvous.assign(4096, nodes(9));
        int moved = 0;
        for (int p = 0; p < 4096; p++) {
            if (!before.get(p).equals(joined.get(p))) {
                moved++;
                assertEquals("s8", joined.get(p), "keys move only to the new member");
            }
        }
        assertTrue(moved > 350 && moved < 560, "about 1/9 moves: " + moved);
        List<Node> left = new ArrayList<>(nodes(8));
        left.removeIf(n -> n.id().equals("s3"));
        Map<Integer, String> after = Rendezvous.assign(4096, left);
        for (int p = 0; p < 4096; p++) {
            if (!before.get(p).equals("s3")) {
                assertEquals(before.get(p), after.get(p), "only the leaver's keys move");
            }
        }
    }

    @Test
    void theHashIsStableAcrossReleasesAndLanguages() {
        // pinned: suci-ui (Python) checks the same value, so servers and clients agree on every owner
        assertEquals(0xf36988c7c86e2dc6L, Rendezvous.hash("partition-7\u0000s3"));
    }
}
