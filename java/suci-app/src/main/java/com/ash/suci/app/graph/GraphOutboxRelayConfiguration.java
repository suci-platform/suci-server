// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.graph.spi.GraphProviders;
import com.ash.suci.graph.spi.GraphStore;
import java.nio.file.Path;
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
 * Wires the relay. With the default provider (postgres, written in the catalogue's transaction) no store is opened and the relay does
 * nothing; with any other provider the store is opened here and the relay feeds it from the graph outbox.
 */
@Configuration
class GraphOutboxRelayConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(GraphOutboxRelayConfiguration.class);

    @Bean(destroyMethod = "close")
    RelayStore graphRelayStore(SuciConfig config, DataSource ds) {
        SuciConfig.Graph g = config.graph();
        if ("postgres".equals(g.provider())) {
            return new RelayStore(null);
        }
        return new RelayStore(GraphProviders.named(g.provider(), g.pluginsDir() == null ? null : Path.of(g.pluginsDir())).open(g.options(), ds));
    }

    @Bean
    GraphOutboxRelay graphOutboxRelay(SuciConfig config, DataSource ds, Cluster cluster, RelayStore store) {
        return new GraphOutboxRelay(ds, cluster, store.store == null ? null : store.store.writer(), config.graph().provider(), config.node().id(), 500,
                Duration.ofSeconds(30));
    }

    static final class RelayStore implements AutoCloseable {
        final GraphStore store;

        RelayStore(GraphStore store) {
            this.store = store;
        }

        @Override
        public void close() {
            if (store != null) {
                store.close();
            }
        }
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
