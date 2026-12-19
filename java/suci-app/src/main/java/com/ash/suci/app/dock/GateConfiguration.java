// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import com.ash.suci.app.graph.GraphStores;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import com.ash.suci.ontology.ShaclGate;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.PgHoldShelf;
import com.ash.suci.persistence.PgOntologies;
import com.ash.suci.persistence.epoch.NowBindings;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The Dock's gate (Sprint 8): the SHACL gate, the Hold Shelf's storage, the graph store's writer (GraphStores), wired into the Dock and into shredding. */
@Configuration
public class GateConfiguration {

    /** Compiled ontology Editions kept per node (an Edition never changes, so a compiled one never goes stale). */
    static final int COMPILED_ONTOLOGIES = 256;

    @Bean
    ShaclGate shaclGate(PgOntologies ontologies) {
        return new ShaclGate(v -> ontologies.edition(v).map(e -> new ShaclGate.Source(e.ontologyIri(), e.owl(), e.shacl())).orElse(null),
                COMPILED_ONTOLOGIES);
    }

    @Bean
    PgHoldShelf holdShelf(DataSource ds) {
        return new PgHoldShelf(ds);
    }

    @Bean(destroyMethod = "close")
    GraphStores graphStores(ObjectProvider<TransactionalGraphWriter> given, SuciConfig config, DataSource ds) {
        return new GraphStores(given::getIfAvailable, config.graph(), ds);
    }

    @Bean
    Gate dockGate(PgOntologies ontologies, ShaclGate shacl, PgDock dock, GraphStores store, NowBindings bindings) {
        return new Gate(ontologies, shacl, dock, store::writer, bindings::view);
    }

    @Bean
    SmartInitializingSingleton gateWiring(DockService dock, Gate gate, PgEditionKeys keys, GraphStores store) {
        return () -> {
            dock.gate(gate);
            keys.onShred((c, iris) -> store.writer().apply(c, iris.stream()
                    .<GraphChange>map(i -> new GraphChange.DropGraph("drop-graph:" + i, new Term.Iri(i), "shredded")).toList()));
        };
    }
}
