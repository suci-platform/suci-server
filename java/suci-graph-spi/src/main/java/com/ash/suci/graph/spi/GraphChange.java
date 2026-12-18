// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import java.util.List;

/**
 * One change to the graph store. Every change has a {@code changeId}, unique for ever: applying a change twice has the effect of once,
 * so a retry after a node failure is safe (§8.16). Changes come from the graph outbox ({@code suci.graph_outbox}) in position order.
 */
public sealed interface GraphChange {

    String changeId();

    /** A new named graph with all its quads (an Edition graph is only ever created, never edited). */
    record CreateGraph(String changeId, Term.Iri graph, GraphTier tier, List<Quad> quads) implements GraphChange {
        public CreateGraph {
            quads = List.copyOf(quads);
            for (Quad q : quads) {
                if (!q.graph().equals(graph)) {
                    throw new IllegalArgumentException("quad in " + q.graph() + " given for " + graph);
                }
            }
        }
    }

    /** Statements added to a DOMAIN or SHELF graph. */
    record AddQuads(String changeId, List<Quad> quads) implements GraphChange {
        public AddQuads {
            quads = List.copyOf(quads);
        }
    }

    /** Statements retired from a DOMAIN or SHELF graph (a provider with history keeps them for as-of reads). */
    record RemoveQuads(String changeId, List<Quad> quads) implements GraphChange {
        public RemoveQuads {
            quads = List.copyOf(quads);
        }
    }

    /** A whole graph removed: a shredded Edition, a rebuilt Shelf graph. */
    record DropGraph(String changeId, Term.Iri graph, String reason) implements GraphChange {
    }
}
