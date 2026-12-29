// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.ash.suci.graph.kit.KitStore;
import com.ash.suci.graph.kit.PathConformanceKit;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import java.util.List;
import java.util.Map;

/**
 * The conformance kit's property-path cases against the plugin: paths on the default graph are answered over the union of the scope (the
 * query's FROM clauses), paths in {@code GRAPH ?g} over each graph of the scope.
 */
class SparqlPathConformanceTest extends PathConformanceKit {

    @Override
    protected KitStore open(Map<Term.Iri, List<Quad>> graphs) throws Exception {
        return PluginStores.kit(new MiniSparqlEndpoint(), graphs);
    }
}
