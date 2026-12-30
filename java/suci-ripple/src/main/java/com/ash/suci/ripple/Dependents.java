// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.diff.DiffItem;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * Finds the dependents of a changed Edition, one hop, current Editions only (S16 §3): quoting facts (same concept, and subject when both have
 * one, kind, unit and currency, equal to the old value; a fact with no concept ripples nothing), citations (a triple whose object is the
 * changed Volume or an entity the new Edition no longer states), and pins to the previous Edition. Answers are not edges: they get a notice.
 * Every edge, hidden ones included, is returned to the caller, which keeps only those {@link Boundary} counts; an implementation writes nothing.
 */
public interface Dependents {

    /**
     * The edges of the run, in node id order, at most {@code most} (the caller asks for one past {@link RippleVocabulary#MAX_EDGES} counted
     * edges to know it was truncated). {@code changed} holds only the items that {@link DiffItem#ripples() ripple}.
     */
    List<Edge> of(Connection c, RippleRun run, List<DiffItem> changed, int most) throws SQLException;
}
