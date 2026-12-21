// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class FuserTest {

    static List<Long> order(Fuser.Ranking... lists) {
        return Fuser.fuse(List.of(lists)).stream().map(Fuser.Fused::id).toList();
    }

    @Test
    void aPassageInTwoListsIsAheadOfOneAtTheSamePlaceInOne() {
        assertEquals(List.of(3L, 1L, 9L, 2L), order(new Fuser.Ranking(1, List.of(1L, 3L, 2L)), new Fuser.Ranking(1, List.of(3L, 9L))));
    }

    @Test
    void equalSumsGoByTheBestPlaceThenTheLowerId() {
        assertEquals(List.of(5L, 7L), order(new Fuser.Ranking(1, List.of(7L)), new Fuser.Ranking(1, List.of(5L))));
        assertEquals(List.of(4L, 6L, 8L), order(new Fuser.Ranking(2, List.of(4L, 6L)), new Fuser.Ranking(1, List.of(8L))), "a heavier list counts more");
    }

    @Test
    void oneListKeepsItsOrderAndARepeatCountsOnce() {
        assertEquals(List.of(9L, 2L, 5L), order(new Fuser.Ranking(1, List.of(9L, 2L, 9L, 5L))));
        assertEquals(List.of(), order(new Fuser.Ranking(1, List.of())));
        assertArrayEquals(new int[] {2, 0}, Fuser.fuse(List.of(new Fuser.Ranking(1, List.of(1L, 2L)), new Fuser.Ranking(1, List.of()))).get(1).ranks());
    }
}
