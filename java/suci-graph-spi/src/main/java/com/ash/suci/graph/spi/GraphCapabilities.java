// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import java.util.Set;

/**
 * What a provider can do. Sūci adapts to it (a plan a provider cannot run is refused before it is sent, never half-run), and the
 * conformance kit checks that a provider does exactly what it declares.
 *
 * @param sameTransactionAsCatalog true only when the graph lives in the Card Catalog's own PostgreSQL database: an Edition's card and
 *                                 its graph then commit together; otherwise they meet through the outbox (eventually, with a position)
 * @param history                  as-of reads of DOMAIN graphs are answered by the store itself; otherwise Sūci keeps the history
 * @param propertyPaths            SPARQL 1.1 property paths, with {@code maxPathDepth} for unbounded repeats (-1: no limit). A store not in
 *                                 the catalogue's transaction that declares them answers a path on the default graph over the union of the
 *                                 graphs it is given and nothing else, every step inside them (Sprint 12)
 * @param rdfStar                  quoted triples
 * @param maxScopeGraphs           the most named graphs one query may be restricted to; beyond it Sūci uses a materialised Shelf graph
 * @param functions                the expression functions supported (SPARQL 1.1 names)
 */
public record GraphCapabilities(
        boolean sameTransactionAsCatalog,
        boolean history,
        boolean propertyPaths,
        int maxPathDepth,
        boolean rdfStar,
        int maxScopeGraphs,
        Set<String> functions) {

    public GraphCapabilities {
        functions = Set.copyOf(functions);
        if (maxScopeGraphs < 1) {
            throw new IllegalArgumentException("maxScopeGraphs must be at least 1");
        }
    }
}
