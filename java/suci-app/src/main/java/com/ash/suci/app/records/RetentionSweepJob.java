// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.records;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.cluster.ClusterException;
import com.ash.suci.core.cluster.Lease;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.records.RecordsSettings;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.retention.PgRetentionSweep;
import java.time.Duration;
import java.util.Optional;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The retention sweep's schedule (work kind {@code retention.sweep}): every {@code suci.retention.sweep-minutes}, the node that holds (or
 * takes) the {@code retention-sweep} lease runs one pass with the lease's fencing token. A pass only makes disposition items and review
 * tasks; it destroys nothing. Keeps only final configuration.
 */
@Component
public class RetentionSweepJob {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RetentionSweepJob.class);

    private final PgRetentionSweep sweep;
    private final Cluster cluster;
    private final RecordsSettings settings;
    private final String nodeId;

    public RetentionSweepJob(PgRetentionSweep sweep, Cluster cluster, RecordsSettings settings, SuciConfig config) {
        this.sweep = sweep;
        this.cluster = cluster;
        this.settings = settings;
        this.nodeId = config.node().id();
    }

    @Scheduled(initialDelayString = "PT${suci.retention.sweep-first-seconds:60}S", fixedDelayString = "PT${suci.retention.sweep-minutes:60}M")
    public void scheduled() {
        try {
            int made = run();
            if (made > 0) {
                LOG.info("Retention: the sweep found {} Editions due for review", made);
            }
        } catch (RuntimeException e) {
            LOG.warn("Retention: the sweep failed and will run again: {}", e.getMessage());
        }
    }

    /** One pass if this node holds or takes the lease; how many items it made (0 when another node holds it). */
    public int run() {
        Optional<Lease> lease;
        try {
            // the lease outlives a pass by a margin, so a slow pass is not fenced halfway by its own lease running out
            lease = cluster.acquire(RecordsVocabulary.LEASE_RETENTION_SWEEP, nodeId, Duration.ofMinutes(settings.sweepMinutes() + 10L));
        } catch (ClusterException e) {
            return 0;
        }
        return lease.map(l -> sweep.sweep(l.fencingToken())).orElse(0);
    }
}
