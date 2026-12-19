// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.query.SqlCompiler;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphCapabilities;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;

/**
 * The graph in the Card Catalog's database. Everything committed is applied (the graph is written in the catalog's transaction), so the
 * position is the newest committed outbox row. The pool belongs to the caller: closing the store does not close it.
 */
public final class PgGraphStore implements GraphStore {

    /**
     * Subtree scopes are applied inside the query, so no scope is ever expanded into a list of graphs for this store. Property paths are
     * compiled to recursive SQL that applies the scope at every step, repeating at most {@code SqlCompiler.MAX_PATH_DEPTH} steps.
     */
    public static final GraphCapabilities CAPABILITIES = new GraphCapabilities(true, true, true, SqlCompiler.MAX_PATH_DEPTH, false, Integer.MAX_VALUE,
            SqlCompiler.FUNCTIONS);

    private final DataSource ds;
    private final PgGraphReader reader;
    private final PgTransactionalWriter writer;

    public PgGraphStore(DataSource ds) {
        this.ds = ds;
        this.reader = new PgGraphReader(ds);
        this.writer = new PgTransactionalWriter(ds);
    }

    @Override
    public String provider() {
        return PgGraphProvider.NAME;
    }

    @Override
    public GraphCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public GraphReader reader() {
        return reader;
    }

    /** The writer: a {@link TransactionalGraphWriter}, so the Dock writes the graph in its own transaction. */
    @Override
    public TransactionalGraphWriter writer() {
        return writer;
    }

    @Override
    public GraphPosition position() {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COALESCE(max(position), 0) FROM graph_outbox")) {
            rs.next();
            return new GraphPosition(rs.getLong(1));
        } catch (SQLException e) {
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph position could not be read: " + e.getMessage(), e);
        }
    }

    @Override
    public void clear(String confirm) {
        if (!PgGraphProvider.NAME.equals(confirm)) {
            throw new GraphException(GraphException.Kind.INVALID, "Clearing the graph store needs the confirmation '" + PgGraphProvider.NAME + "'.");
        }
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("TRUNCATE rdf_quads, rdf_graphs, rdf_terms");
        } catch (SQLException e) {
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph store could not be cleared: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean healthy() {
        try (Connection c = ds.getConnection()) {
            return c.isValid(2);
        } catch (SQLException e) {
            return false;
        }
    }

    @Override
    public void close() {
    }
}
