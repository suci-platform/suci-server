// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.cluster;

import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * What a client (the UI, an MCP agent, another server) needs to use the cluster: the members that can take requests, their addresses, zones
 * and load, and an {@code epoch} that grows whenever the membership changes. Served at {@code GET /api/v1/cluster}, pushed on the cluster
 * event stream, and its epoch is sent on every response ({@code Suci-Cluster-Epoch}) so a client knows when to refresh.
 */
public record ClusterMap(long epoch, List<Entry> members) {

    /** One member as a client sees it. {@code load} is 0 (idle) to 1 (saturated); {@code draining} members finish work but take none. */
    public record Entry(String nodeId, String address, String zone, double load, boolean suspect, boolean draining) {
    }

    public ClusterMap {
        members = members.stream().sorted(Comparator.comparing(Entry::nodeId)).toList();
    }

    /** Members a new request may go to: not draining; healthy ones first, suspected ones only if nothing else is left. */
    public List<Entry> usable() {
        List<Entry> healthy = members.stream().filter(e -> !e.draining() && !e.suspect()).toList();
        return healthy.isEmpty() ? members.stream().filter(e -> !e.draining()).toList() : healthy;
    }

    /**
     * Picks a member by the power of two choices: two at random, the less loaded wins, preferring the client's zone. Spreads load nearly as
     * well as asking everyone, without herding every client onto the one idle server.
     */
    public Entry choose(Random rng, String preferredZone) {
        List<Entry> all = usable();
        if (all.isEmpty()) {
            throw new ClusterException("no usable member in the cluster map (epoch " + epoch + ")");
        }
        List<Entry> local = preferredZone == null ? all : all.stream().filter(e -> preferredZone.equals(e.zone())).toList();
        List<Entry> pool = local.isEmpty() ? all : local;
        Entry a = pool.get(rng.nextInt(pool.size()));
        Entry b = pool.get(rng.nextInt(pool.size()));
        return a.load() <= b.load() ? a : b;
    }
}
