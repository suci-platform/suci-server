// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * One row of {@code ripple_runs}: the run for one published Edition that has a previous one. {@code withheld} and {@code truncated} are for
 * {@code ripple.oversee} alone: {@link #toString()} leaves them out, so neither reaches a log line, an audit line or a page by accident.
 *
 * @param diff     the diff from the previous Edition to this one, or null (not made yet, or taken away by a shred)
 * @param withheld how many edges a read boundary kept from becoming tasks
 */
public record RippleRun(UUID run, UUID card, UUID previousCard, UUID diff, long logPosition, RunState state, boolean truncated, int withheld,
        Instant startedAt, Instant finishedAt) {

    public RippleRun {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(card, "card");
        Objects.requireNonNull(previousCard, "previousCard");
        Objects.requireNonNull(state, "state");
        if (card.equals(previousCard)) {
            throw new IllegalArgumentException("A ripple runs from an earlier Edition.");
        }
        if (logPosition <= 0 || withheld < 0) {
            throw new IllegalArgumentException("A run's log position is positive and its withheld count not negative.");
        }
        if (state != RunState.DONE && (withheld != 0 || truncated)) {
            throw new IllegalArgumentException("Only a finished run has counted what it withheld.");
        }
    }

    @Override
    public String toString() {
        return "RippleRun[" + run + ", card=" + card + ", previous=" + previousCard + ", " + state + "]";
    }
}
