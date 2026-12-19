// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.epoch;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * The cache epochs as one node sees them (Sprint 10, §3). The database bumps an epoch in the same transaction as any change it follows
 * (the {@code epochs_bump} triggers; the names and their tables are in {@code Epochs} in suci-persistence), and announces it on the
 * {@code suci_epoch} channel at commit.
 *
 * <p><b>The rule for every cache.</b> A request {@link #read reads} every epoch and the database's {@code now()} in one statement
 * <i>before</i> it computes or uses any cached value. A value it computes is tagged with that earlier reading, never a later one (a scope
 * computed before a revocation must not carry the epoch after it), and a cached value whose tag differs from the request's reading for any
 * epoch it depends on is discarded. Notifications only make a node learn sooner; a revocation never waits for one. While the listener is
 * disconnected, {@link #listening()} is false and every cache is bypassed (fail closed).
 */
public interface EpochClock {

    /**
     * Every epoch and the database's {@code now()}, read in one statement.
     *
     * @param epochs the epoch of each cache, by name
     * @param dbNow  the database's clock at the reading: validity windows are compared with this, never with the JVM's clock
     */
    record Reading(Map<String, Long> epochs, Instant dbNow) {
        public Reading {
            epochs = Map.copyOf(new TreeMap<>(epochs));
            Objects.requireNonNull(dbNow, "dbNow");
        }

        /** The epoch of {@code name}; a name the database does not have is an error, never a silent match. */
        public long epoch(String name) {
            Long e = epochs.get(name);
            if (e == null) {
                throw new IllegalArgumentException("there is no cache epoch " + name);
            }
            return e;
        }

        /** True when every one of {@code names} has the same epoch in both readings: a value tagged {@code tag} may be used now. */
        public boolean sameAs(Reading tag, Set<String> names) {
            for (String n : names) {
                if (epoch(n) != tag.epoch(n)) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Reads the epochs and the database's clock now (one round trip). */
    Reading read();

    /** False while the dedicated listener connection is down or reloading: callers then bypass every cache. */
    boolean listening();

    /** Called with an epoch's name each time a notification says it moved (a hint only: the reading decides). */
    void onBump(java.util.function.Consumer<String> listener);
}
