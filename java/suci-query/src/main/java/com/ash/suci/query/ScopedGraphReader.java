// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.query;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * The only way Sūci reads a graph store that is not in the catalogue's transaction (Sprint 12): every call's scope is turned into graphs by
 * the catalogue ({@link Expander}, the PostgreSQL provider's {@code PgGraphScopes.expand}: subtrees allowed and denied, the Edition each reader
 * sees, the tier and KG selectors), the plan is rewritten so that it can read only those graphs ({@link ValuesScopeRewriter}), and the store
 * is given the rewritten plan with a scope of exactly those graphs. So the store never sees a {@link GraphScope.Rule.Subtrees} rule, never
 * decides access, and a plugin bug cannot widen what is read: the plan and the scope each restrict it.
 *
 * <p>A scope that admits no graph expands to the one graph no store holds ({@code urn:suci:graph:nothing}), so the store is still asked and
 * the answer looks like any scope whose graphs hold nothing that matches. A scope over more graphs than the store takes
 * ({@code maxScopeGraphs}) is refused by the expander with its one sentence. Thread-safe: it holds no state of its own.
 */
public final class ScopedGraphReader implements GraphReader {

    /** Turns a subtree scope into its graphs, at most {@code maxScopeGraphs}; more is refused. */
    @FunctionalInterface
    public interface Expander {
        GraphScope.Rule.Graphs expand(GraphScope.Rule.Subtrees rule, int maxScopeGraphs);
    }

    private final GraphReader store;
    private final Expander expander;
    private final int maxScopeGraphs;
    private final ScopeRewriter rewriter;

    public ScopedGraphReader(GraphReader store, Expander expander, int maxScopeGraphs) {
        this(store, expander, maxScopeGraphs, new ValuesScopeRewriter());
    }

    public ScopedGraphReader(GraphReader store, Expander expander, int maxScopeGraphs, ScopeRewriter rewriter) {
        this.store = Objects.requireNonNull(store, "store");
        this.expander = Objects.requireNonNull(expander, "expander");
        this.rewriter = Objects.requireNonNull(rewriter, "rewriter");
        if (maxScopeGraphs < 1) {
            throw new IllegalArgumentException("maxScopeGraphs must be at least 1");
        }
        this.maxScopeGraphs = maxScopeGraphs;
    }

    @Override
    public Solutions select(QueryPlan plan, GraphScope scope, QueryLimits limits) {
        GraphScope.Rule.Graphs graphs = graphs(scope);
        return store.select(rewriter.rewrite(plan, graphs), scopeOf(graphs, scope), limits);
    }

    @Override
    public boolean ask(QueryPlan plan, GraphScope scope, QueryLimits limits) {
        GraphScope.Rule.Graphs graphs = graphs(scope);
        return store.ask(rewriter.rewrite(plan, graphs), scopeOf(graphs, scope), limits);
    }

    @Override
    public Asked askBounded(QueryPlan plan, GraphScope scope, QueryLimits limits) {
        GraphScope.Rule.Graphs graphs = graphs(scope);
        return store.askBounded(rewriter.rewrite(plan, graphs), scopeOf(graphs, scope), limits);
    }

    /** A graph outside the scope streams nothing, exactly as a graph that does not exist. */
    @Override
    public Stream<Quad> graph(Term.Iri graph, GraphScope scope) {
        GraphScope.Rule.Graphs graphs = graphs(scope);
        if (graph == null || !graphs.graphs().contains(graph)) {
            return Stream.empty();
        }
        return store.graph(graph, scopeOf(graphs, scope));
    }

    private GraphScope.Rule.Graphs graphs(GraphScope scope) {
        return switch (GraphScope.require(scope).rule()) {
            case GraphScope.Rule.Subtrees s -> expander.expand(s, maxScopeGraphs);
            case GraphScope.Rule.Graphs g -> {
                if (g.graphs().size() > maxScopeGraphs) {
                    throw new GraphException(GraphException.Kind.UNSUPPORTED, "Your scope covers too many graphs for this graph store; narrow it with under.");
                }
                yield g;
            }
        };
    }

    /** The scope the store is given: the expanded graphs, at the caller's time and as the caller; no token, which named the subtree form. */
    private static GraphScope scopeOf(GraphScope.Rule.Graphs graphs, GraphScope caller) {
        return new GraphScope(graphs, caller.asOf(), caller.principal(), null);
    }
}
