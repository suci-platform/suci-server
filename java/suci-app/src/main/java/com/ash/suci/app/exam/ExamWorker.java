// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.exam;

import com.ash.suci.core.config.SuciConfig;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The {@code exam.run} work: each node runs at most one exam at a time, on a thread of its own, so a Tier 3 exam of an hour holds up no
 * other scheduled work. The claim is renewed while the exam runs; a node that dies leaves it to run out, and another node takes the run.
 */
@Component
public class ExamWorker implements DisposableBean {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ExamWorker.class);
    static final Duration LEASE = Duration.ofMinutes(5);

    private final ExamRuns runs;
    private final ExamService service;
    private final String node;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final ExecutorService thread = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("suci-exam").daemon().factory());

    public ExamWorker(ExamRuns runs, ExamService service, SuciConfig config) {
        this.runs = runs;
        this.service = service;
        this.node = config.node().id();
    }

    @Scheduled(initialDelayString = "${suci.exam.poll-seconds:5}000", fixedDelayString = "${suci.exam.poll-seconds:5}000")
    public void poll() {
        if (!busy.compareAndSet(false, true)) {
            return;
        }
        try {
            Optional<ExamRuns.Claim> claim = runs.claim(node, LEASE);
            if (claim.isEmpty()) {
                busy.set(false);
                return;
            }
            thread.execute(() -> run(claim.get()));
        } catch (RuntimeException e) {
            busy.set(false);
            LOG.warn("Library Exam: looking for queued runs failed and will be tried again: {}", e.getMessage());
        }
    }

    private void run(ExamRuns.Claim claim) {
        Thread keeper = Thread.ofVirtual().name("suci-exam-lease").start(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    Thread.sleep(LEASE.toMillis() / 3);
                    runs.extend(claim, node, LEASE);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                LOG.warn("Library Exam: the claim of run {} could not be renewed: {}", claim.runId(), e.getMessage());
            }
        });
        try {
            LOG.info("Library Exam: run {} started", claim.runId());
            service.run(claim, node);
            LOG.info("Library Exam: run {} finished", claim.runId());
        } finally {
            keeper.interrupt();
            busy.set(false);
        }
    }

    @Override
    public void destroy() {
        thread.shutdownNow();
    }
}
