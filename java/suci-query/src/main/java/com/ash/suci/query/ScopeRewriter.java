// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query;

import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphScope;

/**
 * Rewrites a plan so that it can only read the graphs of a scope, for a provider that does not apply scopes itself (Sprint 9). The scope
 * has already been expanded into its graphs, because such a provider only ever sees graphs:
 * <ul>
 * <li>a constant graph is kept if it is in the scope, otherwise its pattern matches nothing;</li>
 * <li>a graph variable ({@code GRAPH ?g}) is bound by {@code VALUES} to the scope's graphs, joined to the pattern;</li>
 * <li>the default graph becomes a hidden graph variable bound the same way, under the plan's Distinct and Project, so it never shows;</li>
 * <li>a property path is allowed only on a constant graph.</li>
 * </ul>
 * The PostgreSQL provider restricts every pattern in SQL instead, and both answer the same (the conformance kit checks it).
 */
public interface ScopeRewriter {

    /** The plan, restricted to {@code scope}'s graphs; refused with {@code GraphException.Kind.UNSUPPORTED} when it cannot be. */
    QueryPlan rewrite(QueryPlan plan, GraphScope.Rule.Graphs scope);
}
