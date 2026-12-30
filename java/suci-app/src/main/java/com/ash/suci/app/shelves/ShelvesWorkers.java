// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.shelves;

import com.ash.suci.shelves.RuleSql;
import com.ash.suci.shelves.ShelfBackfill;
import com.ash.suci.shelves.ShelfExpiry;
import com.ash.suci.shelves.ShelfMatcher;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives the Shelves background work:
 *
 * <ul>
 * <li><b>The matcher</b>, every second, under its lease (one node at a time).</li>
 * <li><b>The backfill</b>: each node runs at most one at a time, on a thread of its own at low priority, so a backfill of a million cards
 * holds up no other scheduled work; it pauses between batches while the Dock has steps waiting, so it runs below the Dock. The installation
 * runs at most {@link ShelfBackfill#MAX_RUNNING} at once.</li>
 * <li><b>Study Table expiry</b>: the queued {@code shelf.expire} rows that are due, and a sweep beside them.</li>
 * <li><b>Recompiles tried again</b>: the {@code shelf.recompile} rows a failed ontology recompile left.</li>
 * </ul>
 *
 * Nothing here logs a match count or a backfill's progress.
 */
@Component
public class ShelvesWorkers implements DisposableBean {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ShelvesWorkers.class);
    static final Duration BACKFILL_CLAIM = Duration.ofMinutes(2), EXPIRE_CLAIM = Duration.ofMinutes(1);
    /** The pause between backfill batches while the Dock has steps waiting. */
    static final long DOCK_PAUSE_MS = 250;

    private final ShelfMatcher matcher;
    private final ShelfBackfill backfill;
    private final ShelfExpiry expiry;
    private final AtomicBoolean backfilling = new AtomicBoolean();
    private final ExecutorService thread = Executors.newSingleThreadExecutor(r -> {
        Thread t = Thread.ofPlatform().name("suci-shelf-backfill").daemon().unstarted(r);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    public ShelvesWorkers(ShelfMatcher matcher, ShelfBackfill backfill, ShelfExpiry expiry) {
        this.matcher = matcher;
        this.backfill = backfill;
        this.expiry = expiry;
    }

    @Scheduled(initialDelayString = "${suci.shelves.matcher-millis:1000}", fixedDelayString = "${suci.shelves.matcher-millis:1000}")
    public void match() {
        try {
            matcher.runOnce();
        } catch (RuntimeException e) {
            LOG.warn("Shelves: the matcher failed and will run again: {}", e.getMessage());
        }
    }

    @Scheduled(initialDelayString = "${suci.shelves.backfill-millis:2000}", fixedDelayString = "${suci.shelves.backfill-millis:2000}")
    public void pollBackfill() {
        if (!backfilling.compareAndSet(false, true)) {
            return;
        }
        try {
            Optional<ShelfBackfill.Claim> claim = backfill.claim(BACKFILL_CLAIM);
            if (claim.isEmpty()) {
                backfilling.set(false);
                return;
            }
            thread.execute(() -> runBackfill(claim.get()));
        } catch (RuntimeException e) {
            backfilling.set(false);
            LOG.warn("Shelves: looking for backfills failed and will be tried again: {}", e.getMessage());
        }
    }

    private void runBackfill(ShelfBackfill.Claim claim) {
        try {
            RuleSql.Compiled rule = backfill.compile(claim);
            ShelfBackfill.Outcome o;
            do {
                o = backfill.batch(claim, rule, BACKFILL_CLAIM);
                if (o == ShelfBackfill.Outcome.MORE && backfill.dockWaiting()) {
                    Thread.sleep(DOCK_PAUSE_MS);
                }
            } while (o == ShelfBackfill.Outcome.MORE && !Thread.currentThread().isInterrupted());
            if (o == ShelfBackfill.Outcome.FENCED) {
                LOG.info("Shelves: the backfill of shelf {} version {} was taken over by another node", claim.shelf(), claim.version());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            LOG.warn("Shelves: the backfill of shelf {} version {} failed and will be tried again: {}", claim.shelf(), claim.version(), e.getMessage());
            try {
                backfill.failed(claim, "The backfill failed and will be tried again.");
            } catch (RuntimeException again) {
                // the claim runs out and the work returns to the queue by itself
            }
        } finally {
            backfilling.set(false);
        }
    }

    @Scheduled(initialDelayString = "${suci.shelves.expire-seconds:30}000", fixedDelayString = "${suci.shelves.expire-seconds:30}000")
    public void expire() {
        try {
            expiry.runDue(100, EXPIRE_CLAIM);
        } catch (RuntimeException e) {
            LOG.warn("Shelves: the Study Table expiry failed and will run again: {}", e.getMessage());
        }
    }

    @Scheduled(initialDelayString = "${suci.shelves.recompile-seconds:30}000", fixedDelayString = "${suci.shelves.recompile-seconds:30}000")
    public void retryRecompiles() {
        try {
            matcher.retryRecompiles(100);
        } catch (RuntimeException e) {
            LOG.warn("Shelves: trying the failed recompiles again failed and will run again: {}", e.getMessage());
        }
    }

    @Scheduled(initialDelayString = "${suci.shelves.expire-sweep-seconds:300}000", fixedDelayString = "${suci.shelves.expire-sweep-seconds:300}000")
    public void expireSweep() {
        try {
            expiry.sweep();
        } catch (RuntimeException e) {
            LOG.warn("Shelves: the Study Table sweep failed and will run again: {}", e.getMessage());
        }
    }

    @Override
    public void destroy() {
        thread.shutdownNow();
        matcher.stop();
    }
}
