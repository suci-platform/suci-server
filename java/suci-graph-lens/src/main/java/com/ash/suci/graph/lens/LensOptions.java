// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.lens;

import java.time.Duration;

/**
 * How the Lens runs.
 *
 * @param maxMemoryMb     the ceiling on what the snapshot and its overlay hold; above it the Lens disables itself (default 2048)
 * @param maxLag          the Lens answers only while it caught up with the outbox less than this long ago (2 s)
 * @param poll            how often the outbox is read when no notification comes
 * @param buildThreads    connections that copy the statements in parallel at a build
 * @param compactRatio    the overlay is folded into a new snapshot once it holds this share of the snapshot's edges (0.05)
 * @param compactFloor    and at least this many edges, so a small Lens is not rebuilt for every change
 * @param workBudget      the steps one read may take (a step: a graph run opened or skipped, an edge read); past it the read goes to SQL
 */
public record LensOptions(long maxMemoryMb, Duration maxLag, Duration poll, int buildThreads, double compactRatio, long compactFloor, long workBudget) {

    public static final LensOptions DEFAULTS = new LensOptions(2048, Duration.ofSeconds(2), Duration.ofMillis(100), 2, 0.05, 10_000, 1_000_000);

    public LensOptions {
        if (maxMemoryMb < 1 || buildThreads < 1 || compactRatio <= 0 || compactFloor < 0 || workBudget < 1) {
            throw new IllegalArgumentException("Lens options out of range");
        }
    }

    public LensOptions(long maxMemoryMb, Duration maxLag, Duration poll, int buildThreads, double compactRatio, long compactFloor) {
        this(maxMemoryMb, maxLag, poll, buildThreads, compactRatio, compactFloor, 1_000_000);
    }

    public LensOptions withMaxMemoryMb(long mb) {
        return new LensOptions(mb, maxLag, poll, buildThreads, compactRatio, compactFloor, workBudget);
    }

    public LensOptions withCompaction(double ratio, long floor) {
        return new LensOptions(maxMemoryMb, maxLag, poll, buildThreads, ratio, floor, workBudget);
    }

    public LensOptions withPoll(Duration p) {
        return new LensOptions(maxMemoryMb, maxLag, p, buildThreads, compactRatio, compactFloor, workBudget);
    }

    public LensOptions withMaxLag(Duration lag) {
        return new LensOptions(maxMemoryMb, lag, poll, buildThreads, compactRatio, compactFloor, workBudget);
    }

    public LensOptions withBuildThreads(int threads) {
        return new LensOptions(maxMemoryMb, maxLag, poll, threads, compactRatio, compactFloor, workBudget);
    }

    public LensOptions withWorkBudget(long steps) {
        return new LensOptions(maxMemoryMb, maxLag, poll, buildThreads, compactRatio, compactFloor, steps);
    }
}
