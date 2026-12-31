// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.holds;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/**
 * "Is it held", for the code that destroys. Always on the destroying transaction's connection, after the card's key row is locked: the
 * schema's card_held waits for a matter being opened and reads the matters after that wait. Whoever asked hears
 * {@link com.ash.suci.records.RecordsVocabulary#REFUSED_HOLD}; only a holder of hold.manage hears {@link #codes}.
 */
public interface Holds {

    /** Whether any open matter holds the card now, judged on {@code c}'s transaction. */
    boolean held(Connection c, UUID card) throws SQLException;

    /** The codes of the open matters holding the card, for hold.manage only. */
    List<String> codes(Connection c, UUID card, String actor) throws SQLException;
}
