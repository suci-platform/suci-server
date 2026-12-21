// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.persistence.PgReindex;
import com.ash.suci.persistence.PgShredVacuum;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Finds what the search index lacks and what it should have lost: queues Editions with missing or outdated passages, or without vectors while this
 * node names an embedding worker ({@link PgReindex#sweep}), and vacuums after passages were deleted for good ({@link PgShredVacuum}).
 */
@Component
public class ReindexSweeper {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ReindexSweeper.class);
    /** Pieces of such work open at once: enough for a minute, and few enough that the queue stays small. */
    private static final int MOST = 500;
    private final DataSource ds;
    private final boolean vectors;
    private final AtomicBoolean vacuuming = new AtomicBoolean();

    public ReindexSweeper(DataSource ds, ObjectProvider<EmbedJob> embed) {
        this.ds = ds;
        this.vectors = embed.getIfAvailable() != null;
    }

    @Scheduled(initialDelayString = "${suci.search.reindex-sweep-seconds:60}000", fixedDelayString = "${suci.search.reindex-sweep-seconds:60}000")
    public void sweep() {
        try {
            int queued = PgReindex.sweep(ds, IndexStep.VERSION, vectors, MOST);
            if (queued > 0) {
                LOG.info("Search: {} Editions queued to be indexed again or get their vectors", queued);
            }
        } catch (SQLException e) {
            LOG.warn("Search: the re-index sweep failed: {}", e.getMessage());
        }
    }

    /** On a thread of its own: a vacuum of a large index takes long, and the scheduler has other work. */
    @Scheduled(initialDelayString = "${suci.search.vacuum-seconds:30}000", fixedDelayString = "${suci.search.vacuum-seconds:30}000")
    public void vacuum() {
        if (vacuuming.compareAndSet(false, true)) {
            Thread.ofVirtual().name("suci-shred-vacuum").start(() -> {
                try {
                    int answered = PgShredVacuum.run(ds);
                    if (answered > 0) {
                        LOG.info("Search: vacuumed after {} deletions of passages", answered);
                    }
                } catch (SQLException | RuntimeException e) {
                    LOG.warn("Search: the vacuum after a shred failed and will be tried again: {}", e.getMessage());
                } finally {
                    vacuuming.set(false);
                }
            });
        }
    }
}
