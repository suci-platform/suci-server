// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.ash.suci.graph.kit.KitStore;
import com.ash.suci.graph.kit.SparqlConformanceKit;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import java.util.List;
import java.util.Map;

/** The conformance kit's SPARQL cases against the plugin, over HTTP to the in-process endpoint, read through the server's scoped reader. */
class SparqlConformanceTest extends SparqlConformanceKit {

    @Override
    protected KitStore open(Map<Term.Iri, List<Quad>> graphs) throws Exception {
        return PluginStores.kit(new MiniSparqlEndpoint(), graphs);
    }
}
