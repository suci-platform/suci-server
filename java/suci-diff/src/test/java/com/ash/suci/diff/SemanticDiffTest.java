// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import static com.ash.suci.diff.Fx.at;
import static com.ash.suci.diff.Fx.fact;
import static com.ash.suci.diff.Fx.passages;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@code semantic-diff-1} whole (S16 §1, §6): the same input gives the same diff and the same hash on every run and in any input order; (b, a)
 * is the mirror of (a, b); the caps (100,000 passages: TOO_LARGE; 20,000 passages or 2,000 word-marked pairs: coarse); triples of an
 * unchanged text are the reading's; and nothing of the text reaches the hash.
 */
class SemanticDiffTest {

    static final SemanticDiff ALGO = SemanticDiff1.INSTANCE;

    /** Two Editions with a little of everything: numbers by key, by cell and by place, triples, moved, changed, added and removed text. */
    static Side[] world() {
        String title = "Market Risk Limits Policy", p1 = "The VaR limit for the trading desk is EUR 12m at 99% confidence over one day.",
                p1b = "The VaR limit for the trading desk is EUR 10m at 99% confidence over one day.",
                p2 = "Stress losses may not exceed EUR 40m in any quarter of the financial year.", x = "Breaches are reported within one business day.",
                y = "Escalation goes to the board risk committee.", m = "Appendix: the terms used in this policy are defined in the glossary.",
                p5 = "A new rule on concentration applies from next year.";
        // the longest common run is title, x, y (three), not title, m (two): m moved; p1 changed in place; p2 removed; p5 added
        List<Side.Passage> pa = passages(title, m, x, y, p1, p2), pb = passages(title, x, y, m, p1b, p5);
        List<Side.Fact> fa = List.of(fact(1, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "EUR", null, at(pa, 4, "12m"), 4, "t1"),
                fact(2, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "EUR", null, at(pa, 4, "12m"), 4, "t2"),
                fact(1, 1, "AMOUNT", null, null, "40000000", null, "EUR", null, at(pa, 5, "40m"), 5, "t1"),
                fact(1, 2, "DURATION", null, null, "1", "d", null, null, at(pa, 2, "one"), 2, "t1"));
        List<Side.Fact> fb = List.of(fact(1, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "10000000", null, "EUR", null, at(pb, 4, "10m"), 4, "t1"),
                fact(2, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "10000000", null, "EUR", null, at(pb, 4, "10m"), 4, "t2"),
                fact(1, 1, "DURATION", null, null, "1", "d", null, null, at(pb, 1, "one"), 1, "t1"));
        List<Ref.Quad> qa = List.of(new Ref.Quad(1, 10, 20, 30), new Ref.Quad(1, 10, 21, 31), new Ref.Quad(1, 91, 20, 30), new Ref.Quad(1, 10, 22, 91));
        List<Ref.Quad> qb = List.of(new Ref.Quad(2, 10, 20, 30), new Ref.Quad(2, 10, 21, 32), new Ref.Quad(2, 81, 20, 30), new Ref.Quad(2, 10, 22, 81));
        return new Side[] {Fx.side(Fx.CARD_A, 4, pa, fa, qa), Fx.side(Fx.CARD_B, 5, pb, fb, qb)};
    }

    static final Terms TERMS = Fx.terms(Set.of(91L, 81L), Set.of(21L));

    @Test
    void theSameInputGivesTheSameDiffOnEveryRunAndInAnyOrder() {
        Side[] w = world();
        DiffResult first = ALGO.diff(w[0], w[1], TERMS);
        assertEquals(DiffState.DONE, first.state());
        Random shuffle = new Random(16);
        for (int run = 0; run < 20; run++) {
            DiffResult again = ALGO.diff(shuffled(w[0], shuffle), shuffled(w[1], shuffle), TERMS);
            assertEquals(first.diffSha256(), again.diffSha256(), "run " + run);
            assertEquals(first.items(), again.items());
            assertEquals(first.counts().toJson(), again.counts().toJson());
        }
        assertEquals(List.of(Section.NUMBERS, Section.TRIPLES, Section.TEXT),
                first.items().stream().map(DiffItem::section).distinct().toList(), "numbers first, then triples, then text");
    }

