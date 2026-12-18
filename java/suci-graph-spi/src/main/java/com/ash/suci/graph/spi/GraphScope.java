// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import com.ash.suci.graph.model.Term;
import java.time.Instant;
import java.util.Set;

/**
 * What one query may see: the named graphs that are <b>both</b> permitted by the reader's Library Card <b>and</b> visible at the
 * query's {@code asOf} time. Sūci computes it in the Card Catalog (ACL history and Edition events, both bitemporal), so every provider
 * gets access control and the Time Machine the same way: by restricting each pattern to these graphs. No provider decides access.
 *
 * <p>{@code token} names the same set for a provider that caches it (a temporary table in PostgreSQL); the set itself is authoritative.
 */
public record GraphScope(Set<Term.Iri> graphs, Instant asOf, String principal, String token) {
    public GraphScope {
        graphs = Set.copyOf(graphs);
        if (asOf == null || principal == null || principal.isBlank()) {
            throw new IllegalArgumentException("a scope has an as-of time and a principal");
        }
    }

    public boolean isEmpty() {
        return graphs.isEmpty();
    }
}
