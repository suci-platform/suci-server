// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.kit;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphScope;
import java.util.List;
import java.util.Map;

/**
 * A store under test, loaded with the kit's graphs: the reader the kit asks (for an external store, the server's {@code ScopedGraphReader}
 * over the plugin's reader, exactly as the server reads it) and a scope that admits every graph loaded. {@code shelf} (Sprint 13): a scope of
 * the same subtrees narrowed by a Shelf selector whose members, for the kit's reader, hold exactly {@link KitCases#SHELF_GRAPHS}. {@code close} drops whatever the
 * load made (a database, a dataset, a container's data).
 */
public record KitStore(GraphReader reader, GraphScope scope, AutoCloseable resources, GraphScope shelf) implements AutoCloseable {

    /** A store with no Shelf scope: the kit's Shelf cases are not run on it. */
    public KitStore(GraphReader reader, GraphScope scope, AutoCloseable resources) {
        this(reader, scope, resources, null);
    }

    /** Makes a store under test from the kit's graphs: each a DOMAIN graph, keyed by its IRI, in the order the data gives them. */
    @FunctionalInterface
    public interface Factory {
        KitStore open(Map<Term.Iri, List<Quad>> graphs) throws Exception;
    }

    @Override
    public void close() throws Exception {
        if (resources != null) {
            resources.close();
        }
    }
}
