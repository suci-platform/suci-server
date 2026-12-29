// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.ash.suci.graph.kit.KitStore;
import com.ash.suci.graph.kit.PathConformanceKit;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import java.util.List;
import java.util.Map;

/** The certification run (owner decision 1): the kit's property-path cases against the plugin on Apache Jena Fuseki, embedded on loopback. */
class FusekiPathConformanceTest extends PathConformanceKit {

    @Override
    protected KitStore open(Map<Term.Iri, List<Quad>> graphs) {
        return PluginStores.kit(new FusekiEndpoint(), graphs);
    }
}
