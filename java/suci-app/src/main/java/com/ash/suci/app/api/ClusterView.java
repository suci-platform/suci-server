// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.cluster.Member;
import com.ash.suci.core.config.SuciConfig;
import java.time.Duration;
import java.util.List;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * This node's view of the live, ready members and its cluster epoch (ADR-022). The epoch only grows: when the set of members changes it
 * becomes the larger of the last epoch + 1 and the clock in milliseconds, so a console that keeps "the newest epoch seen" refreshes on a
 * departure as well as an arrival, whichever node tells it first. The view is read from the database at most once a second, so sending
 * the epoch on every answer ({@code Suci-Cluster-Epoch}) costs nothing.
 */
@Component
public class ClusterView {

    /** The live members and the epoch they were seen at. */
    public record Snapshot(long epoch, List<Member> members) {
    }

    private final Cluster cluster;
    private final Duration stale;
    private final LongSupplier clock;
    private Snapshot last = new Snapshot(0, List.of());
    private String lastSet = "";
    private boolean read;
    private long readAt;

    @Autowired
    public ClusterView(Cluster cluster, SuciConfig config) {
        this(cluster, Duration.ofSeconds(3L * config.cluster().heartbeatSeconds()), System::currentTimeMillis);
    }

    ClusterView(Cluster cluster, Duration stale, LongSupplier clock) {
        this.cluster = cluster;
        this.stale = stale;
        this.clock = clock;
    }

    /** The current view; at most one database read a second, shared by every request. */
    public synchronized Snapshot now() {
        long t = clock.getAsLong();
        if (!read || t - readAt >= 1000 || t < readAt) {      // first time, a second on, or the clock went back
            read = true;
            readAt = t;
            List<Member> live = cluster.live(stale).stream().filter(Member::ready).toList();
            String set = String.join(",", live.stream().map(m -> m.nodeId() + "@" + m.startedAt().toEpochMilli()).sorted().toList());
            last = new Snapshot(set.equals(lastSet) ? last.epoch() : Math.max(last.epoch() + 1, t), live);
            lastSet = set;
        }
        return last;
    }

    /** The epoch now, or 0 when the database cannot be read (the answer still goes out). */
    public long epoch() {
        try {
            return now().epoch();
        } catch (RuntimeException e) {
            return last.epoch();
        }
    }
}
