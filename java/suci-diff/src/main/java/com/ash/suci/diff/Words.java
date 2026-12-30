// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Words of a passage, as the diff sees them: runs of characters between white space, compared exactly for the word marks and in lower case
 * (Locale.ROOT, so no node's locale changes the result) for the overlap that pairs passages. Pure functions.
 */
public final class Words {

    /** Steps the word alignment of one passage pair may take; past it the pair has no word marks and the diff is coarse. */
    static final long PAIR_STEPS = 2_000_000;

    private Words() {
    }

    /** A word and where it starts in its passage. */
    public record Word(String text, int start) {
    }

    /** The passage's words in order. */
    public static List<Word> of(String text) {
        List<Word> out = new ArrayList<>();
        int i = 0, n = text.length();
        while (i < n) {
            while (i < n && Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            int s = i;
            while (i < n && !Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            if (i > s) {
                out.add(new Word(text.substring(s, i), s));
            }
        }
        return out;
    }

    /** The index of the word at or after character {@code at} of the passage: how many words start before it. */
    static int indexAt(List<Word> words, int at) {
        int lo = 0, hi = words.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (words.get(mid).start() < at) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /**
     * The passage's word shingles of {@link Caps#SHINGLE_WORDS} words, in lower case. A passage with fewer words has its whole word list as one
     * shingle, and an empty one has none.
     */
    static Set<String> shingles(String text) {
        List<Word> words = of(text);
        Set<String> out = new HashSet<>();
        int k = Caps.SHINGLE_WORDS;
        if (words.isEmpty()) {
            return out;
        }
        if (words.size() < k) {
            out.add(join(words, 0, words.size()));
            return out;
        }
        for (int i = 0; i + k <= words.size(); i++) {
            out.add(join(words, i, i + k));
        }
        return out;
    }

    private static String join(List<Word> words, int from, int to) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (i > from) {
                sb.append(' ');
            }
            sb.append(words.get(i).text().toLowerCase(Locale.ROOT));
        }
        return sb.toString();
    }

    /**
     * The overlap of two shingle sets as whole numbers, {shared, union}: the Jaccard overlap is their ratio. Kept as whole numbers so that
     * comparing two overlaps, and the bound of {@link Caps#PAIR_JACCARD} (one half: {@code 2 * shared >= union}), never rests on the rounding
     * of a double. Two empty sets share nothing.
     */
    static long[] overlap(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return new long[] {0, Math.max(1, a.size() + b.size())};
        }
        Set<String> small = a.size() <= b.size() ? a : b, big = small == a ? b : a;
        long both = 0;
        for (String s : small) {
            if (big.contains(s)) {
                both++;
            }
        }
        return new long[] {both, a.size() + b.size() - both};
    }

    /** Whether an overlap reaches {@link Caps#PAIR_JACCARD}, one half. */
    static boolean pairs(long[] overlap) {
        return overlap[0] > 0 && 2 * overlap[0] >= overlap[1];
    }

    /**
     * How the words of an old passage map to the new one: the matched word pairs of a longest common subsequence (Myers), or null when the
     * pair took more than {@link #PAIR_STEPS} steps.
     */
    static Lcs.Result align(List<Word> a, List<Word> b) {
        List<String> x = new ArrayList<>(a.size()), y = new ArrayList<>(b.size());
        a.forEach(w -> x.add(w.text()));
        b.forEach(w -> y.add(w.text()));
        int[][] s = Lcs.symbols(x, y);
        Lcs.Result r = Lcs.of(s[0], s[1], PAIR_STEPS);
        return r.anchored() ? null : r;
    }

    /**
     * Where word {@code wa} of the old passage is in the new one: its partner when it was matched, otherwise the same distance after the last
     * matched word before it (a replaced number, "12m" for "10m", keeps its place). {@code pairs} null: the words are the same on both sides.
     */
    static int map(Lcs.Result pairs, int wa) {
        if (pairs == null) {
            return wa;
        }
        int lo = 0, hi = pairs.size();
        while (lo < hi) {                                                  // the last matched old word at or before wa
            int mid = (lo + hi) >>> 1;
            if (pairs.a()[mid] <= wa) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        if (lo == 0) {
            return wa;
        }
        int x = pairs.a()[lo - 1], y = pairs.b()[lo - 1];
        return y + (wa - x);
    }

    /** One word mark of a changed passage pair, made at read time: kept ({@code =}), removed ({@code -}) or added ({@code +}). */
    public record Mark(char op, String text) {
    }

    /**
     * The word marks of a changed passage pair, old words and new words interleaved in reading order; empty when the pair is past the word
     * alignment's bound. Shown, never stored.
     */
    public static List<Mark> marks(String old, String now) {
        List<Word> a = of(old), b = of(now);
        Lcs.Result r = align(a, b);
        List<Mark> out = new ArrayList<>();
        if (r == null) {
            return out;
        }
        int i = 0, j = 0;
        for (int k = 0; k <= r.size(); k++) {
            int ai = k < r.size() ? r.a()[k] : a.size(), bj = k < r.size() ? r.b()[k] : b.size();
            while (i < ai) {
                out.add(new Mark('-', a.get(i++).text()));
            }
            while (j < bj) {
                out.add(new Mark('+', b.get(j++).text()));
            }
            if (k < r.size()) {
                out.add(new Mark('=', a.get(i++).text()));
                j++;
            }
        }
        return out;
    }
}
