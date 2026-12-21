// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query.lexical;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class LexicalTest {

    static final Bm25.Statistics STATS = new Bm25.Statistics("v1", "und", 10, 8, Map.of("the", 0.1, "limit", 2.0, "exposure", 3.0));

    @Test
    void wordsAreFoldedTheSameHoweverTheyAreWritten() {
        Analyzer a = Analyzer.of("und");
        assertEquals(List.of("credit", "agricole", "s", "a", "limite", "5", "000", "eur"), a.terms("Crédit Agricole S.A. — LIMITE: 5,000 EUR"));
        assertEquals(a.terms("Crédit"), a.terms("Cre\u0301dit"), "composed or not");
        assertEquals(List.of("strasse", "oeuvre", "file"), a.terms("Straße œuvre ﬁle"));
        assertEquals(List.of(), a.terms(" -- \u0301 ... "));
        assertEquals(List.of(new Analyzer.Token("credit", 2, 8), new Analyzer.Token("x", 9, 10)), a.tokens("— Crédit x"), "where each one was");
        assertTrue(a.terms("\ufdfa").stream().allMatch(t -> t.codePoints().allMatch(Character::isLetterOrDigit)), "one letter that unfolds into words");
        assertEquals(Analyzer.LONGEST, a.terms("x".repeat(500)).getFirst().length());
        assertEquals(List.of("a"), a.terms("\ud835\udd38"), "a letter outside the first plane");
    }

    @Test
    void theFormsOfAWordAreOneTermInItsLanguage() {
        assertEquals(Analyzer.of("en").terms("exposure limits"), Analyzer.of("en").terms("Exposures, LIMIT"));
        assertEquals(Analyzer.of("fr").terms("créance douteuse"), Analyzer.of("fr").terms("Créances douteuses"));
        assertEquals(Analyzer.of("de").terms("Verpflichtung"), Analyzer.of("de").terms("Verpflichtungen"));
        assertEquals(List.of("exposures"), Analyzer.of("es").terms("exposures"), "no stemmer: as written");
        assertEquals("und", Analyzer.group("es"));
        assertEquals(List.of("529900t8bm49aursdo55", "1", "5"), Analyzer.of("en").terms("529900T8BM49AURSDO55 1.5"), "identifiers are kept");
    }

    @Test
    void theStemmerSeesTheAccentsAndItsStemIsFolded() {
        List<String> seen = new ArrayList<>();
        Analyzer a = Analyzer.stemming(w -> {
            seen.add(w);
            return w.replaceAll("s$", "");
        });
        assertEquals(List.of("depassement"), a.terms("Dépassements"));
        assertEquals(List.of("dépassements"), seen);
    }

    @Test
    void rarerAndMoreFrequentTermsRankHigherAndLongPassagesLower() {
        List<Bm25.Passage> ps = List.of(Bm25.Passage.of(1, List.of("the", "limit")), Bm25.Passage.of(2, List.of("the", "exposure")),
                Bm25.Passage.of(3, List.of("exposure", "exposure")), Bm25.Passage.of(4, List.of("other")),
                Bm25.Passage.of(5, Collections.nCopies(1, "exposure")), Bm25.Passage.of(6, concat("exposure", 60)));
        List<Long> ids = Bm25.rank(List.of("exposure", "limit", "the"), ps, STATS, 10).stream().map(Bm25.Hit::id).toList();
        assertEquals(List.of(3L, 5L, 2L, 1L, 6L), ids);
        assertEquals(8 * 2.2 / (1 + 1.2 * (0.25 + 0.75 * 0.1)), Bm25.rank(List.of("zzz"), List.of(Bm25.Passage.of(9, List.of("zzz"))), STATS, 1).getFirst().score(),
                1e-12, "an unknown term weighs as the rarest");
    }

    private static List<String> concat(String t, int fillers) {
        List<String> out = new ArrayList<>(Collections.nCopies(fillers, "filler"));
        out.add(t);
        return out;
    }

    @Test
    void theOrderDependsOnlyOnTheQueryAndThePassagesGiven() {
        Random r = new Random(11);
        List<String> words = List.of("the", "limit", "exposure", "bank", "risk", "a", "b");
        List<Bm25.Passage> ps = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            List<String> t = new ArrayList<>();
            for (int k = 1 + r.nextInt(8); k > 0; k--) {
                t.add(words.get(r.nextInt(words.size())));
            }
            ps.add(Bm25.Passage.of(i, t));
        }
        List<String> query = new ArrayList<>(List.of("limit", "bank", "exposure", "bank"));
        List<Bm25.Hit> all = Bm25.rank(query, ps, STATS, Integer.MAX_VALUE);
        List<Bm25.Passage> visible = ps.stream().filter(p -> p.id() % 3 != 0).toList();
        List<Bm25.Hit> some = Bm25.rank(query, visible, STATS, Integer.MAX_VALUE);
        assertEquals(all.stream().filter(h -> h.id() % 3 != 0).toList(), some, "hidden passages change neither the order nor a score");
        for (int i = 0; i < 20; i++) {
            Collections.shuffle(ps, r);
            Collections.shuffle(query, r);
            assertEquals(all, Bm25.rank(query, ps, STATS, Integer.MAX_VALUE), "whatever order they come in");
        }
        assertEquals(all.subList(0, 7), Bm25.rank(query, ps, STATS, 7));
    }

    @Test
    void weightsAreNeverNegativeAndBadStatisticsAreRefused() {
        assertTrue(Bm25.Statistics.weight(10, 10) > 0 && Bm25.Statistics.weight(10, 0) > Bm25.Statistics.weight(10, 1));
        assertThrows(IllegalArgumentException.class, () -> Bm25.Statistics.weight(3, 4));
        assertThrows(IllegalArgumentException.class, () -> new Bm25.Statistics("v", "en", 0, 1, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new Bm25.Statistics("v", "en", 1, 1, Map.of("x", 2.0)));
        assertThrows(IllegalArgumentException.class, () -> new Bm25.Statistics("v", "en", 1, 1, Map.of("x", Double.NaN)));
    }
}
