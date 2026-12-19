// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence.epoch;

import com.ash.suci.core.epoch.EpochClock;
import com.ash.suci.core.epoch.EpochClock.Reading;
import com.ash.suci.persistence.Epochs;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * A cache of values computed "now" from tables that bump epochs (Sprint 10, §3). The rule, from {@link EpochClock}:
 * <ul>
 *   <li>the caller passes a {@link Reading} taken <i>before</i> it computes or uses anything; a value computed on a miss is tagged with that
 *       reading, never a later one, so a value computed across a revocation carries the epoch before it and is thrown away at the next use;</li>
 *   <li>an entry is used only when every epoch it depends on is the same in the request's reading, the reading is not older than the
 *       entry's (a value computed later may already include a time boundary the request has not reached), and the database's {@code now()}
 *       is before the entry's {@code validUntil} (the next bitemporal boundary of whatever it was computed from);</li>
 *   <li>while the listener is down nothing is read from or written to the cache (fail closed).</li>
 * </ul>
 * Notifications only free memory sooner; the reading decides. As-of values are never put here: callers compute those directly.
 *
 * <p>Keys must not depend on data the caller cannot see (a principal, a node the caller named), so that whether an answer came from the
 * cache tells nothing about hidden rows.
 *
 * @param <K> the key
 * @param <V> the value (immutable)
 */
public final class EpochCache<K, V> {

    /** A value and the first instant (database clock) at which it may no longer hold; null: no boundary ahead. */
    public record Computed<V>(V value, Instant validUntil) {
    }

    private record Slot<V>(Reading tag, V value, Instant validUntil) {
    }

    private final String name;
    private final EpochClock clock;
    private final Set<String> dependsOn;
    private final Map<K, Slot<V>> entries;
    private volatile boolean controlSkipCheck;
    private long hits;
    private long misses;

    /**
     * @param dependsOn the epochs (names in {@link Epochs}) whose tables the value is computed from; a change of any of them discards it
     * @param maxEntries entries kept, least recently used dropped first
     */
    public EpochCache(String name, EpochClock clock, Set<String> dependsOn, int maxEntries) {
        this.name = Objects.requireNonNull(name, "name");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (dependsOn.isEmpty() || !Epochs.names().containsAll(dependsOn)) {
            throw new IllegalArgumentException("a cache depends on known epochs: " + dependsOn);
        }
        this.dependsOn = Set.copyOf(new TreeSet<>(dependsOn));
        this.entries = new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, Slot<V>> eldest) {
                return size() > maxEntries;
            }
        };
        clock.onBump(epoch -> {
            if (PgEpochClock.ALL.equals(epoch) || this.dependsOn.contains(epoch)) {
                clear();
            }
        });
    }

    public String name() {
        return name;
    }

    public Set<String> dependsOn() {
        return dependsOn;
    }

    /**
     * The value for {@code key} as of {@code reading}: the cached one if it still holds, else {@code compute}'s, which must compute it as of
     * {@code reading.dbNow()} and say until when it holds.
     */
    public V get(Reading reading, K key, Function<Reading, Computed<V>> compute) {
        if (!clock.listening()) {
            return compute.apply(reading).value();
        }
        Slot<V> e;
        synchronized (this) {
            e = entries.get(key);
            if (e != null && (controlSkipCheck || holds(e, reading))) {
                hits++;
                return e.value();
            }
            if (e != null && stale(e, reading)) {
                entries.remove(key);         // an older reading only misses: the entry may still serve newer ones
            }
            misses++;
        }
        Computed<V> c = compute.apply(reading);
        if (c.validUntil() == null || reading.dbNow().isBefore(c.validUntil())) {
            synchronized (this) {
                Slot<V> now = entries.get(key);
                // never replace an entry made from a newer reading with one from an older reading
                if (now == null || !newer(now.tag(), reading)) {
                    entries.put(key, new Slot<>(reading, c.value(), c.validUntil()));
                }
            }
        }
        return c.value();
    }

    /** {@link #get(Reading, Object, Function)} with a reading of its own. */
    public V get(K key, Function<Reading, Computed<V>> compute) {
        return get(clock.read(), key, compute);
    }

    public synchronized void clear() {
        entries.clear();
    }

    public synchronized int size() {
        return entries.size();
    }

    /** {hits, misses} since start (for tests and the latency measurement). */
    public synchronized long[] counts() {
        return new long[] {hits, misses};
    }

    /**
     * Tests only (the control of the differential test): use entries without comparing their tag with the reading, so the cache trusts
     * notifications alone. With notifications dropped, the differential test must then find answers the database would refuse.
     */
    void controlSkipCheck(boolean skip) {
        this.controlSkipCheck = skip;
    }

    /** Removes the entry for {@code key}, if any (a caller bounding its own share of the cache). */
    public synchronized void remove(K key) {
        entries.remove(key);
    }

    /** Dead for every reading from now on: an epoch moved, or the database clock has reached its boundary. */
    private boolean stale(Slot<V> e, Reading r) {
        return !r.sameAs(e.tag(), dependsOn) || (e.validUntil() != null && !r.dbNow().isBefore(e.validUntil()));
    }

    private boolean holds(Slot<V> e, Reading r) {
        return r.sameAs(e.tag(), dependsOn) && !r.dbNow().isBefore(e.tag().dbNow()) && (e.validUntil() == null || r.dbNow().isBefore(e.validUntil()));
    }

    private boolean newer(Reading a, Reading b) {
        for (String n : dependsOn) {
            if (a.epoch(n) != b.epoch(n)) {
                return a.epoch(n) > b.epoch(n);
            }
        }
        return a.dbNow().isAfter(b.dbNow());
    }
}
