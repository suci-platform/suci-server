// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query.lexical;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.tartarus.snowball.SnowballStemmer;
import org.tartarus.snowball.ext.EnglishStemmer;
import org.tartarus.snowball.ext.FrenchStemmer;
import org.tartarus.snowball.ext.GermanStemmer;

/**
 * Text into the terms keyword search matches (Sprint 11), the same for a passage and a query: runs of letters and digits, in lower case, reduced
 * by the language's stemmer, then folded (no accents, {@code ß} as {@code ss}). Done here and not in PostgreSQL, so every engine sees the same
 * terms. English, French and German have a stemmer; any other language ({@code und}) is folded only.
 */
public final class Analyzer {

    /** Changes whenever the same text would give other terms: passages must then be indexed again. */
    public static final String VERSION = "snowball-1";

    /** Longer runs are cut: nobody searches for them, and an index entry has a size limit. */
    static final int LONGEST = 64;

    /** The languages with a stemmer, in the order they are searched. */
    public static final List<String> LANGUAGES = List.of("en", "fr", "de");
    /** Every other language. */
    public static final String OTHER = "und";

    private static final Map<String, Analyzer> BY_LANGUAGE = Map.of("en", snowball(EnglishStemmer::new), "fr", snowball(FrenchStemmer::new),
            "de", snowball(GermanStemmer::new), OTHER, new Analyzer(UnaryOperator::identity));

    private final Supplier<UnaryOperator<String>> stemmer;

    private Analyzer(Supplier<UnaryOperator<String>> stemmer) {
        this.stemmer = stemmer;
    }

    /** The analyzer of a language. */
    public static Analyzer of(String lang) {
        return BY_LANGUAGE.get(group(lang));
    }

    /** The language whose terms a passage in {@code lang} has: itself, or {@link #OTHER} without a stemmer. */
    public static String group(String lang) {
        return LANGUAGES.contains(lang) ? lang : OTHER;
    }

    /** A Snowball stemmer holds the word it is working on, so each text gets its own. */
    private static Analyzer snowball(Supplier<SnowballStemmer> made) {
        return new Analyzer(() -> {
            SnowballStemmer s = made.get();
            return w -> {
                s.setCurrent(w);
                s.stem();
                return s.getCurrent();
            };
        });
    }

    /** With a stemmer, which is given each word in lower case with its accents (French and German stems depend on them). */
    public static Analyzer stemming(UnaryOperator<String> stem) {
        return new Analyzer(() -> stem);
    }

    /** A term and the characters of the text it was read from. */
    public record Token(String term, int start, int end) {
    }

    /** The terms in order, repeats included. */
    public List<String> terms(String text) {
        return tokens(text).stream().map(Token::term).toList();
    }

    /** {@link #terms} with their places in {@code text}. */
    public List<Token> tokens(String s) {
        List<Token> out = new ArrayList<>();
        UnaryOperator<String> stem = stemmer.get();
        int start = -1;
        for (int i = 0; i <= s.length(); ) {
            int cp = i < s.length() ? s.codePointAt(i) : -1;
            boolean in = cp >= 0 && (Character.isLetterOrDigit(cp) || start >= 0 && mark(cp));
            if (in && start < 0) {
                start = i;
            } else if (!in && start >= 0) {
                String word = Normalizer.normalize(s.substring(start, i), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
                String t = fold(stem.apply(word));
                if (!t.isEmpty()) {
                    out.add(new Token(t.length() <= LONGEST ? t : t.substring(0, t.offsetByCodePoints(0, t.codePointCount(0, LONGEST))), start, i));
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
        Normalizer.normalize(word, Normalizer.Form.NFKD).codePoints().filter(Character::isLetterOrDigit).forEach(cp -> {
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
