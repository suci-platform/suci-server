// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.plan.QueryPlan;
import java.util.stream.Stream;

/**
 * Reads the graph. Every call takes the {@link GraphScope}: a provider must restrict every pattern to it, even though the plan it gets has
 * already been rewritten so (two locks on one door: a provider bug cannot widen access). A pattern whose graph is not bound to the
 * scope is refused with {@link GraphException.Kind#UNSCOPED}.
 */
public interface GraphReader {

    /** Runs a SELECT plan (the root is a Project, or a Distinct, OrderBy or Slice over one). */
    Solutions select(QueryPlan plan, GraphScope scope, QueryLimits limits);

    /** True when the plan has at least one solution. */
    boolean ask(QueryPlan plan, GraphScope scope, QueryLimits limits);

    /**
     * An ASK's answer and, for a no, whether it may be incomplete: {@code truncatedBy} is set when the search stopped short (a repeated
     * path at the provider's depth cap with pairs further away not followed), null when the no is complete. A yes is never cut.
     */
    record Asked(boolean yes, Solutions.Truncation truncatedBy) {
    }

    /** {@link #ask}, saying whether a no may be incomplete. A provider with no caps of its own answers complete. */
    default Asked askBounded(QueryPlan plan, GraphScope scope, QueryLimits limits) {
        return new Asked(ask(plan, scope, limits), null);
    }

    /** Every quad of one named graph, if the scope allows it (export, the lake copy, rebuilds, SHACL validation). */
    Stream<Quad> graph(com.ash.suci.graph.model.Term.Iri graph, GraphScope scope);
}
