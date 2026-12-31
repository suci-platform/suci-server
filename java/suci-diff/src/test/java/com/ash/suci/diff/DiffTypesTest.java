// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The diff's types (S16 §0): references of the section's shape and nothing else; items that refuse what the schema refuses; the mirror of an
 * item; counts as canonical JSON of numbers only; results that are DONE with a hash or TOO_LARGE with nothing; and no text, value or label in
 * any {@code toString}.
 */
class DiffTypesTest {

    static final String H1 = "1".repeat(64), H2 = "2".repeat(64);

    @Test
    void aReferenceIsOfItsSectionsShape() {
        assertEquals(Section.NUMBERS, new Ref.Fact(2, 7).section());
        assertEquals(Section.TRIPLES, new Ref.Quad(1, 2, 3, 4).section());
        assertEquals(Section.TEXT, new Ref.Passage(0, H1).section());
        assertThrows(IllegalArgumentException.class, () -> new Ref.Fact(4, 0));
        assertThrows(IllegalArgumentException.class, () -> new Ref.Fact(1, -1));
        assertThrows(IllegalArgumentException.class, () -> new Ref.Passage(0, "VaR EUR 12m"), "a hash, never text");
        assertThrows(IllegalArgumentException.class, () -> new Ref.Passage(0, "a".repeat(64).toUpperCase()));
    }

