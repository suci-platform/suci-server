// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import static com.ash.suci.diff.Fx.at;
import static com.ash.suci.diff.Fx.fact;
import static com.ash.suci.diff.Fx.passages;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The pairing rules of the numbers (S16 §1): the whole key first, then the table cell in an aligned passage, then the same word offset in an
 * aligned pair, the rest added or removed; several tiers of one fact under the preferred tier; extractor-only changes apart; no conversion.
 */
class NumberPairsTest {

    static final String OLD = "The VaR limit for the trading desk is EUR 12m at 99% confidence over one day.";
    static final String NEW = "The VaR limit for the trading desk is EUR 10m at 99% confidence over one day.";
    static final String TITLE = "Market Risk Limits Policy";

    static DiffResult diff(Side a, Side b) {
        return SemanticDiff1.INSTANCE.diff(a, b, Fx.NONE);
    }

    /** The Test Strategy's case: VaR EUR 12m to 10m, the same desk and concept. The number is shown first, as a change of the document. */
    @Test
    void theSameWholeKeyPairsAndTheNumberIsShownFirst() {
        List<Side.Passage> pa = passages(TITLE, OLD), pb = passages(TITLE, NEW);
        DiffResult r = diff(Fx.a(pa, List.of(fact(1, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "EUR", null, at(pa, 1, "12m"), 1, "t1-v1"))),
                Fx.b(pb, List.of(fact(1, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "10000000", null, "EUR", null, at(pb, 1, "10m"), 1, "t1-v1"))));
        DiffItem first = r.items().getFirst();
        assertEquals(Section.NUMBERS, first.section(), "numbers first");
        assertEquals(ItemKind.CHANGED, first.kind());
        assertEquals(Cause.CONTENT, first.cause());
        assertEquals(new Ref.Fact(1, 0), first.a());
        assertTrue(first.ripples());
        assertEquals(1, Fx.section(r, Section.NUMBERS).size());
        assertEquals(List.of(ItemKind.CHANGED), Fx.section(r, Section.TEXT).stream().map(DiffItem::kind).toList(), "the passage pair, changed");
    }

