// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import com.ash.suci.app.models.ModelHeld;
import com.ash.suci.persistence.PgDock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * This node's share of the Dock's work: a few virtual threads that claim steps from the shared queue (any node takes any step; a step a
 * stopped node had claimed returns to the queue when its claim runs out). They wake at once when this node queues work, and otherwise
 * look every {@code poll}. A failed step is retried with growing pauses up to {@code maxAttempts}; a step that can never succeed (the
 * Edition fails its checks) fails the acquisition at once. The background jobs (vectors, indexing again) have {@code background} threads of
 * their own: however many wait, a new document finds the workers free.
 */
public final class DockWorkers implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(DockWorkers.class);

    private final DockService dock;
    private final int workers;
    private final int background;
    private final Duration poll;
    private final Duration lease;
    private final int maxAttempts;
    private final Semaphore wake = new Semaphore(0);
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running;

    public DockWorkers(DockService dock, int workers, int background, Duration poll, Duration lease, int maxAttempts) {
        this.dock = dock;
        this.workers = workers;
        this.background = background;
        this.poll = poll;
        this.lease = lease;
        this.maxAttempts = maxAttempts;
        dock.onQueued(() -> wake.release(workers + background));
    }

    @Override
    public synchronized void start() {
        if (running || workers < 1) {
            return;
        }
        running = true;
        for (int i = 0; i < workers; i++) {
            threads.add(Thread.ofVirtual().name("suci-dock-" + i).start(() -> loop(false)));
        }
        for (int i = 0; i < background; i++) {
            threads.add(Thread.ofVirtual().name("suci-dock-background-" + i).start(() -> loop(true)));
        }
        LOG.info("Receiving Dock: {} workers and {} background workers on this node", workers, background);
    }

    private void loop(boolean behind) {
        while (running) {
            try {
                var work = dock.store().claim(dock.nodeId(), lease, behind ? dock.backgroundKinds() : dock.kinds(), behind);
                if (work.isEmpty()) {
                    wake.tryAcquire(poll.toMillis(), TimeUnit.MILLISECONDS);
                    continue;
                }
                runOne(work.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                if (running) {
                    LOG.warn("Receiving Dock: the work queue could not be read: {}", e.getMessage());
                    sleep(poll);
                }
            }
        }
    }

    private void runOne(PgDock.Work work) {
        if (!PgDock.KIND.equals(work.kind())) {
            runJob(work);
            return;
        }
        String step = "?";
        UUID acquisition = null;
        try {
            var p = DockService.parse(work.payloadJson());
            step = p.path("step").asText();
            acquisition = UUID.fromString(p.path("acquisition").asText());
            dock.run(work);
        } catch (PgDock.LostClaim e) {
            LOG.info("Receiving Dock: {}", e.getMessage());
        } catch (DockService.Permanent e) {
            if (acquisition != null) {
                dock.store().failed(work, dock.nodeId(), acquisition, step, e.getMessage(), false, Duration.ZERO);
            }
        } catch (RuntimeException e) {
            var held = ModelHeld.find(e);
            if (held.isPresent() && acquisition != null) {
                dock.store().held(work, dock.nodeId(), acquisition, step, held.get().getMessage(), held.get().retryAfter());
                return;
            }
            LOG.warn("Receiving Dock: step {} of {} failed (attempt {}): {}", step, acquisition, work.attempts(), e.toString());
            if (acquisition != null) {
                boolean again = work.attempts() < maxAttempts;
                dock.store().failed(work, dock.nodeId(), acquisition, step, e.getMessage() == null ? e.toString() : e.getMessage(), again,
                        Duration.ofSeconds(Math.min(60, 2L << Math.min(work.attempts(), 5))));
            }
        }
    }

    /** An after-publish job: retried with the same pauses as a step; a failure never touches the Edition or its acquisition. */
    private void runJob(PgDock.Work work) {
        try {
            dock.runJob(work);
        } catch (PgDock.LostClaim e) {
            LOG.info("Receiving Dock: {}", e.getMessage());
        } catch (DockService.Permanent e) {
            dock.store().jobFailed(work, dock.nodeId(), e.getMessage(), false, Duration.ZERO);
        } catch (RuntimeException e) {
            var held = ModelHeld.find(e);
            if (held.isPresent()) {
                dock.store().held(work, dock.nodeId(), null, null, held.get().getMessage(), held.get().retryAfter());
                return;
            }
            LOG.warn("Receiving Dock: job {} {} failed (attempt {}): {}", work.kind(), work.id(), work.attempts(), e.toString());
            dock.store().jobFailed(work, dock.nodeId(), e.getMessage() == null ? e.toString() : e.getMessage(), work.attempts() < maxAttempts,
                    Duration.ofSeconds(Math.min(60, 2L << Math.min(work.attempts(), 5))));
        }
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        threads.forEach(Thread::interrupt);
        for (Thread t : threads) {
            try {
                t.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        threads.clear();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
