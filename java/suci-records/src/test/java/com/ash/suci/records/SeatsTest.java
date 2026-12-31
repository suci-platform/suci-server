// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** Ruling 5: three different people decide, approve and destroy; one person in two seats is refused, every pairing; an agent is its sponsor. */
class SeatsTest {

    @Test
    void threeDifferentPeopleFillTheThreeSeats() {
        Seats s = new Seats("decider", null, null).approvedBy("approver", Seats.SamePerson.IDENTITY).executedBy("custodian", Seats.SamePerson.IDENTITY);
        assertTrue(s.full());
        assertFalse(new Seats("decider", "approver", null).full());
    }

    @Test
    void onePersonInTwoSeatsIsRefusedEachPairing() {
        for (Seats s : new Seats[] {new Seats("a", "a", "c"), new Seats("a", "b", "a"), new Seats("a", "b", "b"), new Seats("a", "a", "a")}) {
            RecordsException e = assertThrows(RecordsException.class, () -> s.check(Seats.SamePerson.IDENTITY), s.toString());
            assertEquals(RecordsException.Kind.REFUSED, e.kind());
            assertEquals(Seats.THREE_PEOPLE, e.getMessage());
        }
        assertThrows(RecordsException.class, () -> new Seats("a", "b", null).executedBy("b", Seats.SamePerson.IDENTITY));
        assertThrows(RecordsException.class, () -> new Seats("a", null, null).approvedBy("a", Seats.SamePerson.IDENTITY));
    }

    @Test
    void anAgentAndItsSponsorAreOnePerson() {
        Map<String, String> sponsor = Map.of("bot", "decider");
        Seats.SamePerson same = (x, y) -> sponsor.getOrDefault(x, x).equals(sponsor.getOrDefault(y, y));
        assertThrows(RecordsException.class, () -> new Seats("decider", "approver", "bot").check(same), "the decider's agent may not destroy");
        assertThrows(RecordsException.class, () -> new Seats("bot", "decider", null).check(same));
        new Seats("decider", "approver", "custodian").check(same);
    }

    @Test
    void anEmptySeatComparesWithNobody() {
        new Seats(null, null, null).check(Seats.SamePerson.IDENTITY);
        new Seats("a", null, "b").check(Seats.SamePerson.IDENTITY);
    }
}