    @Test
    void anEqualNumberMakesNoItem() {
        List<Side.Passage> pa = passages(TITLE, OLD);
        Side.Fact f = fact(1, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000.00", null, "EUR", null, at(pa, 1, "12m"), 1, "t1-v1");
        Side.Fact g = fact(1, 3, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "EUR", null, at(pa, 1, "12m"), 1, "t1-v1");
        assertTrue(diff(Fx.a(pa, List.of(f)), Fx.b(pa, List.of(g))).items().isEmpty(), "12000000.00 is 12000000, and the ordinal is no change");
    }

    /** A key two facts of one Edition share names no single fact: it pairs nothing, and the word offset decides. */
    @Test
    void aKeyThatNamesTwoFactsDoesNotPair() {
        List<Side.Passage> pa = passages(TITLE, OLD), pb = passages(TITLE, NEW);
        DiffResult r = diff(Fx.a(pa, List.of(fact(1, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "EUR", null, at(pa, 1, "12m"), 1, "t1"),
                fact(1, 1, "LIMIT", "urn:desk:fx", "urn:concept:var", "99", null, null, null, at(pa, 1, "99%"), 1, "t1"))),
                Fx.b(pb, List.of(fact(1, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "10000000", null, "EUR", null, at(pb, 1, "10m"), 1, "t1"))));
        List<DiffItem> n = Fx.section(r, Section.NUMBERS);
        assertEquals(List.of(ItemKind.CHANGED, ItemKind.REMOVED), n.stream().map(DiffItem::kind).toList());
        assertEquals(new Ref.Fact(1, 0), n.get(0).a(), "paired by its word offset, carried across the changed pair");
        assertEquals(new Ref.Fact(1, 1), n.get(1).a());
    }

    /** No concept: the same table cell, in a table passage the text diff aligned, pairs even where the word offsets would not. */
    @Test
    void theSameTableCellPairsInAnAlignedPassage() {
        String t1 = "| Desk | Limit | Owner |\n| FX | 12m | Treasury |\n| Rates | 5m | Treasury |\n| Credit | 7m | Treasury |";
        String t2 = "| Desk | Limit | Owner |\n| FX | 10m | Treasury |\n| Rates | 5m | Treasury |\n| Credit | 7m | Treasury |";
        List<Side.Passage> pa = passages(TITLE, t1), pb = passages(TITLE, t2);
        DiffResult r = diff(Fx.a(pa, List.of(fact(2, 0, "AMOUNT", null, null, "12000000", null, "EUR", "t=0,r=1,c=1", at(pa, 1, "12m"), 1, "t2"))),
                Fx.b(pb, List.of(fact(2, 4, "AMOUNT", null, null, "10000000", null, "EUR", "t=0,r=1,c=1", at(pb, 1, "Treasury"), 1, "t2"))));
        List<DiffItem> n = Fx.section(r, Section.NUMBERS);
        assertEquals(1, n.size());
        assertEquals(ItemKind.CHANGED, n.getFirst().kind());
        assertEquals(new Ref.Fact(2, 4), n.getFirst().b());
    }

    /** No concept and no table: the same kind at the same word offset in an aligned pair pairs; anywhere else it is a removal and an addition. */
    @Test
    void theSameWordOffsetPairsAndAnotherOffsetDoesNot() {
        List<Side.Passage> pa = passages(TITLE, OLD), pb = passages(TITLE, NEW);
        Side.Fact old = fact(1, 0, "AMOUNT", null, null, "12000000", null, "EUR", null, at(pa, 1, "12m"), 1, "t1");
        DiffResult same = diff(Fx.a(pa, List.of(old)), Fx.b(pb, List.of(fact(1, 0, "AMOUNT", null, null, "10000000", null, "EUR", null, at(pb, 1, "10m"), 1, "t1"))));
        assertEquals(List.of(ItemKind.CHANGED), Fx.section(same, Section.NUMBERS).stream().map(DiffItem::kind).toList());
        DiffResult elsewhere = diff(Fx.a(pa, List.of(old)), Fx.b(pb, List.of(fact(1, 0, "AMOUNT", null, null, "10000000", null, "EUR", null, at(pb, 1, "one"), 1, "t1"))));
        assertEquals(List.of(ItemKind.REMOVED, ItemKind.ADDED), Fx.section(elsewhere, Section.NUMBERS).stream().map(DiffItem::kind).toList());
        DiffResult otherKind = diff(Fx.a(pa, List.of(old)), Fx.b(pb, List.of(fact(1, 0, "PERCENT", null, null, "10000000", null, "EUR", null, at(pb, 1, "10m"), 1, "t1"))));
        assertEquals(List.of(ItemKind.REMOVED, ItemKind.ADDED), Fx.section(otherKind, Section.NUMBERS).stream().map(DiffItem::kind).toList(),
                "a date and an amount at one place are not one fact");
    }

    /** A passage that is not aligned carries no number across. */
    @Test
    void aPassageReplacedWholeCarriesNoNumber() {
        List<Side.Passage> pa = passages(TITLE, OLD), pb = passages(TITLE, "Nothing here resembles the old sentence 10m at all, not one word.");
        DiffResult r = diff(Fx.a(pa, List.of(fact(1, 0, "AMOUNT", null, null, "12000000", null, "EUR", null, at(pa, 1, "12m"), 1, "t1"))),
                Fx.b(pb, List.of(fact(1, 0, "AMOUNT", null, null, "10000000", null, "EUR", null, at(pb, 1, "10m"), 1, "t1"))));
        assertEquals(List.of(ItemKind.REMOVED, ItemKind.ADDED), Fx.section(r, Section.NUMBERS).stream().map(DiffItem::kind).toList());
        assertEquals(List.of(ItemKind.REMOVED, ItemKind.ADDED), Fx.section(r, Section.TEXT).stream().map(DiffItem::kind).toList(),
                "the old passage, then the new one in its place");
    }

    /** Several tiers of one fact: the tier preferred (Tier 1) stands for it, the other is listed under it. */
    @Test
    void theOtherTiersAreListedUnderThePreferredOne() {
        List<Side.Passage> pa = passages(TITLE, OLD), pb = passages(TITLE, NEW);
        DiffResult r = diff(Fx.a(pa, List.of(fact(2, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "EUR", null, at(pa, 1, "12m"), 1, "t2-a"),
                fact(1, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "EUR", null, at(pa, 1, "12m"), 1, "t1"))),
                Fx.b(pb, List.of(fact(1, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "10000000", null, "EUR", null, at(pb, 1, "10m"), 1, "t1"),
                        fact(2, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "10000000", null, "EUR", null, at(pb, 1, "10m"), 1, "t2-a"))));
        List<DiffItem> n = Fx.section(r, Section.NUMBERS);
        assertEquals(2, n.size());
        assertEquals(new Ref.Fact(1, 0), n.get(0).a());
        assertNull(n.get(0).under());
        assertEquals(new Ref.Fact(2, 0), n.get(1).a());
        assertEquals(0, n.get(1).under());
    }

    /**
     * A new extractor over unchanged text: the passage's hash is the same on both sides and only the fingerprint moved, so the change is the
     * reading's. Shown apart (cause EXTRACTOR), it starts no ripple. The same change in changed text is the document's.
     */
    @Test
    void anExtractorOnlyChangeIsShownApartAndStartsNoRipple() {
        List<Side.Passage> pa = passages(TITLE, OLD);
        DiffResult r = diff(Fx.a(pa, List.of(fact(2, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "EUR", null, at(pa, 1, "12m"), 1, "fp-A"))),
                Fx.b(pa, List.of(fact(2, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12500000", null, "EUR", null, at(pa, 1, "12m"), 1, "fp-B"),
                        fact(2, 1, "PERCENT", null, null, "99", null, null, null, at(pa, 1, "99%"), 1, "fp-B"))));
        List<DiffItem> n = Fx.section(r, Section.NUMBERS);
        assertEquals(2, n.size());
        assertTrue(n.stream().allMatch(i -> i.cause() == Cause.EXTRACTOR), "the text is the same: the reading changed");
        assertTrue(n.stream().noneMatch(DiffItem::ripples));
        assertEquals(2, r.counts().extractor(Section.NUMBERS));
        assertTrue(Fx.section(r, Section.TEXT).isEmpty());

        List<Side.Passage> pb = passages(TITLE, NEW);
        DiffResult content = diff(Fx.a(pa, List.of(fact(2, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "EUR", null, at(pa, 1, "12m"), 1, "fp-A"))),
                Fx.b(pb, List.of(fact(2, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "10000000", null, "EUR", null, at(pb, 1, "10m"), 1, "fp-B"))));
        assertEquals(Cause.CONTENT, Fx.section(content, Section.NUMBERS).getFirst().cause(), "the text changed too: the document's change");
    }

    /** The same extractor over the same text finds the same facts; a fact it did not find before is the document's only if the text moved. */
    @Test
    void anAdditionInUnchangedTextBySameExtractorIsTheDocuments() {
        List<Side.Passage> pa = passages(TITLE, OLD);
        DiffResult r = diff(Fx.a(pa, List.of(fact(2, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "EUR", null, at(pa, 1, "12m"), 1, "fp-A"))),
                Fx.b(pa, List.of(fact(2, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "EUR", null, at(pa, 1, "12m"), 1, "fp-A"),
                        fact(2, 1, "PERCENT", null, null, "99", null, null, null, at(pa, 1, "99%"), 1, "fp-A"))));
        assertEquals(Cause.CONTENT, Fx.section(r, Section.NUMBERS).getFirst().cause());
    }

    /** A change of unit or currency is a change; a difference and a percentage are given only when both are the same: no conversion. */
    @Test
    void noConversionEver() {
        List<Side.Passage> pa = passages(TITLE, OLD);
        Side.Fact eur = fact(1, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "EUR", null, at(pa, 1, "12m"), 1, "t1");
        Side.Fact usd = fact(1, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "12000000", null, "USD", null, at(pa, 1, "12m"), 1, "t1");
        Side.Fact eur10 = fact(1, 0, "LIMIT", "urn:desk:fx", "urn:concept:var", "10000000", null, "EUR", null, at(pa, 1, "12m"), 1, "t1");
        assertTrue(NumberPairs.changed(eur, usd), "the same figure in another currency is another figure");
        Map<String, Object> m = new LinkedHashMap<>();
        DiffReader.difference(m, eur, usd);
        assertTrue(m.isEmpty(), "no difference across currencies");
        DiffReader.difference(m, eur, eur10);
        assertEquals("-2000000", m.get("difference"));
        assertEquals("-16.67", m.get("percent"));
        assertFalse(NumberPairs.changed(eur, eur));
    }
}
