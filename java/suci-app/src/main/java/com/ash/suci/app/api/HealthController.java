// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.app.NodeLifecycle;
import com.ash.suci.core.config.SuciConfig;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Liveness (the process answers) and readiness (the database answers with the schema this build expects), for load balancers and the console. */
@RestController
@RequestMapping("/api/v1/health")
public class HealthController {

    private final NodeLifecycle node;
    private final SuciConfig config;

    public HealthController(NodeLifecycle node, SuciConfig config) {
        this.node = node;
        this.config = config;
    }

    @GetMapping("/live")
    public Map<String, Object> live() {
        return Map.of("status", "UP", "node", config.node().id());
    }

    @GetMapping("/ready")
    public ResponseEntity<Map<String, Object>> ready() {
        boolean ok = node.schemaReady();
        return ResponseEntity.status(ok ? 200 : 503).body(Map.of("status", ok ? "UP" : "DOWN", "node", config.node().id(), "schema", ok ? "ok" : "mismatch or unreachable"));
    }
}
