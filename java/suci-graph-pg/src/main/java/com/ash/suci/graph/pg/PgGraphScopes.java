// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.ScopeSql;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.Set;
import javax.sql.DataSource;

/**
 * Turns a subtree scope into the graphs it admits, for a graph store that is given graphs rather than subtrees (Sprint 9). The graphs are
 * decided by the same SQL the PostgreSQL provider applies inside its queries ({@link ScopeSql}): subtrees allowed and denied, the
 * Edition each reader sees (Edition graphs and the Domain KG slices taken from them), and the tier and KG selectors.
 *
 * <p>A scope that admits no graph expands to {@link #NOTHING}, a graph no store holds, so the query runs and answers no rows: an empty
 * scope looks like any scope whose graphs hold nothing that matches. A scope beyond the store's {@code maxScopeGraphs} is refused with
 * {@link #TOO_MANY}, which names no graph and gives no count.
 */
public final class PgGraphScopes {

    /** The answer when the scope admits more graphs than the store takes. */
    public static final String TOO_MANY = "Your scope covers too many graphs for this graph store; narrow it with under.";

    /** The one graph of a scope that admits none: no graph has this IRI. */
    public static final Term.Iri NOTHING = new Term.Iri("urn:suci:graph:nothing");

    private static final System.Logger LOG = System.getLogger(PgGraphScopes.class.getName());

    private final DataSource ds;

    public PgGraphScopes(DataSource ds) {
        this.ds = ds;
    }

    /**
     * The graphs {@code rule} admits, at most {@code maxScopeGraphs} of them; more is refused ({@code UNSUPPORTED}, {@link #TOO_MANY}).
     * Read in one read-only snapshot.
     */
    public GraphScope.Rule.Graphs expand(GraphScope.Rule.Subtrees rule, int maxScopeGraphs) {
        if (rule == null) {
            throw new GraphException(GraphException.Kind.UNSCOPED, "no scope: refused");
        }
        if (maxScopeGraphs < 1) {
            throw new IllegalArgumentException("maxScopeGraphs must be at least 1");
        }
        GraphScope scope = new GraphScope(rule, rule.knownAt(), "scope-expansion", null);
        String sql = "SELECT r.iri FROM rdf_graphs r WHERE r.graph_id IN (" + ScopeSql.cte(scope, false) + ") ORDER BY r.iri LIMIT "
                + ((long) maxScopeGraphs + 1);
        Set<Term.Iri> graphs = new LinkedHashSet<>();
        try (Connection c = ds.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try (Statement st = c.createStatement()) {
                st.execute("SET TRANSACTION READ ONLY");
                st.execute("SET LOCAL statement_timeout = " + QueryLimits.DEFAULT.timeout().toMillis());
                try (ResultSet rs = st.executeQuery(sql)) {
                    while (rs.next()) {
                        graphs.add(new Term.Iri(rs.getString(1)));
                    }
                }
            } finally {
                c.rollback();
                c.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            if ("57014".equals(e.getSQLState()) || "53400".equals(e.getSQLState())) {
                throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph query took longer than its time limit.");
            }
            // the message can quote the statement: the server log has it, the caller gets a fixed sentence and the id to find it
            String id = java.util.UUID.randomUUID().toString();
            LOG.log(System.Logger.Level.ERROR, "Graph scope expansion " + id + " failed", e);
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph query failed; its id in the server log is " + id + ".");
        }
        if (graphs.size() > maxScopeGraphs) {
            throw new GraphException(GraphException.Kind.UNSUPPORTED, TOO_MANY);
        }
        return new GraphScope.Rule.Graphs(graphs.isEmpty() ? Set.of(NOTHING) : graphs);
    }
}
