// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.kit;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.query.ScopedGraphReader;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * The kit's first part through the server's {@link ScopedGraphReader}, over a store that applies no scope at all ({@link UnscopedJenaReader}):
 * the path an external store's answers take. The scope admits every graph; the expansion stands in for the catalogue's.
 */
class ScopedReaderConformanceTest extends SparqlConformanceKit {

    @Override
    protected KitStore open(Map<Term.Iri, List<Quad>> graphs) {
        GraphScope.Rule.Graphs all = new GraphScope.Rule.Graphs(new LinkedHashSet<>(graphs.keySet()));
        UnscopedJenaReader store = new UnscopedJenaReader(graphs.values().stream().flatMap(List::stream).toList());
        ScopedGraphReader reader = new ScopedGraphReader(store, (rule, max) -> all, 2_000);
        Instant now = Instant.now();
        GraphScope scope = new GraphScope(new GraphScope.Rule.Subtrees(List.of(com.ash.suci.core.CallNumber.parse("o=Bank")), List.of(), now, now),
                now, "tester", null);
        return new KitStore(reader, scope, null);
    }
}
