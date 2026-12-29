// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.ash.suci.graph.spi.GraphCapabilities;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.graph.spi.GraphWriter;
import java.time.Duration;

/**
 * One remote SPARQL store, as the server's one store per node (Sprint 12). Not in the catalogue's transaction: the Dock writes the outbox and
 * the relay applies it with {@link #writer()}; reads go through the server's scoped reader. No history of its own, so the server refuses an
 * as-of read of Domain KG graphs. Property paths are answered over the union of the scope it is given (its {@code FROM} clauses), every step
 * inside the scope. Thread-safe: everything it holds is immutable.
 */
final class SparqlStore implements GraphStore {

    private final SparqlSettings settings;
    private final SparqlHttp http;
    private final SparqlReader reader;
    private final SparqlWriter writer;
    private final GraphCapabilities capabilities;

    SparqlStore(SparqlSettings settings) {
        this.settings = settings;
        this.http = new SparqlHttp(settings);
        this.reader = new SparqlReader(settings, http);
        this.writer = new SparqlWriter(settings, http);
        // maxPathDepth -1: the store follows a repeat as far as it goes, within the query's time limit
        this.capabilities = new GraphCapabilities(false, false, true, -1, false, settings.maxScopeGraphs(), PlanToSparql.FUNCTIONS);
    }

    @Override
    public String provider() {
        return SparqlProvider.NAME;
    }

    @Override
    public GraphCapabilities capabilities() {
        return capabilities;
    }

    @Override
    public GraphReader reader() {
        return reader;
    }

    @Override
    public GraphWriter writer() {
        return writer;
    }

    @Override
    public GraphPosition position() {
        return new GraphPosition(writer.state().position());
    }

    /**
     * {@code DROP ALL}: every graph, the bookkeeping graph included, so a rebuild starts from position zero. <b>Offline only</b>: it is not
     * fenced (it carries no fencing token, and a SPARQL {@code DROP} cannot be made conditional), so a relay still running would go on
     * writing into the emptied store from its own position. Stop every node, or take the {@code graph-writer} lease away, before clearing,
     * then reset {@code graph_positions} for the provider (CONFIGURATION, "An external graph store").
     */
    @Override
    public void clear(String confirm) {
        if (!SparqlProvider.NAME.equals(confirm)) {
            throw new GraphException(GraphException.Kind.INVALID, "Clearing the graph store needs the confirmation '" + SparqlProvider.NAME + "'.");
        }
        try {
            http.update("DROP SILENT ALL", settings.writeTimeout());
        } catch (SparqlHttp.OutOfTime e) {
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store could not be cleared in time.");
        }
    }

    /** Reachable, and keeping to a query's dataset (the reader's probe, run again here: a store found ignoring it refuses every read). */
    @Override
    public boolean healthy() {
        try {
            Duration t = settings.connectTimeout().compareTo(Duration.ofSeconds(5)) < 0 ? Duration.ofSeconds(5) : settings.connectTimeout();
            return ResultsJson.ask(http.query("ASK { }", t)) && reader.probe(t);
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public void close() {
        http.close();
    }

    @Override
    public String toString() {
        return "SparqlStore[" + settings + "]";
    }
}
