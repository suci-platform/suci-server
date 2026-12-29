// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.config.SuciConfig;
import java.time.Duration;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Wires the relay. With the default provider (postgres, written in the catalogue's transaction) the relay does nothing; with any other
 * provider it feeds the store from the graph outbox, through the node's one store instance (GraphStores, Sprint 12): the store the Dock's
 * registry and the query surface use, opened on first use.
 */
@Configuration
class GraphOutboxRelayConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(GraphOutboxRelayConfiguration.class);

    @Bean
    GraphOutboxRelay graphOutboxRelay(SuciConfig config, DataSource ds, Cluster cluster, GraphStores stores) {
        return new GraphOutboxRelay(ds, cluster, stores::relayWriter, stores::relayPosition, config.graph().provider(), config.node().id(), 500, Duration.ofSeconds(30));
    }

    /** Whether a shred has reached the store: against the store's own position (the PostgreSQL store: always, in the shred's transaction). */
    @Bean
    GraphShreds graphShreds(DataSource ds, GraphStores stores) {
        return new GraphShreds(ds, stores::relayPosition);
    }

    @Bean
    Ticker graphOutboxRelayTicker(GraphOutboxRelay relay) {
        return new Ticker(relay);
    }

    static final class Ticker {
        private final GraphOutboxRelay relay;

        Ticker(GraphOutboxRelay relay) {
            this.relay = relay;
        }

        @Scheduled(fixedDelay = 1000)
        void tick() {
            if (!relay.enabled()) {
                return;
            }
            try {
                GraphOutboxRelay.Run r = relay.runOnce();
                if (r.applied() > 0) {
                    LOG.debug("graph relay applied {} changes, position {}", r.applied(), r.position());
                }
            } catch (RuntimeException e) {
                LOG.warn("graph relay failed, will retry: {}", e.getMessage());
            }
        }

        @EventListener(ContextClosedEvent.class)
        void stop() {
            relay.stop();
        }
    }
}
