// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.lens;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.graph.lens.GraphLens;
import com.ash.suci.graph.lens.LensOptions;
import com.ash.suci.graph.spi.LensRouter;
import com.ash.suci.persistence.epoch.PgEpochClock;
import com.ash.suci.persistence.epoch.VisibleNow;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The Graph Lens (Sprint 10, §4). Off by default ({@code suci.graph.lens.enabled=false}): every graph query then runs in SQL. It runs only
 * over Sūci's own PostgreSQL store, whose tables it copies; with another graph provider it stays off.
 */
@Configuration
public class LensConfiguration {

    @Bean
    LensRouter lensRouter(@Value("${suci.graph.lens.enabled:false}") boolean enabled, @Value("${suci.graph.lens.max-memory-mb:2048}") long maxMemoryMb,
            @Value("${suci.graph.lens.build-threads:2}") int buildThreads, DataSource ds, PgEpochClock clock, VisibleNow visible, SuciConfig config) {
        if (!enabled || !SuciConfig.Graph.DEFAULT_PROVIDER.equals(config.graph().provider())) {
            return LensRouter.SQL_ONLY;
        }
        LensOptions o = LensOptions.DEFAULTS.withMaxMemoryMb(maxMemoryMb);
        o = new LensOptions(o.maxMemoryMb(), o.maxLag(), o.poll(), Math.max(1, buildThreads), o.compactRatio(), o.compactFloor());
        return new GraphLens(ds, clock, visible, o).start();
    }

    /**
     * What the unauthenticated {@code /api/v1/health/ready} says of the Lens: off, or its state, why it is not answering, and its ceiling.
     * Nothing that moves with the data: sizes, positions and counters are for administrators ({@link #details}).
     */
    public static Map<String, Object> health(LensRouter router) {
        if (router instanceof GraphLens lens) {
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("enabled", true);
            h.putAll(lens.publicHealth());
            return h;
        }
        return Map.of("enabled", false);
    }

    /** Everything the Lens reports, for {@code GET /api/v1/admin/graph-lens} (administrators only). */
    public static Map<String, Object> details(LensRouter router) {
        if (router instanceof GraphLens lens) {
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("enabled", true);
            h.putAll(lens.health());
            return h;
        }
        return Map.of("enabled", false);
    }
}
