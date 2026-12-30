// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.holds;

import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/**
 * "Is it held" on the schema's one function (card_held), always on the destroying transaction's connection, after the card's key row is
 * locked; the codes of the holding matters through card_holds, only for a holder of hold.manage. Stateless.
 */
public final class PgHolds implements Holds {

    @Override
    public boolean held(Connection c, UUID card) throws SQLException {
        return RecordsStore.exists(c, "SELECT 1 WHERE card_held(?)", card);
    }

    @Override
    public List<String> codes(Connection c, UUID card, String actor) throws SQLException {
        if (!RecordsStore.holds(c, actor, RecordsVocabulary.HOLD_MANAGE, "")) {
            return List.of();
        }
        return RecordsStore.strings(c, "SELECT code FROM card_holds(?) ORDER BY code", card);
    }

    /**
     * The sentence a refused destruction gives {@code actor}: {@link RecordsVocabulary#REFUSED_HOLD} word for word, whichever matter holds and
     * however many; a holder of hold.manage hears the codes too.
     */
    public String refusal(Connection c, UUID card, String actor) throws SQLException {
        List<String> codes = codes(c, card, actor);
        if (codes.isEmpty()) {
            return RecordsVocabulary.REFUSED_HOLD;
        }
        return "Refused: under legal hold (" + String.join(", ", codes) + ").";
    }
}
