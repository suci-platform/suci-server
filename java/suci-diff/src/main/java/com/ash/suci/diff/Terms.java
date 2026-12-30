// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

/**
 * What the triple diff needs to know of terms beyond their ids. Terms are compared by value: two ids are the same term exactly when they are
 * the same id ({@code rdf_terms} holds one row per value), except blank nodes, which are compared after canonical labelling.
 */
public interface Terms {

    /** Whether the term is a blank node. */
    boolean blank(long term);

    /**
     * Whether the ontology a side was validated against limits the predicate to one value ({@code sh:maxCount 1}): a new object for it is then
     * CHANGED, not a removal and an addition.
     */
    boolean singleValued(long predicate);
}
