// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.kit;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The worst plugin there could be: a store that reads every graph it holds and ignores the scope it is given. Whatever keeps a hidden graph
 * out of its answers must then come from the server's side (the expansion and the rewritten plan). It records the scopes it was given.
 */
final class UnscopedJenaReader implements GraphReader {

    private final JenaReferenceProvider everything;
    private final List<Quad> quads;
    final List<GraphScope> seen = new ArrayList<>();
    final List<QueryPlan> plans = new ArrayList<>();

    UnscopedJenaReader(Collection<Quad> quads) {
        this.quads = List.copyOf(quads);
        this.everything = new JenaReferenceProvider(quads);
    }

    @Override
    public synchronized Solutions select(QueryPlan plan, GraphScope scope, QueryLimits limits) {
        seen.add(scope);
        plans.add(plan);
        Iterator<Map<String, Term>> rows = everything.select(plan).iterator();
        return new Solutions() {
            @Override
            public List<String> vars() {
                return List.of();
            }

            @Override
            public boolean truncated() {
                return false;
            }

            @Override
            public void close() {
            }

            @Override
            public boolean hasNext() {
                return rows.hasNext();
            }

            @Override
            public Map<String, Term> next() {
                return rows.next();
            }
        };
    }

    @Override
    public synchronized boolean ask(QueryPlan plan, GraphScope scope, QueryLimits limits) {
        seen.add(scope);
        plans.add(plan);
        return !everything.select(plan).isEmpty();
    }

    @Override
    public synchronized Stream<Quad> graph(Term.Iri graph, GraphScope scope) {
        seen.add(scope);
        return quads.stream().filter(q -> q.graph().equals(graph));
    }
}
