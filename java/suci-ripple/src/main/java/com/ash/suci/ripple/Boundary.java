// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * The boundary rule (S16 §3, owner decision 3, ruling 2): an edge from a dependent to the source counts only when the dependent's owner, or with
 * no owner at least one holder of {@code content.curate} at the dependent, can read the new Edition of the source now. An edge that does not
 * count makes no task, no row and no audit line, and is only added to the run's withheld count. Fable owns the rule and gates it.
 */
public interface Boundary {

    /** Whether the edge counts for the run's new Edition ({@code newCard}), given the dependent's owner (null for a pin: its Shelf's editors decide). */
    boolean counts(Connection c, Edge edge, Owner owner, UUID newCard) throws SQLException;
}
