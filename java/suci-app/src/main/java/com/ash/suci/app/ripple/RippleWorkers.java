// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.ripple;

import com.ash.suci.ripple.RippleMatcher;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives the ripple's background work:
 *
 * <ul>
 * <li><b>The matcher</b>, every second, under its lease: writes one run for each Edition published or released that has a previous one.</li>
 * <li><b>{@code ripple.run}</b>: each node works one run at a time, on a thread of its own at low priority, and keeps claiming while there is
 * work. Any node may work a run: the claim is the fence. A run waits for its diff and its passages, and is tried again later.</li>
 * </ul>
 * Nothing here logs a card, a dependent or a count.
 */
@Component
public class RippleWorkers implements DisposableBean {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RippleWorkers.class);
    static final int MOST_A_TURN = 50;

    private final RippleMatcher matcher;
    private final AtomicBoolean working = new AtomicBoolean();
    private final ExecutorService thread = Executors.newSingleThreadExecutor(r -> {
        Thread t = Thread.ofPlatform().name("suci-ripple-run").daemon().unstarted(r);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    public RippleWorkers(RippleMatcher matcher) {
        this.matcher = matcher;
    }

    @Scheduled(initialDelayString = "${suci.ripple.match-millis:1000}", fixedDelayString = "${suci.ripple.match-millis:1000}")
    public void follow() {
        try {
            matcher.follow();
        } catch (RuntimeException e) {
            LOG.warn("Ripple: the matcher failed and will run again: {}", e.getClass().getSimpleName());
        }
    }

    @Scheduled(initialDelayString = "${suci.ripple.run-millis:1000}", fixedDelayString = "${suci.ripple.run-millis:1000}")
    public void poll() {
        if (!working.compareAndSet(false, true)) {
            return;
        }
        try {
            thread.execute(this::work);
        } catch (RuntimeException e) {
            working.set(false);
            LOG.warn("Ripple: the run worker could not start and will be tried again: {}", e.getClass().getSimpleName());
        }
    }

    private void work() {
        try {
            for (int i = 0; i < MOST_A_TURN && !Thread.currentThread().isInterrupted(); i++) {
                if (!matcher.runOne()) {
                    return;
                }
            }
        } catch (RuntimeException e) {
            LOG.warn("Ripple: a run failed and will be tried again: {}", e.getClass().getSimpleName());
        } finally {
            working.set(false);
        }
    }

    @Override
    public void destroy() {
        thread.shutdownNow();
        matcher.stop();
    }
}
