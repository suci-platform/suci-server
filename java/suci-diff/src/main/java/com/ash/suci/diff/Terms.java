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

    /**
     * What a graph is, the same for both Editions: {@code edition} for the Edition graph, and for a slice the slice's IRI without the card it
     * belongs to ({@code urn:kg:fibo/}, {@code urn:kg:mentions/}). Statements are compared within one such class, so a statement routed to a
     * Domain KG is not confused with the same statement in the Edition graph, and a reader who cannot read that KG can be shown the diff
     * without it. The default puts every graph in one class.
     */
    default String graphClass(long graph) {
        return "";
    }

    /**
     * Whether the two sides were read by different extractor runs (a tier's model card or models.lock, as {@code extraction_runs} last
     * recorded them). With the text unchanged, a changed statement is the reading's (EXTRACTOR) only when this or the facts' extractors
     * differ; otherwise it is the document's (CONTENT), which ripples more, never less. The default claims no difference.
     */
    default boolean runsDiffer() {
        return false;
    }
}
