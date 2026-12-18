// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.cluster;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;

/**
 * Auto-balancing by weighted rendezvous (highest-random-weight) hashing. Every server computes the same owner for a key from the same member
 * list, with no coordination. When a member joins, it takes only the keys it now wins (about 1/N); when one leaves, only its keys move.
 * A member's weight is its capacity (a server with weight 2 gets about twice the keys).
 */
public final class Rendezvous {

    /** A candidate owner and its capacity (greater than 0). */
    public record Node(String id, double weight) {
        public Node {
            if (!(weight > 0)) {
                throw new IllegalArgumentException("weight must be > 0: " + id);
            }
        }
    }

    private Rendezvous() {
    }

    /** The owner of {@code key} among {@code nodes}; null when there are none. */
    public static String owner(String key, Collection<Node> nodes) {
        String best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Node n : nodes) {
            double u = (hash(key + "\u0000" + n.id()) >>> 11) * 0x1.0p-53;          // uniform in [0, 1)
            double score = -n.weight() / Math.log(Math.max(u, 0x1.0p-53));           // weighted HRW
            if (score > bestScore || (score == bestScore && n.id().compareTo(best) < 0)) {
                best = n.id();
                bestScore = score;
            }
        }
        return best;
    }

    /** Owner of each partition 0..partitions-1. */
    public static Map<Integer, String> assign(int partitions, Collection<Node> nodes) {
        Map<Integer, String> out = new TreeMap<>();
        for (int p = 0; p < partitions; p++) {
            out.put(p, owner("partition-" + p, nodes));
        }
        return out;
    }

    /** 64-bit FNV-1a with a SplitMix64 finaliser: stable across JVMs, languages and releases (the UI computes the same). */
    public static long hash(String s) {
        long h = 0xcbf29ce484222325L;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xff);
            h *= 0x100000001b3L;
        }
        h ^= h >>> 30;
        h *= 0xbf58476d1ce4e5b9L;
        h ^= h >>> 27;
        h *= 0x94d049bb133111ebL;
        return h ^ (h >>> 31);
    }
}
