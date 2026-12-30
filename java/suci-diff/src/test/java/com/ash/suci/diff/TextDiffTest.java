// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import static com.ash.suci.diff.Fx.passages;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The text section (S16 §1): equal hashes align first, an equal hash outside the alignment is MOVED, unmatched passages pair at a shingle
 * overlap of one half as CHANGED, the rest are ADDED or REMOVED, in the new Edition's reading order; and the word marks shown for a pair.
 */
class TextDiffTest {

    static final String P1 = "Scope: this policy applies to every trading desk of the bank.";
    static final String P2 = "Limits are set by the risk committee and reviewed every year.";
    static final String P3 = "Breaches are reported to the chief risk officer within one day.";
    static final String P3B = "Breaches are reported to the chief risk officer within two days.";
    static final String P4 = "Appendix: definitions of the terms used in this policy.";

    static List<TextDiff.Pending> items(List<Side.Passage> a, List<Side.Passage> b) {
        return TextDiff.diff(a, b).items();
    }

    @Test
    void theSameTextMakesNoItem() {
        assertTrue(items(passages(P1, P2, P3), passages(P1, P2, P3)).isEmpty());
    }

    @Test
    void anEqualHashOutsideTheAlignmentIsMoved() {
        List<TextDiff.Pending> r = items(passages(P1, P2, P3, P4), passages(P1, P3, P4, P2));
        assertEquals(List.of(new TextDiff.Pending(ItemKind.MOVED, 1, 3)), r);
    }

    @Test
    void anOverlapOfOneHalfPairsAsChangedAndLessIsARemovalAndAnAddition() {
        List<TextDiff.Pending> changed = items(passages(P1, P2, P3), passages(P1, P2, P3B));
        assertEquals(List.of(new TextDiff.Pending(ItemKind.CHANGED, 2, 2)), changed);
        List<TextDiff.Pending> replaced = items(passages(P1, P2, P3), passages(P1, P2, P4));
        assertEquals(List.of(new TextDiff.Pending(ItemKind.REMOVED, 2, -1), new TextDiff.Pending(ItemKind.ADDED, -1, 2)), replaced);
    }

    /** Reading order of the new Edition: an addition at its place, a removal right after the last aligned passage before it. */
    @Test
    void itemsFollowTheNewEditionsOrder() {
        List<TextDiff.Pending> r = items(passages(P1, P2, P3), passages(P4, P1, P3));
        assertEquals(List.of(new TextDiff.Pending(ItemKind.ADDED, -1, 0), new TextDiff.Pending(ItemKind.REMOVED, 1, -1)), r);
    }

    @Test
    void aChangedPairHasItsWordsAligned() {
        TextDiff.Result r = TextDiff.diff(passages(P1, P3), passages(P1, P3B));
        assertTrue(r.mapped()[1]);
        assertFalse(r.coarse());
        List<Words.Mark> marks = Words.marks(P3, P3B);
        assertEquals(List.of(new Words.Mark('-', "one"), new Words.Mark('-', "day."), new Words.Mark('+', "two"), new Words.Mark('+', "days.")),
                marks.stream().filter(m -> m.op() != '=').toList());
        assertEquals(9, marks.stream().filter(m -> m.op() == '=').count());
    }

    @Test
    void theLongestCommonSubsequenceIsLongest() {
        int[] x = {1, 2, 3, 4, 5, 6, 7, 8}, y = {2, 9, 4, 6, 10, 8, 1};
        Lcs.Result r = Lcs.of(x, y, 1_000_000);
        assertFalse(r.anchored());
        assertEquals(4, r.size(), "2 4 6 8");
        for (int k = 0; k < r.size(); k++) {
            assertEquals(x[r.a()[k]], y[r.b()[k]]);
        }
        Lcs.Result cut = Lcs.of(x, y, 1);
        assertTrue(cut.anchored(), "past its budget the alignment falls back to anchors");
        for (int k = 0; k < cut.size(); k++) {
            assertEquals(x[cut.a()[k]], y[cut.b()[k]]);
        }
    }
}
