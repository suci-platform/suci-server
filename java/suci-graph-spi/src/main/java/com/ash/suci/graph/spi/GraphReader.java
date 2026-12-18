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

    /** Every quad of one named graph, if the scope allows it (export, the lake copy, rebuilds, SHACL validation). */
    Stream<Quad> graph(com.ash.suci.graph.model.Term.Iri graph, GraphScope scope);
}
