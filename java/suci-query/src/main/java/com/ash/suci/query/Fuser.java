// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * One order out of several ranked lists (Sprint 11): reciprocal rank fusion, which needs no common scale between a word score and a distance.
 * Whole numbers throughout, so every machine gives the same order.
 */
public final class Fuser {

    private static final long ONE = 1_000_000_000_000L;
    private static final int K = 60;

    /** One list, best first. Only the weights' ratio matters. */
    public record Ranking(int weight, List<Long> ids) {
        public Ranking {
            if (weight < 1) {
                throw new IllegalArgumentException("a list's weight is at least 1");
            }
        }
    }

    /** {@code ranks}: its place in each list, from 1; 0 where it is not in the list. */
    public record Fused(long id, int[] ranks) {
        int best() {
            return Arrays.stream(ranks).filter(r -> r > 0).min().orElse(Integer.MAX_VALUE);
        }
    }

    private Fuser() {
    }

    /** Everything in any list; equal sums go by the best single place, then by the lower id. */
    public static List<Fused> fuse(List<Ranking> lists) {
        Map<Long, Fused> all = new HashMap<>();
        Map<Long, Long> sums = new HashMap<>();
        for (int l = 0; l < lists.size(); l++) {
            List<Long> ids = lists.get(l).ids();
            for (int i = 0; i < ids.size(); i++) {
                int[] ranks = all.computeIfAbsent(ids.get(i), id -> new Fused(id, new int[lists.size()])).ranks();
                if (ranks[l] == 0) {
                    ranks[l] = i + 1;
                    sums.merge(ids.get(i), lists.get(l).weight() * (ONE / (K + i + 1)), Long::sum);
                }
            }
        }
        List<Fused> out = new ArrayList<>(all.values());
        out.sort((a, b) -> {
            int by = Long.compare(sums.get(b.id()), sums.get(a.id()));
            by = by != 0 ? by : Integer.compare(a.best(), b.best());
            return by != 0 ? by : Long.compare(a.id(), b.id());
        });
        return Collections.unmodifiableList(out);
    }
}
