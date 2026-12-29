// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import com.ash.suci.graph.kit.KitStore;
import com.ash.suci.graph.kit.SparqlConformanceKit;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import java.util.List;
import java.util.Map;

/** The conformance kit's first part (suci-graph-kit), run unchanged on the PostgreSQL provider. */
class PgSparqlConformanceTest extends SparqlConformanceKit {

    @Override
    protected KitStore open(Map<Term.Iri, List<Quad>> graphs) throws Exception {
        return PgKitStores.open(graphs);
    }
}
