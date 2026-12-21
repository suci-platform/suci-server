// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query.lexical;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * BM25 over frozen statistics (Sprint 11): how rare a term is comes from a versioned table, never from the documents at hand. The order of the
 * hits then depends only on the query and the passages in the reader's scope: a hidden document cannot move a visible one, and an answer can be
 * replayed from its statistics version. A term the statistics do not know counts as the rarest one, which says nothing about whether it exists.
 */
public final class Bm25 {

    static final double K1 = 1.2;
    static final double B = 0.75;

    /**
     * One language's statistics in one version.
     *
     * @param averageLength the passages' average number of terms when the statistics were made
     * @param idf           each known term's weight; none is negative
     */
    public record Statistics(String version, String lang, double averageLength, double highestIdf, Map<String, Double> idf) {
        public Statistics {
            if (!(averageLength > 0) || !Double.isFinite(averageLength)) {
                throw new IllegalArgumentException("the average length is a positive number");
            }
            if (!(highestIdf > 0) || !Double.isFinite(highestIdf)) {
                throw new IllegalArgumentException("the highest weight is a positive number");
            }
            idf = Map.copyOf(idf);
            for (double w : idf.values()) {
                if (!(w >= 0) || w > highestIdf) {
                    throw new IllegalArgumentException("a term's weight is from 0 to the highest weight");
                }
            }
        }

        /** The weight of a term found in {@code with} of {@code all} passages: never negative, so a common term never counts against a passage. */
        public static double weight(long all, long with) {
            if (with < 0 || with > all) {
                throw new IllegalArgumentException("a term is in none, some or all of the passages");
            }
            return StrictMath.log(1 + (all - with + 0.5) / (with + 0.5));
        }
    }

    /** A passage that may match: how many terms it has, and how often it has each term asked for (others may be there too). */
    public record Passage(long id, int length, Map<String, Integer> counts) {

        public static Passage of(long id, Collection<String> terms) {
            Map<String, Integer> counts = new HashMap<>();
            terms.forEach(t -> counts.merge(t, 1, Integer::sum));
            return new Passage(id, terms.size(), counts);
        }
    }

    /** A passage that matches at least one term of the query. The score is for ranking only and is never shown to a reader. */
    public record Hit(long id, double score) {
    }

    /** Highest score first; equal scores in {@code id} order. */
    public static final Comparator<Hit> BEST_FIRST = Comparator.comparingDouble((Hit h) -> -h.score()).thenComparingLong(Hit::id);

    private Bm25() {
    }

    /** Until an installation has statistics: every term weighs the same, and a passage of 200 terms is an average one. */
    public static Statistics uniform() {
        return new Statistics("none", "und", 200, 1, Map.of());
    }

    /** The best {@code most} matching passages, best first; equal scores in {@code id} order, so the same rows always give the same list. */
    public static List<Hit> rank(Collection<String> query, Collection<Passage> passages, Statistics stats, int most) {
        TreeSet<String> terms = new TreeSet<>(query);                 // a fixed order: adding doubles in another order may differ in the last bit
        List<Hit> hits = new ArrayList<>();
        for (Passage p : passages) {
            if (Collections.disjoint(terms, p.counts().keySet())) {
                continue;
            }
            double norm = K1 * (1 - B + B * p.length() / stats.averageLength()), score = 0;
            for (String t : terms) {
                int n = p.counts().getOrDefault(t, 0);
                if (n > 0) {
                    score += stats.idf().getOrDefault(t, stats.highestIdf()) * n * (K1 + 1) / (n + norm);
                }
            }
            hits.add(new Hit(p.id(), score));
        }
        hits.sort(BEST_FIRST);
        return List.copyOf(hits.subList(0, Math.min(most, hits.size())));
    }
}
