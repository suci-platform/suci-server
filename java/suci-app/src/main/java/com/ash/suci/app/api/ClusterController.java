// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.cluster.Member;
import com.ash.suci.core.config.SuciConfig;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The cluster map the console uses to find, balance and fail over between servers (ADR-022): the live, ready members and an epoch that
 * changes whenever membership changes. Every answer also carries {@code Suci-Cluster-Epoch}, so a console learns of a change at once.
 */
@RestController
@RequestMapping("/api/v1/cluster")
public class ClusterController {

    private final Cluster cluster;
    private final Duration stale;

    public ClusterController(Cluster cluster, SuciConfig config) {
        this.cluster = cluster;
        this.stale = Duration.ofSeconds(3L * config.cluster().heartbeatSeconds());
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> map() {
        List<Member> live = cluster.live(stale).stream().filter(Member::ready).toList();
        long epoch = epoch(live);
        List<Map<String, Object>> members = live.stream().map(m -> Map.<String, Object>of("node_id", m.nodeId(), "address", m.address(),
                "version", m.version(), "suspect", false, "draining", false)).toList();
        return ResponseEntity.ok().header("Suci-Cluster-Epoch", Long.toString(epoch)).body(Map.of("epoch", epoch, "members", members));
    }

    /** Changes when a member joins, restarts or leaves: the newest start time, plus the count. */
    static long epoch(List<Member> live) {
        return live.stream().mapToLong(m -> m.startedAt().toEpochMilli()).max().orElse(0) + live.size();
    }
}
