// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The text section of {@code semantic-diff-1} (S16 §1), by passage hash:
 * <ol>
 * <li>equal hashes align first: a longest common subsequence of the two hash sequences ({@link Lcs});</li>
 * <li>an equal hash outside it is MOVED (the k-th unaligned copy of a hash on side a with the k-th on side b);</li>
 * <li>between two aligned passages, the unmatched passages pair old to new, in order, when their word 3-shingles overlap by at least one half
 * (the best overlap for each old passage, the earliest new one on a tie): CHANGED; the rest are ADDED or REMOVED;</li>
 * <li>the first {@link Caps#WORD_MARKED_PAIRS} changed pairs get a word alignment (Myers), which the number pairing uses to find a number at
 * the same word offset.</li>
 * </ol>
 * Past {@link Caps#FINE_PASSAGES} passages on either side there is no word alignment and the diff is coarse; past a fixed number of overlap
 * comparisons the rest of the passages stay unpaired and the diff is coarse. The bounds are constants of the algorithm. Pure: the result
 * depends on the two passage lists alone.
 */
final class TextDiff {

    /** Steps the alignment of the hash sequences may take; past it the anchors are used and the diff is coarse. */
    static final long PASSAGE_STEPS = 50_000_000;
    /** Shingle overlaps worked out in one diff; past it the rest of the unmatched passages stay unpaired and the diff is coarse. */
    static final long PAIR_TRIES = 4_000_000;

    /** How a passage of side a is aligned. */
    enum Link {
        NONE, EQUAL, MOVED, CHANGED
    }

    /** A text item before its ordinal: indexes into the two passage lists (-1: no side). */
    record Pending(ItemKind kind, int a, int b) {
    }

    /**
     * The text section and the alignment the numbers use.
     *
     * @param partner for each passage of side a (by index), its passage on side b, or -1
     * @param link    how it is aligned
     * @param words   for a CHANGED pair with a word alignment, the matched word pairs; null otherwise
     * @param mapped  whether a word offset in the passage can be carried to its partner: EQUAL and MOVED always, CHANGED only with words
     */
    record Result(List<Pending> items, int[] partner, Link[] link, Lcs.Result[] words, boolean[] mapped, boolean coarse) {
    }

    private TextDiff() {
    }

    static Result diff(List<Side.Passage> a, List<Side.Passage> b) {
        int n = a.size(), m = b.size();
        boolean coarse = false;
        boolean fine = n <= Caps.FINE_PASSAGES && m <= Caps.FINE_PASSAGES;
        if (!fine) {
            coarse = true;
        }
        List<String> ha = new ArrayList<>(n), hb = new ArrayList<>(m);
        a.forEach(p -> ha.add(p.chunkSha256()));
        b.forEach(p -> hb.add(p.chunkSha256()));
        int[][] sym = Lcs.symbols(ha, hb);
        Lcs.Result lcs = Lcs.of(sym[0], sym[1], PASSAGE_STEPS);
        coarse |= lcs.anchored();

        int[] partner = new int[n], partnerB = new int[m];
        Arrays.fill(partner, -1);
        Arrays.fill(partnerB, -1);
        Link[] link = new Link[n];
        Arrays.fill(link, Link.NONE);
        for (int k = 0; k < lcs.size(); k++) {
            partner[lcs.a()[k]] = lcs.b()[k];
            partnerB[lcs.b()[k]] = lcs.a()[k];
            link[lcs.a()[k]] = Link.EQUAL;
        }

        // an equal hash outside the aligned sequence: MOVED, the k-th unaligned copy on side a with the k-th on side b
        Map<Integer, ArrayDeque<Integer>> spareB = new HashMap<>();
        for (int j = 0; j < m; j++) {
            if (partnerB[j] < 0) {
                spareB.computeIfAbsent(sym[1][j], k -> new ArrayDeque<>()).add(j);
            }
        }
        for (int i = 0; i < n; i++) {
            if (partner[i] < 0) {
                ArrayDeque<Integer> q = spareB.get(sym[0][i]);
                if (q != null && !q.isEmpty()) {
                    int j = q.poll();
                    partner[i] = j;
                    partnerB[j] = i;
                    link[i] = Link.MOVED;
                }
            }
        }

        // between two aligned passages, the passages left pair old to new by their shingle overlap
        Set<String>[] shA = shingleCache(n), shB = shingleCache(m);
        long tries = 0;
        boolean outOfTries = false;
        for (int k = 0; k <= lcs.size() && !outOfTries; k++) {
            int aFrom = k == 0 ? 0 : lcs.a()[k - 1] + 1, aTo = k < lcs.size() ? lcs.a()[k] : n;
            int bFrom = k == 0 ? 0 : lcs.b()[k - 1] + 1, bTo = k < lcs.size() ? lcs.b()[k] : m;
            int lastB = bFrom - 1;
            for (int i = aFrom; i < aTo && !outOfTries; i++) {
                if (partner[i] >= 0) {
                    continue;
                }
                Lcs.stopIfAsked();
                int best = -1;
                long[] bestOverlap = null;
                for (int j = lastB + 1; j < bTo; j++) {
                    if (partnerB[j] >= 0) {
                        continue;
                    }
                    if (++tries > PAIR_TRIES) {
                        outOfTries = true;
                        break;
                    }
                    long[] o = Words.overlap(shingles(shA, a, i), shingles(shB, b, j));
                    if (Words.pairs(o) && (bestOverlap == null || o[0] * bestOverlap[1] > bestOverlap[0] * o[1])) {
                        best = j;
                        bestOverlap = o;
                    }
                }
                if (outOfTries) {
                    break;
                }
                if (best >= 0) {
                    partner[i] = best;
                    partnerB[best] = i;
                    link[i] = Link.CHANGED;
                    lastB = best;
                }
            }
        }
        coarse |= outOfTries;

        // the items, in reading order of side b, each removal placed after the last aligned passage before it
        List<Pending> items = new ArrayList<>();
        List<long[]> keys = new ArrayList<>();
        for (int j = 0; j < m; j++) {
            int i = partnerB[j];
            if (i < 0) {
                items.add(new Pending(ItemKind.ADDED, -1, j));
            } else if (link[i] == Link.MOVED) {
                items.add(new Pending(ItemKind.MOVED, i, j));
            } else if (link[i] == Link.CHANGED) {
                items.add(new Pending(ItemKind.CHANGED, i, j));
            } else {
                continue;
            }
            keys.add(new long[] {j, 0, 0});
        }
        int anchor = -1;                                                   // the side-b place of the last EQUAL passage before i
        for (int i = 0; i < n; i++) {
            if (link[i] == Link.EQUAL) {
                anchor = partner[i];
            } else if (partner[i] < 0) {
                items.add(new Pending(ItemKind.REMOVED, i, -1));
                keys.add(new long[] {anchor, 1, i});
            }
        }
        Integer[] order = new Integer[items.size()];
        for (int k = 0; k < order.length; k++) {
            order[k] = k;
        }
        Arrays.sort(order, Comparator.<Integer>comparingLong(k -> keys.get(k)[0]).thenComparingLong(k -> keys.get(k)[1])
                .thenComparingLong(k -> keys.get(k)[2]));
        List<Pending> sorted = new ArrayList<>(items.size());
        for (Integer k : order) {
            sorted.add(items.get(k));
        }

        // word alignments for the first changed pairs, in item order
        Lcs.Result[] words = new Lcs.Result[n];
        boolean[] mapped = new boolean[n];
        for (int i = 0; i < n; i++) {
            mapped[i] = link[i] == Link.EQUAL || link[i] == Link.MOVED;
        }
        int marked = 0;
        for (Pending p : sorted) {
            if (p.kind() != ItemKind.CHANGED) {
                continue;
            }
            if (!fine || marked >= Caps.WORD_MARKED_PAIRS) {
                coarse = true;
                break;
            }
            Lcs.stopIfAsked();
            marked++;
            Lcs.Result w = Words.align(Words.of(a.get(p.a()).text()), Words.of(b.get(p.b()).text()));
            if (w == null) {
                coarse = true;
            } else {
                words[p.a()] = w;
                mapped[p.a()] = true;
            }
        }
        return new Result(List.copyOf(sorted), partner, link, words, mapped, coarse);
    }

    @SuppressWarnings("unchecked")
    private static Set<String>[] shingleCache(int n) {
        return (Set<String>[]) new Set<?>[n];
    }

    private static Set<String> shingles(Set<String>[] cache, List<Side.Passage> side, int i) {
        Set<String> s = cache[i];
        if (s == null) {
            s = Words.shingles(side.get(i).text());
            cache[i] = s;
        }
        return s;
    }
}
