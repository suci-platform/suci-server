// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.app.NodeLifecycle;
import com.ash.suci.app.profile.StartChecks;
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
    private final StartChecks checks;
    private final com.ash.suci.graph.spi.LensRouter lens;

    public HealthController(NodeLifecycle node, SuciConfig config, StartChecks checks, com.ash.suci.graph.spi.LensRouter lens) {
        this.node = node;
        this.config = config;
        this.checks = checks;
        this.lens = lens;
    }

    @GetMapping("/live")
    public Map<String, Object> live() {
        return Map.of("status", "UP", "node", config.node().id());
    }

    @GetMapping("/ready")
    public ResponseEntity<Map<String, Object>> ready() {
        boolean schema = node.schemaReady();
        java.util.List<String> keys = schema ? node.keyProblems() : java.util.List.of();
        boolean ok = schema && keys.isEmpty();
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("status", ok ? "UP" : "DOWN");
        body.put("node", config.node().id());
        body.put("schema", schema ? "ok" : "mismatch or unreachable");
        body.put("keys", keys.isEmpty() ? "ok" : keys);
        // reported, never DOWN: without the Lens every graph query runs in SQL (Sprint 10, §4)
        body.put("graphLens", com.ash.suci.app.lens.LensConfiguration.health(lens));
        java.util.List<String> warnings = checks.productionProblems();
        if (!warnings.isEmpty()) {
            body.put("warnings", warnings);          // reported, not DOWN: the node serves, but production should not run so
        }
        return ResponseEntity.status(ok ? 200 : 503).body(body);
    }
}