    private static Side shuffled(Side s, Random r) {
        List<Side.Passage> p = new ArrayList<>(s.passages());
        List<Side.Fact> f = new ArrayList<>(s.facts());
        List<Ref.Quad> q = new ArrayList<>(s.quads());
        Collections.shuffle(p, r);
        Collections.shuffle(f, r);
        Collections.shuffle(q, r);
        return new Side(s.card(), s.version(), p, f, q, s.ontologyVersions());
    }

    @Test
    void theWorldDiffsAsExpected() {
        Side[] w = world();
        DiffResult r = ALGO.diff(w[0], w[1], TERMS);
        List<DiffItem> n = Fx.section(r, Section.NUMBERS);
        assertEquals(List.of(ItemKind.CHANGED, ItemKind.CHANGED, ItemKind.REMOVED), n.stream().map(DiffItem::kind).toList(),
                "VaR in two tiers, the stress limit gone with its passage; the unchanged duration makes no item");
        assertEquals(0, n.get(1).under());
        List<DiffItem> t = Fx.section(r, Section.TRIPLES);
        assertEquals(List.of(ItemKind.CHANGED), t.stream().map(DiffItem::kind).toList(), "single-valued 21; the blank-node part is the same");
        assertEquals(Cause.CONTENT, t.getFirst().cause());
        List<DiffItem> x = Fx.section(r, Section.TEXT);
        assertEquals(List.of(ItemKind.REMOVED, ItemKind.MOVED, ItemKind.CHANGED, ItemKind.ADDED), x.stream().map(DiffItem::kind).toList(),
                "in the new Edition's order, the removal after the last aligned passage before it");
        assertFalse(r.coarse());
        assertFalse(r.ontologiesDiffer());
    }

    @Test
    void theOtherWayRoundIsTheMirror() {
        Side[] w = world();
        DiffResult ab = ALGO.diff(w[0], w[1], TERMS), ba = ALGO.diff(w[1], w[0], TERMS);
        assertEquals(ab.items().stream().map(DiffItem::mirror).toList(), ba.items());
        assertEquals(SemanticDiff1.mirror(ab).diffSha256(), ba.diffSha256());
        assertNotEquals(ab.diffSha256(), ba.diffSha256());
        assertEquals(ab.counts().get(Section.TEXT, ItemKind.ADDED), ba.counts().get(Section.TEXT, ItemKind.REMOVED));
    }

    /**
     * Triples that differ over a text that did not are the reading's when a run that reads it moved; with nothing moved they are the
     * document's, which ripples more, never less (S16 review L1).
     */
    @Test
    void triplesOverAnUnchangedTextAreTheReadingsOnlyWhenARunMoved() {
        List<Side.Passage> p = passages("One passage that stays exactly as it was.");
        Side a = Fx.side(Fx.CARD_A, 1, p, List.of(), List.of(new Ref.Quad(1, 10, 20, 30)));
        Side b = Fx.side(Fx.CARD_B, 2, p, List.of(), List.of(new Ref.Quad(2, 10, 20, 31)));
        Terms moved = new Terms() {
            @Override
            public boolean blank(long term) {
                return false;
            }

            @Override
            public boolean singleValued(long predicate) {
                return false;
            }

            @Override
            public boolean runsDiffer() {
                return true;
            }
        };
        DiffResult r = ALGO.diff(a, b, moved);
        assertTrue(r.items().stream().allMatch(i -> i.cause() == Cause.EXTRACTOR));
        assertTrue(r.items().stream().noneMatch(DiffItem::ripples));
        DiffResult same = ALGO.diff(a, b, Fx.NONE);
        assertTrue(same.items().stream().allMatch(i -> i.cause() == Cause.CONTENT), "no run moved: the document's");
    }

    @Test
    void differentOntologyVersionsAreSaid() {
        List<Side.Passage> p = passages("Same.");
        DiffResult r = ALGO.diff(new Side(Fx.CARD_A, 1, p, List.of(), List.of(), List.of("urn:onto:v1")),
                new Side(Fx.CARD_B, 2, p, List.of(), List.of(), List.of("urn:onto:v2")), Fx.NONE);
        assertTrue(r.ontologiesDiffer());
    }

