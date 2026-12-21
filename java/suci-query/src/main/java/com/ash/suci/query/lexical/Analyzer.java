// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query.lexical;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;

/**
 * Text into the terms keyword search matches (Sprint 11), the same for a passage and a query: runs of letters and digits, in lower case, reduced
 * by the language's stemmer, then folded (no accents, {@code ß} as {@code ss}). Done here and not in PostgreSQL, so every engine sees the same
 * terms. A language without a stemmer ({@code und}) is folded only.
 */
public final class Analyzer {

    /** Longer runs are cut: nobody searches for them, and an index entry has a size limit. */
    static final int LONGEST = 64;

    private final UnaryOperator<String> stem;

    private Analyzer(UnaryOperator<String> stem) {
        this.stem = stem;
    }

    /** Folding only. */
    public static Analyzer folding() {
        return new Analyzer(UnaryOperator.identity());
    }

    /** With a stemmer, which is given each word in lower case with its accents (French and German stems depend on them). */
    public static Analyzer stemming(UnaryOperator<String> stem) {
        return new Analyzer(stem);
    }

    /** The terms in order, repeats included. */
    public List<String> terms(String text) {
        List<String> out = new ArrayList<>();
        String s = Normalizer.normalize(text, Normalizer.Form.NFKC);
        int start = -1;
        for (int i = 0; i <= s.length(); ) {
            int cp = i < s.length() ? s.codePointAt(i) : -1;
            boolean in = cp >= 0 && (Character.isLetterOrDigit(cp) || start >= 0 && mark(cp));
            if (in && start < 0) {
                start = i;
            } else if (!in && start >= 0) {
                String t = fold(stem.apply(s.substring(start, i).toLowerCase(Locale.ROOT)));
                if (!t.isEmpty()) {
                    out.add(t.length() <= LONGEST ? t : t.substring(0, t.offsetByCodePoints(0, t.codePointCount(0, LONGEST))));
                }
                start = -1;
            }
            i += cp < 0 ? 1 : Character.charCount(cp);
        }
        return out;
    }

    private static boolean mark(int cp) {
        int t = Character.getType(cp);
        return t == Character.NON_SPACING_MARK || t == Character.COMBINING_SPACING_MARK;
    }

    private static String fold(String word) {
        StringBuilder b = new StringBuilder(word.length());
        Normalizer.normalize(word, Normalizer.Form.NFKD).codePoints().filter(cp -> Character.getType(cp) != Character.NON_SPACING_MARK).forEach(cp -> {
            switch (cp) {
                case 'ß' -> b.append("ss");
                case 'æ' -> b.append("ae");
                case 'œ' -> b.append("oe");
                case 'ø' -> b.append('o');
                case 'ł' -> b.append('l');
                default -> b.appendCodePoint(cp);
            }
        });
        return b.toString();
    }
}
