// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.Connection;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The stated R2 limits (S11 search speed; LIMITS): a carved scope up to 20,000 passages has the usual lane budget, a larger one 3 s; over
 * 400,000 its words lane is skipped; over 2,000,000 it is refused, and so is a Card too fine for keys, now and as of; a reader of every Library whole is neither, whatever the installation's size; the past has its own cap.
 */
class SearchLimitsTest {

    static final SubtreeScope NODES = new SubtreeScope(List.of(CallNumber.parse("o=Bank")), List.of());

    static KeywordSearch.Scope planned(long passages, boolean everything) {
        return new KeywordSearch.Scope(NODES, null, null, null, null, passages, everything);
    }

    @Test
    void theProductionProfileRefusesGinFirstWordsAndDevelopmentAllowsIt() {
        String refusal = LibrarySearch.ginFirstRefusal(" Production ", true);
        assertTrue(refusal != null && refusal.startsWith("suci.search.words-gin-first is on") && refusal.endsWith(")."), refusal);
        assertEquals(null, LibrarySearch.ginFirstRefusal("production", false));
        assertEquals(null, LibrarySearch.ginFirstRefusal("", true));
        assertEquals(null, LibrarySearch.ginFirstRefusal(null, true));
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
            assertEquals(WordsLane.Route.GIN, WordsLane.route(planned(passages, false), true), "carved, GIN-first on, " + passages);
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

    /**
     * The refusal over 2,000,000 passages at its threshold, on a database (S12 §4a item 3: the 1M bench cannot reach it): the scope's passages
     * are summed from {@code chunk_index_documents} by the cover's keys, so two documents counted as a million each are exactly at the bound
     * (answered, by meaning only), and one passage more is refused; the reader of every Library, counting nothing, is neither.
     */
    @Test
    void aCarvedScopeIsRefusedOnePassagePastTwoMillionAndNotAtIt() throws Exception {
        SearchDb db = SearchDb.create();
        try {
            db.node("o=Bank", NodeType.LIBRARY);
            db.node("o=Other", NodeType.LIBRARY);
            db.node("ou=Risk,o=Bank", NodeType.WING);
            db.node("ou=S,ou=Risk,o=Bank", NodeType.STACK);
            List<java.util.UUID> docs = new java.util.ArrayList<>();
            try (Connection c = db.ds.getConnection()) {
                for (String doc : List.of("cn=A", "cn=B")) {
                    java.util.UUID v = db.node(doc + ",ou=S,ou=Risk,o=Bank", NodeType.VOLUME);
                    db.publish(c, v, "en", Collections.nCopies(2, List.of("word")));
                    docs.add(v);
                }
            }
            SubtreeScope bank = new SubtreeScope(List.of(CallNumber.parse("o=Bank")), List.of());
            SubtreeScope everything = new SubtreeScope(List.of(CallNumber.parse("o=Bank"), CallNumber.parse("o=Other")), List.of());
            try (Connection c = db.ds.getConnection()) {
                c.setAutoCommit(false);
                SearchDb.run(c, "UPDATE suci.chunk_index_documents SET passages = 1000000 WHERE volume_node_id IN ('" + docs.get(0) + "', '" + docs.get(1) + "')");
                KeywordSearch.Scope at = KeywordSearch.planned(c, new KeywordSearch.Scope(bank, null, null), LibrarySearch.MOST_COUNTED);
                assertEquals(2_000_000, at.passages());
                assertTrue(at.carved());
                assertFalse(LibrarySearch.tooWide(at), "at the bound: answered");
                assertTrue(LibrarySearch.wordsSkipped(at), "by meaning only");
                SearchDb.run(c, "UPDATE suci.chunk_index_documents SET passages = 1000001 WHERE volume_node_id = '" + docs.get(1) + "'");
                KeywordSearch.Scope past = KeywordSearch.planned(c, new KeywordSearch.Scope(bank, null, null), LibrarySearch.MOST_COUNTED);
                assertEquals(2_000_001, past.passages(), "counting stops one past the bound");
                assertTrue(LibrarySearch.tooWide(past), "one passage past the bound: refused");
                KeywordSearch.Scope all = KeywordSearch.planned(c, new KeywordSearch.Scope(everything, null, null), LibrarySearch.MOST_COUNTED);
                assertFalse(all.carved());
                assertFalse(LibrarySearch.tooWide(all), "the reader of every Library counts nothing and is never refused");
                c.rollback();
            }
        } finally {
            db.close();
        }
    }

    @Test
    void aCardTooFineForKeysIsRefusedNowAndAsOfNeverJoined() throws Exception {
        assertEquals(1, LibrarySearch.TOO_FINE.split("[.!?] ").length, "one sentence");
        assertTrue(LibrarySearch.TOO_FINE.endsWith("narrow it with under."));
        SearchDb db = SearchDb.create();
        try {
            db.node("o=Bank", NodeType.LIBRARY);
            db.node("ou=Risk,o=Bank", NodeType.WING);
            db.node("ou=S,ou=Risk,o=Bank", NodeType.STACK);
            try (Connection c = db.ds.getConnection()) {
                for (String doc : List.of("cn=A", "cn=B", "cn=C")) {
                    db.publish(c, db.node(doc + ",ou=S,ou=Risk,o=Bank", NodeType.VOLUME), "en", Collections.nCopies(2, List.of("word")));
                }
            }
            // one document denied: the Stack is no key, so its two other documents are two keys
            SubtreeScope fine = new SubtreeScope(List.of(CallNumber.parse("ou=S,ou=Risk,o=Bank")), List.of(CallNumber.parse("cn=B,ou=S,ou=Risk,o=Bank")));
            Instant at = Instant.now();
            try (Connection c = db.ds.getConnection()) {
                c.setAutoCommit(false);
                assertEquals(4, KeywordSearch.planned(c, new KeywordSearch.Scope(fine, null, null), LibrarySearch.MOST_COUNTED).passages());
                ScopeDocs.mostKeys = 1;
                try {
                    assertThrows(ScopeDocs.Uncovered.class, () -> KeywordSearch.planned(c, new KeywordSearch.Scope(fine, null, null), LibrarySearch.MOST_COUNTED));
                    assertThrows(ScopeDocs.Uncovered.class, () -> KeywordSearch.tooWideAsOf(c, new KeywordSearch.Scope(fine, at, at)));
                    assertThrows(ScopeDocs.Uncovered.class, () -> KeywordSearch.editions(c, new KeywordSearch.Scope(fine, at, at)));
                    assertThrows(ScopeDocs.Uncovered.class, () -> ScopeDocs.passages(c, fine, 100));
                } finally {
                    ScopeDocs.mostKeys = ScopeDocs.MOST_KEYS;
                    c.rollback();
                }
            }
        } finally {
            db.close();
        }
    }
}
