// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The bench's recall@10 rule: a neighbour whose distance ties the exact tenth counts as found; the bits written match binary_quantize. */
class SearchBenchRecallTest {

    @Test
    void aTieWithTheTenthCounts() {
        assertTrue(SearchBenchRun.ties(-0.5, -0.5));
        assertTrue(SearchBenchRun.ties(-0.5000004, -0.5));
        assertTrue(SearchBenchRun.ties(-0.6, -0.5));
    }

    @Test
    void aFartherNeighbourOrAMissingReferenceDoesNot() {
        assertFalse(SearchBenchRun.ties(-0.49, -0.5));
        assertFalse(SearchBenchRun.ties(null, -0.5));
        assertFalse(SearchBenchRun.ties(-0.5, Double.NaN));
    }

    @Test
    void bitsFollowTheSigns() {
        StringBuilder out = new StringBuilder();
        SearchBenchRun.bits("[0.5,-0.25,0,0.000,-0]", out);
        assertEquals("10000", out.toString());
    }
}
