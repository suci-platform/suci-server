// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.diff;

import com.ash.suci.diff.DiffFollower;
import com.ash.suci.diff.DiffJob;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives the diff's background work:
 *
 * <ul>
 * <li><b>The follower</b>, every second, under its lease: asks for (previous, new) for each Edition published or released.</li>
 * <li><b>{@code diff.compute}</b>: each node works one job at a time, on a thread of its own at low priority, so a large pair holds up no
 * other scheduled work; it keeps claiming while there is work. Any node may run a job: the claim is the fence.</li>
 * </ul>
 * Nothing here logs a card, a count or a sentence of an Edition.
 */
@Component
public class DiffWorkers implements DisposableBean {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(DiffWorkers.class);
    /** Long enough for the largest pair under the caps; a node that dies hands the job over when it runs out. */
    static final Duration CLAIM = Duration.ofMinutes(15);
    static final int MOST_A_TURN = 50;

    private final DiffFollower follower;
    private final DiffJob job;
    private final AtomicBoolean working = new AtomicBoolean();
    private final ExecutorService thread = Executors.newSingleThreadExecutor(r -> {
        Thread t = Thread.ofPlatform().name("suci-diff-compute").daemon().unstarted(r);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    public DiffWorkers(DiffFollower follower, DiffJob job) {
        this.follower = follower;
        this.job = job;
    }

    @Scheduled(initialDelayString = "${suci.diff.follow-millis:1000}", fixedDelayString = "${suci.diff.follow-millis:1000}")
    public void follow() {
        try {
            follower.runOnce();
        } catch (RuntimeException e) {
            LOG.warn("Diff: the publish follower failed and will run again: {}", e.getMessage());
        }
    }

    @Scheduled(initialDelayString = "${suci.diff.compute-millis:1000}", fixedDelayString = "${suci.diff.compute-millis:1000}")
    public void poll() {
        if (!working.compareAndSet(false, true)) {
            return;
        }
        try {
            thread.execute(this::work);
        } catch (RuntimeException e) {
            working.set(false);
            LOG.warn("Diff: the compute worker could not start and will be tried again: {}", e.getMessage());
        }
    }

    private void work() {
        try {
            for (int i = 0; i < MOST_A_TURN && !Thread.currentThread().isInterrupted(); i++) {
                Optional<DiffJob.Claim> claim = job.claim(CLAIM);
                if (claim.isEmpty()) {
                    return;
                }
                try {
                    if (job.run(claim.get()) == DiffJob.Outcome.FENCED) {
                        LOG.info("Diff: a comparison was taken over by another node");
                    }
                } catch (RuntimeException e) {
                    LOG.warn("Diff: a comparison failed and will be tried again: {}", e.getMessage());
                    try {
                        job.failed(claim.get(), "The comparison failed and will be tried again.");
                    } catch (RuntimeException again) {
                        // the claim runs out and the job returns to the queue by itself
                    }
                }
            }
        } catch (RuntimeException e) {
            LOG.warn("Diff: looking for comparisons failed and will be tried again: {}", e.getMessage());
        } finally {
            working.set(false);
        }
    }

    @Override
    public void destroy() {
        thread.shutdownNow();
        follower.stop();
    }
}
