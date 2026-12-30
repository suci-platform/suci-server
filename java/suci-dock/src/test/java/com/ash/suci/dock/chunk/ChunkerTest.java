// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.chunk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** The chunker's rules (Sprint 11, §1), and what must hold for any text: no overlap, no hole, no chunk over the maximum, the same every time. */
class ChunkerTest {

    @Test
    void headingsGiveTheirPathAndFrontMatterIsLeftOut() {
        String t = "---\ntitle: Policy\n---\nIntro.\n\n# Credit #\n\n## Limits\nA limit.\n\n## Breaches\nA breach.\n# Market\nVaR.\n";
        List<Chunk> c = check(t);
        assertEquals(List.of("", "Credit \u203a Limits", "Credit \u203a Breaches", "Market"), c.stream().map(Chunk::heading).toList());
        assertEquals(t.indexOf("Intro."), c.getFirst().start());
        assertTrue(c.get(1).text().startsWith("# Credit #\n\n## Limits"), "a heading with nothing under it goes with what follows");
    }

    @Test
    void theLanguageIsTheFrontMattersOrUnknown() {
        assertEquals("fr", Chunker.language("---\ntitle: P\nlang: \"fr-CA\"\n---\nTexte.\n"));
        assertEquals("de", Chunker.language("---\nlanguage: DE\n---\n"));
        assertEquals("und", Chunker.language("---\nlang: French\n---\n"));
        assertEquals("und", Chunker.language("lang: fr\n"));
    }

    @Test
    void aThreeLetterCodeIsTheTwoLetterOneWhenThereIsOne() {
        assertEquals("en", Chunker.language("---\nlang: eng\n---\nText.\n"), "ISO 639-2 eng is en, so the English language check applies");
        assertEquals("fr", Chunker.language("---\nlang: fra\n---\n"));
        assertEquals("fr", Chunker.language("---\nlang: fre\n---\n"), "the bibliographic code too");
        assertEquals("de", Chunker.language("---\nlanguage: GER-DE\n---\n"));
        assertEquals("fil", Chunker.language("---\nlang: fil\n---\n"), "no two-letter code: kept as it is");
        assertEquals("und", Chunker.language("---\nlang: und\n---\n"));
        assertEquals("yi", Chunker.language("---\nlang: yid\n---\n"), "the current code, never the old ji");
        assertEquals("he", Chunker.language("---\nlang: heb\n---\n"));
        assertEquals("id", Chunker.language("---\nlang: ind\n---\n"));
    }

    @Test
    void paragraphsArePackedToTheTarget() {
        List<Chunk> c = check((words(60) + "\n\n").repeat(7));
        assertEquals(List.of(180, 180, 60), c.stream().map(Chunk::words).toList());
    }

    @Test
    void aLongParagraphIsCutAtASentenceAndOneWithoutAnyAtAWord() {
        List<Chunk> c = check((words(29) + " end. ").repeat(20));
        assertEquals(List.of(180, 180, 240), c.stream().map(Chunk::words).toList());
        assertTrue(c.getFirst().text().stripTrailing().endsWith("end."));
        assertEquals(List.of(200, 200, 300), check(words(700)).stream().map(Chunk::words).toList());
    }

    @Test
    void aTableIsItsOwnChunkAndItsLaterPartsRepeatTheHeader() {
        String rows = IntStream.range(0, 100).mapToObj(i -> "| desk" + i + " | " + i + " |\n").reduce("", String::concat);
        String t = "# Limits\nBefore.\n\n| Desk | Limit |\n|---|---|\n" + rows + "\nAfter.\n";
        List<Chunk> c = check(t);
        assertEquals(Chunk.Kind.TEXT, c.getFirst().kind());
        assertEquals("After.\n", c.getLast().text());
        List<Chunk> table = c.stream().filter(x -> x.kind() == Chunk.Kind.TABLE).toList();
        assertTrue(table.size() > 1);
        for (Chunk x : table) {
            assertTrue(x.text().startsWith("| Desk | Limit |\n|---|---|\n"));
            assertEquals("Limits", x.heading());
        }
        assertEquals(t.substring(table.get(1).start(), table.get(1).end()), table.get(1).text().substring("| Desk | Limit |\n|---|---|\n".length()));
    }

