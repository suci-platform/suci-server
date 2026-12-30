// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.shelves;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.shelves.NodeScope;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.ShelfVocabulary;
import com.ash.suci.shelves.Viewer;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Re-home and publish at approval: the approver could make the Shelf at its new home, and the proposer still stands where the proposal needed. */
class ShelfMoveChangeTest {

    static final CallNumber RISK = CallNumber.parse("ou=Risk,o=Bank"), OPS = CallNumber.parse("ou=Ops,o=Bank");
    static final PgShelves.Facts SHELF = new PgShelves.Facts("SHELF", RISK, "cara", "Policies");
    static final PgShelves.Facts TABLE = new PgShelves.Facts("STUDY_TABLE", RISK, "rita", "Mine");

    /** A person who curates {@code curates} and holds shelf.create only at {@code creates}. */
    static Viewer person(String who, List<CallNumber> curates, CallNumber creates) {
        return Viewer.person(who, NodeScope.of(List.of(RISK, OPS), List.of()), NodeScope.of(curates, List.of()), false,
                (permission, node) -> permission.equals(ShelfVocabulary.CREATE) && creates != null && node != null && creates.contains(node));
    }

    static String refusal(Runnable r) {
        return assertThrows(IllegalStateException.class, r::run).getMessage();
    }

    @Test
    void theApproverNeedsShelfCreateAndContentCurateAtTheNewHome() {
        Viewer cara = person("cara", List.of(RISK), RISK);
        assertDoesNotThrow(() -> ShelfMoveChange.checkPeople(false, SHELF, OPS, person("cleo", List.of(OPS), OPS), "cara", cara));
        assertEquals("Approving this needs shelf.create and content.curate at " + OPS + ".",
                refusal(() -> ShelfMoveChange.checkPeople(false, SHELF, OPS, person("cleo", List.of(), OPS), "cara", cara)), "no content.curate there");
        assertEquals("Approving this needs shelf.create and content.curate at " + OPS + ".",
                refusal(() -> ShelfMoveChange.checkPeople(false, SHELF, OPS, person("cleo", List.of(OPS), null), "cara", cara)), "no shelf.create there");
        assertEquals("Approving this needs shelf.create and content.curate at " + OPS + ".",
                refusal(() -> ShelfMoveChange.checkPeople(true, TABLE, OPS, person("cleo", List.of(RISK), RISK), "rita", person("rita", List.of(), RISK))),
                "curating the old home is not enough for a publish");
    }

    @Test
    void theProposerIsCheckedAgainAtApproval() {
        Viewer cleo = person("cleo", List.of(OPS, RISK), OPS);
        // re-home: the proposer must still curate the Shelf's old home
        assertEquals("The proposer no longer holds content.curate at the Shelf's home.",
                refusal(() -> ShelfMoveChange.checkPeople(false, SHELF, OPS, cleo, "cara", person("cara", List.of(), RISK))));
        // publish: only the Study Table's owner proposes it
        assertDoesNotThrow(() -> ShelfMoveChange.checkPeople(true, TABLE, OPS, cleo, "rita", person("rita", List.of(), RISK)));
        assertEquals("Only the Study Table's owner may have proposed publishing it.",
                refusal(() -> ShelfMoveChange.checkPeople(true, TABLE, OPS, cleo, "rolf", person("rolf", List.of(RISK), RISK))));
        // an agent never proposes either
        Viewer bot = new Viewer("bot", true, List.of("rita"), NodeScope.ALL, NodeScope.ALL, false, (p, n) -> true);
        assertEquals("An agent may not move or publish a Shelf.", refusal(() -> ShelfMoveChange.checkPeople(true, TABLE, OPS, cleo, "bot", bot)));
    }
}