    /** The hash is over references: two diffs with the same references and different text have the same hash. */
    @Test
    void theHashIsOfReferencesOnly() {
        List<DiffItem> items = List.of(new DiffItem(Section.TEXT, 0, ItemKind.ADDED, Cause.CONTENT, null, new Ref.Passage(3, "a".repeat(64)), null));
        String h = SemanticDiff1.sha256(items, false, false);
        assertEquals(h, SemanticDiff1.sha256(List.copyOf(items), false, false));
        assertNotEquals(h, SemanticDiff1.sha256(items, true, false), "coarse is part of what the diff says");
    }

    @Test
    void pastOneHundredThousandPassagesTheDiffIsTooLarge() {
        List<Side.Passage> big = new ArrayList<>(Caps.MAX_PASSAGES + 1);
        String h = "b".repeat(64);
        for (int i = 0; i <= Caps.MAX_PASSAGES; i++) {
            big.add(new Side.Passage(i, h, "TEXT", ""));
        }
        DiffResult r = ALGO.diff(Fx.side(Fx.CARD_A, 1, big, List.of(), List.of()), Fx.side(Fx.CARD_B, 2, passages("x"), List.of(), List.of()), Fx.NONE);
        assertEquals(DiffResult.tooLarge(), r);
    }

    @Test
    void pastTwentyThousandPassagesTheDiffIsCoarse() {
        List<Side.Passage> many = new ArrayList<>(Caps.FINE_PASSAGES + 1);
        for (int i = 0; i <= Caps.FINE_PASSAGES; i++) {
            String text = "passage number " + i;
            many.add(new Side.Passage(i, Fx.sha(text), "TEXT", text));
        }
        DiffResult r = ALGO.diff(Fx.side(Fx.CARD_A, 1, many, List.of(), List.of()), Fx.side(Fx.CARD_B, 2, many, List.of(), List.of()), Fx.NONE);
        assertTrue(r.coarse());
        assertTrue(r.items().isEmpty());
        DiffResult fine = ALGO.diff(Fx.side(Fx.CARD_A, 1, many.subList(0, Caps.FINE_PASSAGES), List.of(), List.of()),
                Fx.side(Fx.CARD_B, 2, many.subList(0, Caps.FINE_PASSAGES), List.of(), List.of()), Fx.NONE);
        assertFalse(fine.coarse());
    }

    @Test
    void pastTwoThousandChangedPairsTheDiffIsCoarse() {
        assertFalse(changedPairs(Caps.WORD_MARKED_PAIRS).coarse());
        DiffResult past = changedPairs(Caps.WORD_MARKED_PAIRS + 1);
        assertTrue(past.coarse());
        assertEquals(Caps.WORD_MARKED_PAIRS + 1, past.counts().get(Section.TEXT, ItemKind.CHANGED), "every pair is still shown, whole");
    }

    /** n changed pairs, each between two unchanged passages so that each pair is alone in its stretch. */
    private static DiffResult changedPairs(int n) {
        List<Side.Passage> a = new ArrayList<>(), b = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String anchor = "anchor " + i + " stays the same";
            String old = "item " + i + " alpha beta gamma delta epsilon zeta eta theta old", now = "item " + i + " alpha beta gamma delta epsilon zeta eta theta new";
            a.add(new Side.Passage(a.size(), Fx.sha(anchor), "TEXT", anchor));
            a.add(new Side.Passage(a.size(), Fx.sha(old), "TEXT", old));
            b.add(new Side.Passage(b.size(), Fx.sha(anchor), "TEXT", anchor));
            b.add(new Side.Passage(b.size(), Fx.sha(now), "TEXT", now));
        }
        return ALGO.diff(Fx.side(Fx.CARD_A, 1, a, List.of(), List.of()), Fx.side(Fx.CARD_B, 2, b, List.of(), List.of()), Fx.NONE);
    }
}
