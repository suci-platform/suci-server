// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.chunk;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Whether a text that states no language is English (Sprint 13, Fable's ruling on the language hold): a pure function of the text, no model and
 * no download. It counts the words that belong to the function-word profile of each of seven languages (en, fr, de, es, it, nl, pt) and checks
 * that the letters are Latin. It only ever answers "English" or "not known": it never names another language, and a stated language always wins
 * over it (the caller asks it only for {@code und}). It fails closed: a short text, a text of another script, or one whose English share is low or
 * close to another language's, is not known.
 *
 * <p>Thresholds, calibrated on the exam corpus ({@code suci-eval/exams/corpus}): no French or German passage released, 73 of the 76 English
 * documents released (the three held are registers made almost wholly of table cells). French and German passages there score at most 0.105
 * English against 0.3 or more of their own; English ones at least 0.11 against at most 0.07 of any other.
 */
public final class LanguageCheck {

    /** Recorded beside every Tier 3 answer whose language was detected, so a change of profiles or thresholds is visible in the evidence. */
    public static final String VERSION = "function-words-1";
    /** At least this share of the letters is Latin (Basic Latin to Latin Extended-B). */
    public static final double LATIN = 0.95;
    /** At least this many words; a shorter passage takes the whole document's verdict. */
    public static final int MIN_WORDS = 15;
    /** The English function words are at least this share of the words... */
    public static final double ENGLISH_SHARE = 0.10;
    /** ...and at least this many times the share of the next language. */
    public static final double LEAD = 2.0;

    private static final Map<String, Set<String>> PROFILES = new LinkedHashMap<>();

    static {
        PROFILES.put("en", words("the of and to a in is it that for on with as at by be are this from or an was were must not its has have had each will "
                + "which any all than below above every no but if into over under who whose shall may should can would been these those their they there we "
                + "our you your he she his her them do does did so such only also more most less what when where how about after before between per"));
        PROFILES.put("fr", words("le la les de des du un une et à au aux en dans pour par sur est sont ne pas que qui ce cette ces son sa ses leur il elle "
                + "nous vous on avec plus doit doivent être été chez se ou mais si dont où lors d l s qu"));
        PROFILES.put("de", words("der die das den dem des ein eine einen einem einer und zu im in ist sind nicht mit von für auf bei aus an als auch es sich "
                + "muss müssen wird werden über unter jedes jede dass oder wie zum zur am noch nur"));
        PROFILES.put("es", words("el la los las de del y en que un una es son por para con no se su sus al lo como más debe"));
        PROFILES.put("it", words("il lo la i gli le di del della e che un una è sono per con non si suo sua al alla nel come più deve"));
        PROFILES.put("nl", words("de het een en van in is zijn niet met voor op dat die te aan bij als ook er moet worden wordt"));
        PROFILES.put("pt", words("o a os as de do da dos das e em que um uma é são por para com não se seu sua ao no na como mais deve"));
    }

    /** What the check saw: the language it releases ({@code en}) or {@code und}, and the figures it decided on. */
    public record Verdict(String language, double latin, int words, Map<String, Double> shares) {
        public boolean english() {
            return "en".equals(language);
        }
    }

    private LanguageCheck() {
    }

    public static Verdict of(String text) {
        int letters = 0, latin = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (Character.isLetter(cp)) {
                letters++;
                if (cp < 0x250) {
                    latin++;
                }
            }
            i += Character.charCount(cp);
        }
        List<String> words = tokens(text.toLowerCase(Locale.ROOT));
        Map<String, Double> shares = new LinkedHashMap<>();
        for (var p : PROFILES.entrySet()) {
            long n = words.stream().filter(p.getValue()::contains).count();
            shares.put(p.getKey(), words.isEmpty() ? 0 : (double) n / words.size());
        }
        double latinShare = letters == 0 ? 0 : (double) latin / letters;
        double en = shares.get("en");
        double next = shares.entrySet().stream().filter(e -> !e.getKey().equals("en")).mapToDouble(Map.Entry::getValue).max().orElse(0);
        boolean english = latinShare >= LATIN && words.size() >= MIN_WORDS && en >= ENGLISH_SHARE && en >= LEAD * next;
        return new Verdict(english ? "en" : "und", latinShare, words.size(), Map.copyOf(shares));
    }

    /**
     * The verdict for one passage of a document: its own when it has {@link #MIN_WORDS} words or more, else the whole document's (computed once
     * by the caller and passed in).
     */
    public static boolean english(String passage, Verdict document) {
        Verdict v = of(passage);
        return v.words() >= MIN_WORDS ? v.english() : document.english();
    }

    /** The whole document's verdict, its front matter left out (its keys are English whatever the body's language). */
    public static Verdict ofDocument(String text) {
        return of(text.substring(Chunker.bodyStart(text)));
    }

    /** Runs of letters (digits and punctuation split words, so "CET1" is one word "cet" and figures are not words). */
    private static List<String> tokens(String lower) {
        List<String> out = new java.util.ArrayList<>();
        int start = -1;
        for (int i = 0; i <= lower.length(); i++) {
            boolean letter = i < lower.length() && Character.isLetter(lower.charAt(i));
            if (letter && start < 0) {
                start = i;
            } else if (!letter && start >= 0) {
                out.add(lower.substring(start, i));
                start = -1;
            }
        }
        return out;
    }

    private static Set<String> words(String list) {
        return Set.of(list.split(" "));
    }
}