    @Test
    void codeIsNotReadAsStructure() {
        List<Chunk> c = check("# A\n```\n# not a heading\n| a | b |\n|---|---|\n```\nText.\n");
        assertEquals(1, c.size());
        assertEquals("A", c.getFirst().heading());
    }

    @Test
    void scriptsWithoutSpacesAreBoundedToo() {
        assertTrue(check("\u6f22\u5b57".repeat(1000)).size() >= 6);
        assertTrue(check("x".repeat(20_000)).size() >= 3);
        assertTrue(check("\ud840\udc0b".repeat(900) + "\ud83d\ude00".repeat(9000)).size() > 3);
    }

    @Test
    void nothingToSayMakesNoChunk() {
        assertEquals(List.of(), Chunker.chunks(""));
        assertEquals(List.of(), Chunker.chunks(" \n\n\t\n"));
        assertEquals(List.of(), Chunker.chunks("---\na: 1\n---\n\n"));
        assertFalse(check("---\nnever closed\n").isEmpty());
    }

    /** Version 1's exact output: if this changes, so must {@link Chunker#VERSION}, or a re-run would no longer match what was stored. */
    @Test
    void theOutputOfThisVersionIsPinned() {
        assertEquals("1", Chunker.VERSION);
        assertEquals("e52339c69683efb9fcd95c364236570d1aa825904ee43b273a674ee522891144", Chunker.sha256(Chunker.chunks(sample(new Random(11), 400))));
    }

    @Test
    void anyTextKeepsTheRules() {
        for (int seed = 0; seed < 400; seed++) {
            check(sample(new Random(seed), 1 + seed % 90));
        }
    }

    @Test
    void theTimeGrowsWithTheText() {
        for (String hard : List.of("#", "# ", "|", "| a |\n|-|\n", "- ", "`", "```\n", "a. ", "\n", "x", "---\n")) {
            assertTimeout(Duration.ofSeconds(10), () -> check(hard.repeat(2_000_000 / hard.length())), hard.strip());
        }
    }

    private static List<Chunk> check(String t) {
        List<Chunk> c = Chunker.chunks(t);
        int at = c.isEmpty() ? 0 : Chunker.bodyStart(t);
        for (int i = 0; i < c.size(); i++) {
            Chunk x = c.get(i);
            assertEquals(i, x.ordinal());
            assertEquals(at, x.start(), "no overlap and no hole");
            assertTrue(x.end() > x.start());
            assertTrue(x.words() > 0 && x.words() <= Chunker.MAX, "words " + x.words());
            assertTrue(x.text().endsWith(t.substring(x.start(), x.end())));
            assertFalse(Character.isLowSurrogate(t.charAt(x.start())) && x.start() > 0 && Character.isHighSurrogate(t.charAt(x.start() - 1)), "a character is never cut");
            at = x.end();
        }
        if (!c.isEmpty()) {
            assertEquals(t.length(), at);
        }
        List<Chunk> again = Chunker.chunks(new String(t.toCharArray()));
        assertEquals(Chunker.sha256(c), Chunker.sha256(again));
        if (c.size() > 1) {
            assertNotEquals(Chunker.sha256(c), Chunker.sha256(c.subList(1, c.size())));
        }
        return c;
    }

    private static String words(int n) {
        return "word ".repeat(n).strip();
    }

    private static String sample(Random r, int lines) {
        String[] kinds = {"# Head", "### Deep head ###", "", "", "plain words here. And more!", "- item", "12) item", "| a | b |", "|---|:-:|", "| 1 | 2 |", "```",
            "~~~", "\u6f22\u5b57\u3002\u304b\u306a", "caf\u00e9\u00a0\ud83d\ude00", "   ", "---", "x".repeat(45), "\r"};
        StringBuilder b = new StringBuilder(r.nextInt(4) == 0 ? "---\nk: v\n---\n" : "");
        for (int i = 0; i < lines; i++) {
            b.append((kinds[r.nextInt(kinds.length)] + " ").repeat(1 + r.nextInt(r.nextInt(12) == 0 ? 400 : 3)).stripTrailing()).append('\n');
        }
        return b.toString();
    }
}
