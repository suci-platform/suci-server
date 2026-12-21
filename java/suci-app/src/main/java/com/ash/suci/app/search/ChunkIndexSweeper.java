// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.persistence.PgChunks;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Refreshes readers' search copy where a window opened or shut (every other change refreshes it in its own transaction). Any node may do it.
 * Late, it hides and never shows: a passage past its {@code window_to} is not searched.
 */
@Component
public class ChunkIndexSweeper {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ChunkIndexSweeper.class);
    private static final int BATCH = 200;
    private final DataSource ds;

    public ChunkIndexSweeper(DataSource ds) {
        this.ds = ds;
    }

    @Scheduled(initialDelayString = "${suci.search.sweep-seconds:5}000", fixedDelayString = "${suci.search.sweep-seconds:5}000")
    public void sweep() {
        try {
            int done;
            do {
                done = PgChunks.sweep(ds, BATCH);
            } while (done == BATCH);
        } catch (SQLException e) {
            LOG.warn("Search: the window sweep failed: {}", e.getMessage());
        }
    }
}
