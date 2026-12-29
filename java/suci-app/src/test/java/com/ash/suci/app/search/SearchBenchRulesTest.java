// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The rules the 1M bench sets the server by (S12 contract §4a items 3, 5 and 6): the as-of cap from measured p95s, the server's ef_search from
 * measured recall, and how a cell that shared the machine with another build is told apart.
 */
class SearchBenchRulesTest {

    @Test
    void theAsOfCapIsTheLargestCountUnderThreeSecondsWithEverySmallerOneUnderItToo() {
        assertEquals(960, cap(Map.of(80, 300.0, 240, 700.0, 480, 1_500.0, 960, 2_900.0, 2_000, 3_100.0, 4_000, 2_000.0)),
                "a later count under 3 s after one over it does not count");
        assertEquals(0, cap(Map.of(80, 3_000.0)), "exactly 3 s is not under it");
        assertEquals(8_000, cap(Map.of(80, 100.0, 8_000, 900.0)), "every count measured passes: the cap is the largest measured");
        assertEquals(0, cap(Map.of()));
    }

    private static int cap(Map<Integer, Double> p95) {
        return SearchBenchRun.asOfCap(p95);
    }

    @Test
    void efSearchIsTheSmallestThatReachesPointNine() {
        assertEquals(400, SearchBenchRun.efSearch(Map.of(200, 0.86, 400, 0.91, 800, 0.95)));
        assertEquals(200, SearchBenchRun.efSearch(Map.of(800, 0.99, 200, 0.9, 400, 0.95)), "0.9 itself reaches it, whatever the map's order");
        assertEquals(-1, SearchBenchRun.efSearch(Map.of(200, 0.5, 400, 0.7, 800, 0.89)));
    }

    @Test
    void aProcessStatLineIsReadPastACommandWithSpacesAndParentheses() {
        String line = "4242 (Web Content (x)) S 1 4242 4242 0 -1 4194560 100 0 0 0 1234 567 0 0 20 0 30 0 100 0 0 18446744073709551615";
        SearchBenchMachine.Stat st = SearchBenchMachine.parse(line);
        assertEquals("Web Content (x)", st.comm());
        assertEquals(1234 + 567, st.ticks());
        assertNull(SearchBenchMachine.parse("garbage"));
    }

    @Test
    void aCellIsSharedWhenOthersTookMoreThanTheirAllowance() {
        assertTrue(SearchBenchMachine.shared(1.5, 1.0));
        assertFalse(SearchBenchMachine.shared(1.0, 1.0));
        Map<String, Map<String, Object>> cells = new LinkedHashMap<>();
        cells.put("now whole fused", Map.of("shared", false));
        cells.put("now agent words", Map.of("shared", true));
        cells.put("as-of asof-80-docs fused", Map.of("shared", true));
        assertEquals(List.of("as-of asof-80-docs fused", "now agent words"), SearchBenchMachine.sharedOf(cells));
    }

    @Test
    void theMachineSamplerSeesThisMachine() throws Exception {
        try (SearchBenchMachine m = new SearchBenchMachine()) {
            SearchBenchMachine.Mark mark = m.mark();
            Thread.sleep(1_200);
            Map<String, Object> since = m.since(mark, 1_000.0);
            assertEquals(false, since.get("shared"), "no cell is shared below a thousand cores");
            assertTrue(((Number) since.get("otherProcessesCores")).doubleValue() >= 0);
        }
    }

    @Test
    void aVectorIsWrittenToFourPlacesAndItsBitsFollowTheSigns() {
        StringBuilder t = new StringBuilder();
        SearchBenchRun.format(new float[] {0.12345f, -0.5f, 0.00001f, -0.00001f}, t);
        assertEquals("[0.1235,-0.5000,0.0000,0.0000]", t.toString());
        StringBuilder bits = new StringBuilder();
        SearchBenchRun.bits(t, bits);
        assertEquals("1000", bits.toString(), "a component rounded to zero is a 0 bit, as binary_quantize of the stored halfvec");
    }
}