    @Test
    void anItemHasTheSidesOfItsKind() {
        assertThrows(IllegalArgumentException.class, () -> new DiffItem(Section.NUMBERS, 0, ItemKind.ADDED, Cause.CONTENT, new Ref.Fact(1, 0), null, null));
        assertThrows(IllegalArgumentException.class, () -> new DiffItem(Section.NUMBERS, 0, ItemKind.REMOVED, Cause.CONTENT, null, new Ref.Fact(1, 0), null));
        assertThrows(IllegalArgumentException.class, () -> new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 0), null, null));
        assertThrows(IllegalArgumentException.class, () -> new DiffItem(Section.TEXT, 0, ItemKind.ADDED, Cause.CONTENT, null, new Ref.Fact(1, 0), null),
                "a reference of another section");
        assertThrows(IllegalArgumentException.class, () -> new DiffItem(Section.TEXT, 0, ItemKind.MOVED, Cause.CONTENT, new Ref.Passage(0, H1),
                new Ref.Passage(3, H2), null), "a moved passage keeps its hash");
        assertThrows(IllegalArgumentException.class, () -> new DiffItem(Section.NUMBERS, 0, ItemKind.MOVED, Cause.CONTENT, new Ref.Fact(1, 0),
                new Ref.Fact(1, 0), null), "only passages move");
        assertThrows(IllegalArgumentException.class, () -> new DiffItem(Section.TEXT, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Passage(0, H1),
                new Ref.Passage(0, H1), null), "a changed passage has another hash");
        assertThrows(IllegalArgumentException.class, () -> new DiffItem(Section.TEXT, 0, ItemKind.CHANGED, Cause.EXTRACTOR, new Ref.Passage(0, H1),
                new Ref.Passage(0, H2), null), "a passage never differs by its extractor alone");
        assertThrows(IllegalArgumentException.class, () -> new DiffItem(Section.NUMBERS, 2, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 0),
                new Ref.Fact(1, 0), 2), "never under itself");
        assertThrows(IllegalArgumentException.class, () -> new DiffItem(Section.TRIPLES, 2, ItemKind.REMOVED, Cause.CONTENT, new Ref.Quad(1, 2, 3, 4),
                null, 0), "only numbers are listed under another");
        new DiffItem(Section.TEXT, 0, ItemKind.MOVED, Cause.CONTENT, new Ref.Passage(0, H1), new Ref.Passage(5, H1), null);
        new DiffItem(Section.NUMBERS, 1, ItemKind.CHANGED, Cause.EXTRACTOR, new Ref.Fact(2, 0), new Ref.Fact(2, 0), 0);
    }

    @Test
    void theMirrorSwapsTheSidesAndAnAdditionBecomesARemoval() {
        DiffItem added = new DiffItem(Section.TEXT, 4, ItemKind.ADDED, Cause.CONTENT, null, new Ref.Passage(9, H2), null);
        DiffItem mirrored = added.mirror();
        assertEquals(ItemKind.REMOVED, mirrored.kind());
        assertEquals(new Ref.Passage(9, H2), mirrored.a());
        assertEquals(added, mirrored.mirror(), "the mirror of the mirror is the item");
        DiffItem changed = new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 3), new Ref.Fact(1, 5), null);
        assertEquals(new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 5), new Ref.Fact(1, 3), null), changed.mirror());
    }

    @Test
    void onlyAChangedOrRemovedNumberOrTripleOfTheDocumentRipples() {
        assertTrue(new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 0), new Ref.Fact(1, 0), null).ripples());
        assertTrue(new DiffItem(Section.TRIPLES, 0, ItemKind.REMOVED, Cause.CONTENT, new Ref.Quad(1, 2, 3, 4), null, null).ripples());
        assertFalse(new DiffItem(Section.NUMBERS, 0, ItemKind.ADDED, Cause.CONTENT, null, new Ref.Fact(1, 0), null).ripples(), "an addition");
        assertFalse(new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.EXTRACTOR, new Ref.Fact(2, 0), new Ref.Fact(2, 0), null).ripples(),
                "an extractor's change");
        assertFalse(new DiffItem(Section.TEXT, 0, ItemKind.REMOVED, Cause.CONTENT, new Ref.Passage(0, H1), null, null).ripples(), "a passage");
    }

    @Test
    void countsAreCanonicalJsonOfNumbersOnly() {
        List<DiffItem> items = List.of(
                new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 0), new Ref.Fact(1, 0), null),
                new DiffItem(Section.NUMBERS, 1, ItemKind.CHANGED, Cause.EXTRACTOR, new Ref.Fact(2, 0), new Ref.Fact(2, 1), null),
                new DiffItem(Section.TEXT, 0, ItemKind.ADDED, Cause.CONTENT, null, new Ref.Passage(2, H2), null));
        Counts c = Counts.of(items);
        assertEquals(2, c.get(Section.NUMBERS, ItemKind.CHANGED));
        assertEquals(1, c.extractor(Section.NUMBERS));
        assertEquals("{\"NUMBERS\":{\"ADDED\":0,\"REMOVED\":0,\"CHANGED\":2,\"MOVED\":0,\"EXTRACTOR\":1},"
                + "\"TRIPLES\":{\"ADDED\":0,\"REMOVED\":0,\"CHANGED\":0,\"MOVED\":0,\"EXTRACTOR\":0},"
                + "\"TEXT\":{\"ADDED\":1,\"REMOVED\":0,\"CHANGED\":0,\"MOVED\":0,\"EXTRACTOR\":0}}", c.toJson());
        assertEquals(c, Counts.of(List.copyOf(items).reversed()), "the order of the items does not change the counts");
    }

    @Test
    void aResultIsDoneWithItsHashOrTooLargeWithNothing() {
        assertThrows(IllegalArgumentException.class, () -> new DiffResult(DiffState.DONE, false, false, null, Counts.of(List.of()), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new DiffResult(DiffState.PENDING, false, false, null, null, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new DiffResult(DiffState.TOO_LARGE, true, false, null, null, List.of()));
        assertEquals(DiffState.TOO_LARGE, DiffResult.tooLarge().state());
        assertEquals(H1, new DiffResult(DiffState.DONE, true, true, H1, Counts.of(List.of()), List.of()).diffSha256());
    }

    @Test
    void noToStringCarriesTextValuesOrLabels() {
        Side.Passage p = new Side.Passage(0, H1, "TEXT", "The VaR limit is EUR 12m.");
        Side.Fact f = new Side.Fact(2, 0, "LIMIT", "urn:subject:desk", "urn:concept:var", "<=", new BigDecimal("12000000"), null, null, null, "EUR",
                null, null, "char=17,24", 0, "tier2-fp");
        Side side = new Side(UUID.randomUUID(), 4, List.of(p), List.of(f), List.of(new Ref.Quad(1, 2, 3, 4)), List.of("urn:onto:v1"));
        for (String s : List.of(p.toString(), f.toString(), side.toString())) {
            for (String secret : List.of("VaR", "12m", "12000000", "EUR", "urn:concept:var", "urn:subject:desk", "LIMIT", "urn:onto")) {
                assertFalse(s.contains(secret), s + " holds " + secret);
            }
        }
        assertEquals(new Ref.Passage(0, H1), p.ref());
        assertEquals(new Ref.Fact(2, 0), f.ref());
    }

    @Test
    void theNamesAreTheSchemas() {
        assertEquals("semantic-diff-1", SemanticDiff.ALGO);
        assertEquals("edition.compare", DiffVocabulary.COMPARE);
        assertEquals("diff.compute", DiffVocabulary.WORK);
        assertEquals(List.of("NUMBERS", "TRIPLES", "TEXT"), java.util.Arrays.stream(Section.values()).map(Enum::name).toList(), "numbers first");
    }
}
