// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * S17 ruling 1 at the scope function: a wall is taken out of the allowed set once ({@link CardScope#walledOff}), and a walled node is then a
 * missing node: {@link CardScope#covers} answers for it exactly as for a node the reader has no grant for, or that does not exist, whatever
 * role gave the reach (a system-admin's whole-installation scope, a curator's Wing).
 */
class CardScopeWallTest {

    static final AsOf AT = new AsOf(Instant.parse("2026-12-30T10:00:00Z"), Instant.parse("2026-12-30T10:00:00Z"));
    static final CallNumber BANK = CallNumber.parse("o=Bank");
    static final CallNumber RISK = CallNumber.parse("ou=Risk,o=Bank");
    static final CallNumber MARKET = CallNumber.parse("ou=Market Risk,ou=Risk,o=Bank");
    static final CallNumber LIMITS = CallNumber.parse("cn=Market Risk Limits Policy,ou=Market Risk,ou=Risk,o=Bank");
    static final CallNumber CREDIT = CallNumber.parse("ou=Credit,ou=Risk,o=Bank");
    static final CallNumber CREDIT_PROC = CallNumber.parse("cn=Credit Procedure,ou=Credit,ou=Risk,o=Bank");
    static final CallNumber NOWHERE = CallNumber.parse("cn=No Such Policy,ou=Market Risk,ou=Risk,o=Bank");
    static final CallNumber OTHER_WING = CallNumber.parse("ou=Ops,o=Bank");

    static CardScope scope(List<CallNumber> allowed, List<CallNumber> denied) {
        return new CardScope("analyst", Permission.READ, AT, Set.of("analyst"), allowed, denied);
    }

    @Test
    void aWalledNodeAnswersAsAMissingOneForAWholeLibraryReader() {
        CardScope s = scope(List.of(BANK), List.of()).walledOff(List.of(MARKET));
        assertFalse(s.covers(MARKET));
        assertFalse(s.covers(LIMITS), "everything under the wall");
        assertEquals(s.covers(NOWHERE), s.covers(LIMITS), "a walled document and a document that is not there answer alike");
        CardScope noGrant = scope(List.of(CREDIT), List.of());
        assertEquals(noGrant.covers(LIMITS), s.covers(LIMITS), "and alike a document the reader was never granted");
        assertTrue(s.covers(CREDIT_PROC), "the rest of the Library stays");
        assertTrue(s.covers(OTHER_WING));
        assertTrue(s.covers(RISK), "the Wing above the wall stays reachable: only the walled subtree is taken");
    }

    @Test
    void aWallOverridesEveryRoleBecauseItIsAppliedToTheScopeTheRolesMade() {
        // a system-admin's or a curator's scope is still a CardScope: the wall carves it the same way
        CardScope admin = new CardScope("root", Permission.CURATE, AT, Set.of("root"), List.of(BANK), List.of()).walledOff(List.of(MARKET));
        assertFalse(admin.covers(LIMITS));
        CardScope curatorInside = new CardScope("curator", Permission.CURATE, AT, Set.of("curator"), List.of(MARKET), List.of()).walledOff(List.of(MARKET));
        assertTrue(curatorInside.isEmpty(), "a curator of the walled node who is not an insider has nothing there");
        assertEquals(scope(List.of(), List.of()).isEmpty(), curatorInside.isEmpty());
        assertEquals(List.of(), curatorInside.denied(), "an empty scope names no wall");
    }

    @Test
    void aGrantInsideTheWallIsDroppedWholeAndAWallAboveItLeavesNoTrace() {
        CardScope s = scope(List.of(LIMITS, CREDIT), List.of()).walledOff(List.of(MARKET));
        assertEquals(List.of(CREDIT), s.allowed());
        assertEquals(List.of(), s.denied(), "the wall touched no remaining grant: nothing in the scope says it exists");
        assertEquals(scope(List.of(CREDIT), List.of()), s, "the same scope as a reader who was never granted the walled document");
    }

    @Test
    void aWallInsideAGrantIsDeniedLikeADenyLineAndSwallowsTheDeniesBelowIt() {
        CardScope s = scope(List.of(RISK), List.of(LIMITS)).walledOff(List.of(MARKET));
        assertEquals(List.of(RISK), s.allowed());
        assertEquals(List.of(MARKET), s.denied(), "the deny under the wall is folded into it");
        assertEquals(scope(List.of(RISK), List.of(MARKET)).covers(LIMITS), s.covers(LIMITS));
    }

    @Test
    void anInsiderOrAReaderWithNoWallIsUntouched() {
        CardScope s = scope(List.of(BANK), List.of());
        assertSame(s, s.walledOff(List.of()), "an insider's walled_paths is empty: the scope is the same object");
        CardScope none = scope(List.of(), List.of());
        assertSame(none, none.walledOff(List.of(MARKET)));
    }

    @Test
    void wallsOutsideTheReachAndTwoWallsBetweenTwoDesks() {
        CardScope s = scope(List.of(CREDIT), List.of()).walledOff(List.of(MARKET, OTHER_WING));
        assertEquals(List.of(), s.denied(), "walls the reader could not reach anyway leave no trace");
        CardScope both = scope(List.of(RISK), List.of()).walledOff(List.of(MARKET, CREDIT));
        assertFalse(both.covers(LIMITS));
        assertFalse(both.covers(CREDIT_PROC));
        assertTrue(both.covers(RISK));
    }
}
