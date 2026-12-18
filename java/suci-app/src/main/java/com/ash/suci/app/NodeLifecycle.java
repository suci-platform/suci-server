// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.persistence.SchemaFile;
import java.sql.Connection;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * This node in the cluster: joins on start, is ready only when the database holds the schema it expects, beats every
 * {@code cluster.heartbeat-seconds}, and leaves on a clean stop (ADR-022).
 */
@Component
public class NodeLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(NodeLifecycle.class);
    private final SuciConfig config;
    private final Cluster cluster;
    private final DataSource ds;
    private volatile boolean joined;

    public NodeLifecycle(SuciConfig config, Cluster cluster, DataSource ds) {
        this.config = config;
        this.cluster = cluster;
        this.ds = ds;
    }

    /** Whether the database answers and holds the schema this build expects. */
    public boolean schemaReady() {
        try (Connection c = ds.getConnection()) {
            SchemaFile.check(c);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void join() {
        cluster.join(config.node().id(), config.node().address(), SuciApplication.class.getPackage().getImplementationVersion() == null
                ? "dev" : SuciApplication.class.getPackage().getImplementationVersion());
        joined = true;
        boolean ready = schemaReady();
        cluster.ready(config.node().id(), ready);
        LOG.info("node {} joined the cluster at {}; ready: {}", config.node().id(), config.node().address(), ready);
    }

    @Scheduled(fixedDelayString = "#{@suciConfig.cluster().heartbeatSeconds() * 1000}")
    public void beat() {
        if (joined && !cluster.heartbeat(config.node().id())) {
            LOG.warn("node {} was reaped by the cluster; joining again", config.node().id());
            join();
        }
    }

    @EventListener(ContextClosedEvent.class)
    public void leave() {
        if (joined) {
            joined = false;
            cluster.leave(config.node().id());
        }
    }
}
