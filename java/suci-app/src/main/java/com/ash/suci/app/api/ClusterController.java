// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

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

    private final ClusterView view;

    public ClusterController(ClusterView view) {
        this.view = view;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> map() {
        ClusterView.Snapshot now = view.now();
        List<Map<String, Object>> members = now.members().stream().map(m -> Map.<String, Object>of("node_id", m.nodeId(), "address", m.address(),
                "version", m.version(), "suspect", false, "draining", false)).toList();
        return ResponseEntity.ok().header("Suci-Cluster-Epoch", Long.toString(now.epoch())).body(Map.of("epoch", now.epoch(), "members", members));
    }
}
