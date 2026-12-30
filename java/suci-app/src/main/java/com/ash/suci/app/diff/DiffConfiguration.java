// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.diff;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.diff.DiffFollower;
import com.ash.suci.diff.DiffJob;
import com.ash.suci.diff.DiffReader;
import com.ash.suci.diff.SemanticDiff1;
import com.ash.suci.diff.SideReader;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the Semantic Diff (S16 §1, §2): the reader of Editions, the job, the read door's pool and the publish follower. */
@Configuration
public class DiffConfiguration {

    /** The follower's lease: renewed every tick, so a node that dies hands it over within this. */
    static final Duration FOLLOWER_LEASE = Duration.ofSeconds(30);
    /** Pairs the read door works out at once, across the node; more wait their turn, and past the door's bound they are queued. */
    static final int INLINE_THREADS = 2;

    @Bean
    SideReader diffSideReader(EditionKeys keys, DataSource ds) {
        return new SideReader(new EditionUnsealer(keys), new ShaclSingleValued(ds));
    }

    @Bean
    DiffJob diffJob(DataSource ds, SideReader diffSideReader, SuciConfig config) {
        return new DiffJob(ds, SemanticDiff1.INSTANCE, diffSideReader, config.node().id());
    }

    /**
     * The read door's pool, held by a bean of its own type: an {@code ExecutorService} bean would be an {@code Executor} and switch off the
     * server's own task executor.
     */
    @Bean
    InlinePool diffInlinePool() {
        return new InlinePool(Executors.newFixedThreadPool(INLINE_THREADS, r -> Thread.ofPlatform().name("suci-diff-inline").daemon().unstarted(r)));
    }

    @Bean
    DiffReader diffReader(DataSource ds, DiffJob diffJob, SideReader diffSideReader, SuciConfig config, InlinePool diffInlinePool) {
        return new DiffReader(ds, diffJob, diffSideReader, config.node().id(), diffInlinePool.pool());
    }

    @Bean
    DiffFollower diffFollower(DataSource ds, Cluster cluster, SuciConfig config) {
        return new DiffFollower(ds, cluster, config.node().id(), FOLLOWER_LEASE);
    }

    /** The pool, stopped with the server (its running comparisons are interrupted). */
    record InlinePool(ExecutorService pool) implements DisposableBean {
        @Override
        public void destroy() {
            pool.shutdownNow();
        }
    }
}
