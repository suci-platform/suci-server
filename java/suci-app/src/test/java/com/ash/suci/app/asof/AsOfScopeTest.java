// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.asof;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** The Time Machine's pair and its cap (S14 §5): which reads reach back, the rule that no instant is later than now, two as-of reads per reader. */
class AsOfScopeTest {

    static final Instant NOW = Instant.parse("2026-12-30T12:00:00Z");

    @Test
    void aMissingInstantIsNowAndOnlyANamedOneMakesAReadAsOf() {
        AsOfScope.Pair none = AsOfScope.Pair.of(null, null, NOW);
        assertEquals(NOW, none.validAt());
        assertEquals(NOW, none.knownAt());
        assertFalse(none.asOf());
        assertFalse(none.then());
        assertEquals(none, AsOfScope.Pair.now(NOW));

        AsOfScope.Pair valid = AsOfScope.Pair.of(NOW.minusSeconds(3600), null, NOW);
        assertTrue(valid.asOf(), "a valid time alone is as of: the Editions come from the as-of rule");
        assertFalse(valid.then(), "known now: the reader's card now is the whole of it");

        AsOfScope.Pair known = AsOfScope.Pair.of(null, NOW.minusSeconds(1), NOW);
        assertTrue(known.asOf());
        assertTrue(known.then(), "known earlier: the card then is met as well");
        assertEquals(NOW, known.validAt());
    }

    @Test
    void neitherInstantMayBeLaterThanNow() {
        AsOfScope.Pair.of(NOW, NOW, NOW).notLater(NOW);
        SuciException v = assertThrows(SuciException.class, () -> AsOfScope.Pair.of(NOW.plusSeconds(1), null, NOW).notLater(NOW));
        assertEquals(ErrorCode.BAD_REQUEST, v.errorCode());
        assertEquals("validAt may not be later than now.", v.getMessage());
        SuciException k = assertThrows(SuciException.class, () -> AsOfScope.Pair.of(null, NOW.plusSeconds(1), NOW).notLater(NOW));
        assertEquals("knownAt may not be later than now.", k.getMessage());
        assertFalse(AsOfScope.Pair.of(null, NOW.plusSeconds(1), NOW).then(), "a later known time never reaches back");
    }

    @Test
    void aReaderHasTwoAsOfPlacesAndReadsOfNowTakeNone() {
        AsOfScope scope = new AsOfScope(null);                     // the places need no Authority
        AsOfScope.Pair past = AsOfScope.Pair.of(NOW.minusSeconds(60), NOW.minusSeconds(60), NOW);
        AsOfScope.Pair now = AsOfScope.Pair.now(NOW);
        AsOfScope.Permit a = scope.permit("rita", past);
        AsOfScope.Permit b = scope.permit("rita", past);
        assertEquals(2, scope.running("rita"));
        SuciException busy = assertThrows(SuciException.class, () -> scope.permit("rita", past));
        assertEquals(ErrorCode.TOO_MANY, busy.errorCode());
        assertEquals(AsOfScope.BUSY, busy.getMessage());
        assertEquals(2, scope.running("rita"), "a refused place is not counted");
        try (AsOfScope.Permit n = scope.permit("rita", now)) {
            assertEquals(2, scope.running("rita"), "a read of now takes no place");
        }
        try (AsOfScope.Permit other = scope.permit("tess", past)) {
            assertEquals(1, scope.running("tess"), "each reader has their own");
        }
        assertEquals(0, scope.running("tess"));
        a.close();
        a.close();
        assertEquals(1, scope.running("rita"), "a second close gives nothing back");
        try (AsOfScope.Permit c = scope.permit("rita", past)) {
            assertEquals(2, scope.running("rita"));
        }
        b.close();
        assertEquals(0, scope.running("rita"), "every place given back");
    }
}
