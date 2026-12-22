// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The stated R2 limits (S11 search speed; LIMITS): a carved scope up to 20,000 passages has the usual lane budget, a larger one 3 s; over
 * 400,000 its words lane is skipped; over 2,000,000 it is refused; a reader of every Library whole is neither, whatever the installation's size; the past has its own cap.
 */
class SearchLimitsTest {

    static final SubtreeScope NODES = new SubtreeScope(List.of(CallNumber.parse("o=Bank")), List.of());

    static KeywordSearch.Scope planned(long passages, boolean everything) {
        return new KeywordSearch.Scope(NODES, null, null, null, null, passages, everything);
    }

    @Test
    void aCarvedScopeHasTheUsualBudgetThenThreeSecondsThenIsRefused() {
        assertEquals(500, LibrarySearch.budget(planned(20_000, false), 500));
        assertEquals(3_000, LibrarySearch.budget(planned(20_001, false), 500));
        assertEquals(3_000, LibrarySearch.budget(planned(2_000_000, false), 500));
        assertFalse(LibrarySearch.tooWide(planned(2_000_000, false)));
        assertTrue(LibrarySearch.tooWide(planned(2_000_001, false)));
        assertEquals(5_000, LibrarySearch.budget(planned(100_000, false), 5_000), "a larger configured budget is kept");
    }

    @Test
    void wordsAreSkippedOverFourHundredThousandPassagesByTheScopesSizeAlone() {
        assertFalse(LibrarySearch.wordsSkipped(planned(400_000, false)));
        assertTrue(LibrarySearch.wordsSkipped(planned(400_001, false)));
        assertFalse(LibrarySearch.wordsSkipped(planned(0, true)), "a reader of every Library takes the index route");
        assertEquals(1, LibrarySearch.WORDS_SKIPPED.split("[.!?] ").length, "one sentence");
    }

    @Test
    void aReaderOfEverythingIsNeitherRefusedNorGivenTheLongerBudget() {
        assertFalse(LibrarySearch.wordsSkipped(planned(0, true)));
        assertFalse(LibrarySearch.tooWide(planned(0, true)));
        assertEquals(500, LibrarySearch.budget(planned(0, true), 500));
    }

    @Test
    void theRoutesFollowWhetherAnythingIsHidden() {
        assertEquals(MeaningLane.Route.UNFILTERED, MeaningLane.route(planned(0, true)));
        assertEquals(WordsLane.Route.STOP, WordsLane.route(planned(0, true)));
        for (long passages : new long[] {0, 1_000, 80_001, 2_000_000}) {
            assertEquals(MeaningLane.Route.EXACT, MeaningLane.route(planned(passages, false)), "carved, " + passages);
            assertEquals(WordsLane.Route.SCOPE, WordsLane.route(planned(passages, false)), "carved, " + passages);
        }
    }

    @Test
    void thePastIsNotPlannedHere() {
        Instant at = Instant.now();
        KeywordSearch.Scope past = new KeywordSearch.Scope(NODES, at, at, null, null, 3_000_000, false);
        assertFalse(LibrarySearch.tooWide(past));
        assertEquals(500, LibrarySearch.budget(past, 500));
        assertEquals(MeaningLane.Route.AS_OF, MeaningLane.route(past));
    }
}
