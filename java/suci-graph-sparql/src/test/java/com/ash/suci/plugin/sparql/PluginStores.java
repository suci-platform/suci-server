// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.kit.KitStore;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.query.ScopedGraphReader;
import com.ash.suci.query.ValuesScopeRewriter;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Opens the plugin's store on an endpoint, loads graphs through its writer (as the relay does), and reads it as the server does. */
final class PluginStores {

    private PluginStores() {
    }

    static Map<String, String> options(Endpoint e) {
        Map<String, String> o = new HashMap<>();
        o.put("query-endpoint", e.query().toString());
        o.put("update-endpoint", e.update().toString());
        o.put("log-retention-days", "1");
        return o;
    }

    static GraphStore open(Endpoint e) {
        return new SparqlProvider().open(options(e), null);
    }

    /** Each graph is created by one change, all in one batch, at position 1 with fencing token 1. */
    static void load(GraphStore store, Map<Term.Iri, List<Quad>> graphs) {
        List<GraphChange> changes = new ArrayList<>();
        graphs.forEach((g, quads) -> changes.add(new GraphChange.CreateGraph("create:" + g.value(), g, GraphTier.DOMAIN, quads)));
        store.writer().apply(changes, new GraphPosition(1), 1);
        store.healthy();                // the dataset probe, which a first read would otherwise run: round trips are counted in some tests
    }

    /**
     * The server's read path over the plugin: the scoped reader, with the rewriter the server picks for a store that declares paths, and an
     * expansion that admits {@code visible}. The scope given is a subtree scope, as every server read is.
     */
    static ScopedGraphReader reader(GraphStore store, Set<Term.Iri> visible) {
        return reader(store, visible, visible);
    }

    /**
     * As {@link #reader(GraphStore, Set)}, with a Shelf scope (Sprint 13) expanding to {@code onShelf}: the catalogue works the Shelf's members
     * out, and the store is given those graphs only, as for any scope.
     */
    static ScopedGraphReader reader(GraphStore store, Set<Term.Iri> visible, Set<Term.Iri> onShelf) {
        GraphScope.Rule.Graphs graphs = new GraphScope.Rule.Graphs(new LinkedHashSet<>(visible));
        GraphScope.Rule.Graphs shelf = new GraphScope.Rule.Graphs(new LinkedHashSet<>(onShelf));
        return new ScopedGraphReader(store.reader(), (rule, max) -> {
            GraphScope.Rule.Graphs g = rule.shelf() != null ? shelf : graphs;
            if (g.graphs().size() > max) {
                throw new GraphException(GraphException.Kind.UNSUPPORTED, SparqlReader.TOO_MANY);
            }
            return g;
        }, store.capabilities().maxScopeGraphs(), new ValuesScopeRewriter(store.capabilities().propertyPaths()));
    }

    static GraphScope subtreeScope() {
        Instant now = Instant.now();
        return new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), now, now), now, "tester", null);
    }

    /** A kit store on {@code endpoint}: every graph loaded, all of them in scope; closing it closes the store and the endpoint. */
    static KitStore kit(Endpoint endpoint, Map<Term.Iri, List<Quad>> graphs) {
        GraphStore store = open(endpoint);
        load(store, graphs);
        Set<Term.Iri> onShelf = new LinkedHashSet<>();
        graphs.keySet().stream().filter(g -> com.ash.suci.graph.kit.KitCases.SHELF_GRAPHS.contains(g.value())).forEach(onShelf::add);
        GraphScope all = subtreeScope();
        GraphScope shelf = new GraphScope(((GraphScope.Rule.Subtrees) all.rule()).narrowShelf(new GraphScope.Rule.Shelf(
                java.util.UUID.fromString("5e1f0000-0000-4000-8000-00000000c1c1"), 1, null)), all.asOf(), all.principal(), null);
        return new KitStore(reader(store, graphs.keySet(), onShelf), all, () -> {
            store.close();
            endpoint.close();
        }, shelf);
    }
}
