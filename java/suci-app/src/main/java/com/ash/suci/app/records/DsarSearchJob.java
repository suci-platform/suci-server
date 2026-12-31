// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.records;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.records.privacy.PgDsarSearch;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs the DSAR search's queue (work kind {@code dsar.search}): every {@code suci.dsar.search-seconds}, this node claims ready jobs one at a
 * time (any node may; a claim not finished in time returns to the queue) and searches each case once; then closes the cases whose time ran
 * out. Logs a case id and a count at most, never anything of a subject. Keeps only final configuration.
 */
@Component
public class DsarSearchJob {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(DsarSearchJob.class);
    /** The most jobs one pass takes, so a long queue does not hold the scheduler's thread. */
    static final int MOST_PER_PASS = 20;

    private final PgDsarSearch search;
    private final String nodeId;

    public DsarSearchJob(PgDsarSearch search, SuciConfig config) {
        this.search = search;
        this.nodeId = config.node().id();
    }

    @Scheduled(initialDelayString = "PT${suci.dsar.search-first-seconds:30}S", fixedDelayString = "PT${suci.dsar.search-seconds:15}S")
    public void scheduled() {
        try {
            run();
        } catch (RuntimeException e) {
            LOG.warn("DSAR: the search queue failed and will run again ({})", e.getClass().getSimpleName());
        }
    }

    /** One pass: up to {@value #MOST_PER_PASS} jobs, then the expiry of cases; how many jobs it ran. */
    public int run() {
        int ran = 0;
        while (ran < MOST_PER_PASS && search.work(nodeId)) {
            ran++;
        }
        search.expire();
        return ran;
    }
}
