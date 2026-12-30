// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.hosted.Residencies;
import com.ash.suci.persistence.PgEditions;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Rule 1 of {@link EmbedPolicy}, which is never cut (S15 §2): a sealed Edition's passages go only to a {@code local} embedder, whatever a
 * policy says; any protection but {@code NONE} (a null one, or one added later) counts as sealed. Without a database rule 2 answers
 * {@code local}; {@code ModelSwitchTest} reads the policies. No database here: rule 1 is decided before one is read.
 */
class EmbedPolicyTest {

    static PgEditions.Card card(String protection) {
        return new PgEditions.Card(UUID.randomUUID(), UUID.randomUUID(), CallNumber.parse("cn=Policy,o=Bank"), UUID.randomUUID(), 1, "cn=Policy,o=Bank;v=1",
                null, null, null, "a".repeat(64), new byte[] {0}, "sk-test", "{}", protection, null, "delta", "s", null, "urn:g", null, null, null, 0, null);
    }

    /** A policy as wide as there is: the most a future rule 2 could answer. */
    static final class Widest extends EmbedPolicy {
        Widest() {
            super(null);
        }

        @Override
        protected String furthest(PgEditions.Card edition) {
            return Residencies.EXTERNAL;
        }
    }

    @Test
    void aSealedEditionStaysLocalWhateverThePolicySays() {
        for (EmbedPolicy p : new EmbedPolicy[] {new EmbedPolicy(null), new Widest()}) {
            for (String protection : new String[] {"ENVELOPE", null, "PERSONAL", "envelope", ""}) {
                PgEditions.Card c = card(protection);
                assertEquals(true, p.allows(c, "local"), protection + ": local");
                assertEquals(false, p.allows(c, "bank-cloud"), protection + ": never bank-cloud");
                assertEquals(false, p.allows(c, "external"), protection + ": never external");
            }
        }
    }

    @Test
    void aClearEditionGoesAsFarAsItsPolicyAndNoPolicyMeansLocal() {
        PgEditions.Card clear = card("NONE");
        EmbedPolicy none = new EmbedPolicy(null);
        assertEquals(true, none.allows(clear, "local"));
        assertEquals(false, none.allows(clear, "bank-cloud"), "approving a hosted model sends nothing until a policy is widened");
        assertEquals(false, none.allows(clear, "external"));
        EmbedPolicy widest = new Widest();
        assertEquals(true, widest.allows(clear, "local"));
        assertEquals(true, widest.allows(clear, "bank-cloud"));
        assertEquals(true, widest.allows(clear, "external"));
    }

    @Test
    void anUnknownResidencyIsRefusedNotGuessed() {
        assertThrows(IllegalArgumentException.class, () -> new EmbedPolicy(null).allows(card("NONE"), "cloud"));
        assertThrows(IllegalArgumentException.class, () -> new EmbedPolicy(null).allows(card("ENVELOPE"), null));
    }
}
