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
    private final com.ash.suci.persistence.PgEditionKeys keys;
    private volatile boolean joined;
    private volatile boolean ready;
    private volatile java.util.List<String> keyProblems = java.util.List.of();

    public NodeLifecycle(SuciConfig config, Cluster cluster, DataSource ds, com.ash.suci.persistence.PgEditionKeys keys) {
        this.config = config;
        this.cluster = cluster;
        this.ds = ds;
        this.keys = keys;
    }

    /**
     * Whether this node holds every master key the catalogue's rings were made with: a node that would wrap keys no other node can
     * open (or cannot open theirs) stays out of the cluster map until it does. Checked on joining and on every heartbeat.
     */
    public java.util.List<String> keyProblems() {
        try {
            keyProblems = keys.masterKeyProblems();
        } catch (RuntimeException e) {
            keyProblems = java.util.List.of("cannot check the master keys: " + e.getMessage());
        }
        return keyProblems;
    }

    private boolean evaluate() {
        boolean now = schemaReady() && keyProblems().isEmpty();
        if (!now && !keyProblems.isEmpty() && (ready || !joined)) {
            keyProblems.forEach(p -> LOG.error("Not ready: {}", p));
        }
        return now;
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
        boolean ready = evaluate();
        joined = true;
        this.ready = ready;
        cluster.ready(config.node().id(), ready);
        LOG.info("node {} joined the cluster at {}; ready: {}", config.node().id(), config.node().address(), ready);
    }

    @Scheduled(fixedDelayString = "#{@suciConfig.cluster().heartbeatSeconds() * 1000}")
    public void beat() {
        if (joined && !cluster.heartbeat(config.node().id())) {
            LOG.warn("node {} was reaped by the cluster; joining again", config.node().id());
            join();
            return;
        }
        if (joined) {
            boolean now = evaluate();
            if (now != ready) {
                ready = now;
                cluster.ready(config.node().id(), now);
                LOG.info("node {} is {} ready", config.node().id(), now ? "now" : "no longer");
            }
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
