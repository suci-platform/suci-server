// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence.epoch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.core.epoch.EpochClock;
import com.ash.suci.persistence.Epochs;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** The rule of {@link EpochCache}, on a clock the test moves by hand. */
class EpochCacheTest {

    static final Instant T0 = Instant.parse("2027-01-01T00:00:00Z");

    static final class Clock implements EpochClock {
        final Map<String, Long> epochs = new TreeMap<>();
        Instant now = T0;
        boolean listening = true;
        final List<Consumer<String>> bumps = new ArrayList<>();

        Clock() {
            Epochs.names().forEach(n -> epochs.put(n, 1L));
        }

        void bump(String name) {
            epochs.merge(name, 1L, Long::sum);
        }

        @Override
        public Reading read() {
            return new Reading(epochs, now);
        }

        @Override
        public boolean listening() {
            return listening;
        }

        @Override
        public void onBump(Consumer<String> listener) {
            bumps.add(listener);
        }
    }

    final Clock clock = new Clock();
    final EpochCache<String, Integer> cache = new EpochCache<>("t", clock, Set.of(Epochs.ACL), 100);
    final AtomicInteger computed = new AtomicInteger();

    Integer get(Instant validUntil) {
        return cache.get("k", r -> new EpochCache.Computed<>(computed.incrementAndGet(), validUntil));
    }

    @Test
    void aValueIsKeptWhileItsEpochsStandStill() {
        assertEquals(1, get(null));
        assertEquals(1, get(null));
        clock.bump(Epochs.ONTOLOGY);                                    // an epoch it does not depend on
        assertEquals(1, get(null));
        clock.bump(Epochs.ACL);
        assertEquals(2, get(null));
    }

    @Test
    void aValueComputedAcrossABumpCarriesTheEarlierReading() {
        EpochClock.Reading before = clock.read();
        // the revocation commits while the value is being computed: the value is tagged with the reading taken before
        Integer v = cache.get(before, "k", r -> {
            clock.bump(Epochs.ACL);
            return new EpochCache.Computed<>(computed.incrementAndGet(), null);
        });
        assertEquals(1, v);
        assertEquals(2, get(null), "the next request reads the new epoch and computes again");
    }

    @Test
    void aValueEndsAtItsBoundaryByTheDatabaseClock() {
        Instant boundary = T0.plusSeconds(5);
        assertEquals(1, get(boundary));
        clock.now = boundary.minusNanos(1000);
        assertEquals(1, get(boundary));
        clock.now = boundary;
        assertEquals(2, get(boundary.plusSeconds(5)));
    }

    @Test
    void aReadingOlderThanTheEntryDoesNotUseIt() {
        clock.now = T0.plusSeconds(10);
        assertEquals(1, get(null));
        EpochClock.Reading older = new EpochClock.Reading(clock.epochs, T0);
        assertEquals(2, cache.get(older, "k", r -> new EpochCache.Computed<>(computed.incrementAndGet(), null)),
                "a value computed later may already include a boundary the older request has not reached");
    }

    @Test
    void nothingIsCachedWhileTheListenerIsDown() {
        clock.listening = false;
        assertEquals(1, get(null));
        assertEquals(2, get(null));
        assertEquals(0, cache.size());
        clock.listening = true;
        assertEquals(3, get(null));
        assertEquals(3, get(null));
    }

    @Test
    void aNotificationOnlyFreesMemory() {
        assertEquals(1, get(null));
        clock.bumps.forEach(b -> b.accept(Epochs.ONTOLOGY));
        assertEquals(1, cache.size());
        clock.bumps.forEach(b -> b.accept(Epochs.ACL));
        assertEquals(0, cache.size());
        assertEquals(2, get(null));
        clock.bumps.forEach(b -> b.accept(PgEpochClock.ALL));
        assertEquals(0, cache.size());
    }

    @Test
    void aValueAlreadyPastItsBoundaryIsNotKept() {
        assertEquals(1, get(T0));
        assertEquals(0, cache.size());
    }

    @Test
    void aCacheNamesOnlyKnownEpochs() {
        assertThrows(IllegalArgumentException.class, () -> new EpochCache<>("t", clock, Set.of("acl", "nope"), 10));
        assertThrows(IllegalArgumentException.class, () -> new EpochCache<>("t", clock, Set.of(), 10));
    }

    @Test
    void theOldestEntriesGoFirst() {
        EpochCache<Integer, Integer> small = new EpochCache<>("t", clock, Set.of(Epochs.ACL), 2);
        for (int i = 0; i < 3; i++) {
            int k = i;
            small.get(k, r -> new EpochCache.Computed<>(k, null));
        }
        assertEquals(2, small.size());
    }
}
