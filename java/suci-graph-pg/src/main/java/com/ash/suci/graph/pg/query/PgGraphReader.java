// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.query;

import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.stream.Stream;
import javax.sql.DataSource;

/**
 * Reads the graph in Sūci's own PostgreSQL. Each call is one read-only, repeatable-read transaction: the constants are resolved, the
 * compiled statement runs under the caller's {@code statement_timeout}, and the answer's term ids are decoded, all in the same snapshot.
 */
public final class PgGraphReader implements GraphReader {

    private static final String TIMEOUT = "57014";
    /** temp_file_limit and the like: a statement that outgrows the temporary space the role is given stops as a timed-out query does. */
    private static final String TEMP_LIMIT = "53400";
    private static final String TOO_MANY_SEEDS = "This path starts from too many nodes; narrow the query.";
    private static final System.Logger LOG = System.getLogger(PgGraphReader.class.getName());

    private final DataSource ds;

    public PgGraphReader(DataSource ds) {
        this.ds = ds;
    }

    @Override
    public Solutions select(QueryPlan plan, GraphScope scope, QueryLimits limits) {
        GraphScope.require(scope);
        SqlCompiler.check(plan);
        QueryLimits l = limits == null ? QueryLimits.DEFAULT : limits;
        long cap = Math.max(0, l.maxRows());
        return inTransaction(l, c -> {
            SqlCompiler.Compiled q = SqlCompiler.compile(c, plan, scope, false, cap + 1);
            checkSeeds(c, q);
            List<Long[]> rows = new ArrayList<>();
            Solutions.Truncation by = null;
            try (Statement st = c.createStatement()) {
                st.setFetchSize(1000);
                try (ResultSet rs = st.executeQuery(q.sql())) {
                    int n = q.vars().size();
                    while (rs.next()) {
                        if (rows.size() == cap) {
                            by = Solutions.Truncation.ROWS;
                            break;
                        }
                        Long[] row = new Long[n];
                        for (int k = 0; k < n; k++) {
                            long v = rs.getLong(k + 1);
                            row[k] = rs.wasNull() ? null : v;
                        }
                        rows.add(row);
                    }
                }
            } catch (SQLException e) {
                if (!stopped(e)) {
                    throw e;
                }
                by = Solutions.Truncation.TIME;   // stopped at the time limit: what was read is the partial answer
                c.rollback();
                begin(c, l);                      // the decoding transaction is as read-only as the one the timeout ended
            }
            if (by == null && !q.depthChecks().isEmpty()) {
                try {
                    if (anyTrue(c, q.depthChecks())) {
                        by = Solutions.Truncation.DEPTH;
                    }
                } catch (SQLException e) {
                    if (!stopped(e)) {
                        throw e;
                    }
                    by = Solutions.Truncation.TIME;
                    c.rollback();
                    begin(c, l);
                }
            }
            Set<Long> ids = new HashSet<>();
            for (Long[] r : rows) {
                for (Long v : r) {
                    if (v != null) {
                        ids.add(v);
                    }
                }
            }
            Map<Long, Term> terms = TermDecoder.decode(c, ids, q.synthetic());
            List<Map<String, Term>> out = new ArrayList<>(rows.size());
            for (Long[] r : rows) {
                Map<String, Term> m = new HashMap<>();
                for (int k = 0; k < r.length; k++) {
                    if (r[k] != null) {
                        m.put(q.vars().get(k), terms.get(r[k]));
                    }
                }
                out.add(m);
            }
            return new ListSolutions(q.vars(), out, by);
        });
    }

    @Override
    public boolean ask(QueryPlan plan, GraphScope scope, QueryLimits limits) {
        return askBounded(plan, scope, limits).yes();
    }

    /**
     * A no found with a repeated path stopped at its depth cap may be wrong (the pair may lie further away), so the same depth checks a
     * SELECT runs say so: DEPTH. A yes needs no check. A depth check that runs out of time says TIME.
     */
    @Override
    public Asked askBounded(QueryPlan plan, GraphScope scope, QueryLimits limits) {
        GraphScope.require(scope);
        SqlCompiler.check(plan);
        QueryLimits l = limits == null ? QueryLimits.DEFAULT : limits;
        return inTransaction(l, c -> {
            SqlCompiler.Compiled q = SqlCompiler.compile(c, plan, scope, true, 1);
            checkSeeds(c, q);
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(q.sql())) {
                if (rs.next()) {
                    return new Asked(true, null);
                }
            }
            if (q.depthChecks().isEmpty()) {
                return new Asked(false, null);
            }
            try {
                return new Asked(false, anyTrue(c, q.depthChecks()) ? Solutions.Truncation.DEPTH : null);
            } catch (SQLException e) {
                if (!stopped(e)) {
                    throw e;
                }
                return new Asked(false, Solutions.Truncation.TIME);
            }
        });
    }

    @Override
    public Stream<Quad> graph(Term.Iri graph, GraphScope scope) {
        GraphScope.require(scope);
        return inTransaction(QueryLimits.DEFAULT, c -> {
            String sql = "WITH scope AS MATERIALIZED (" + ScopeSql.cte(scope, false) + ") SELECT q.s, q.p, q.o FROM rdf_quads q "
                    + "WHERE q.g = (SELECT graph_id FROM rdf_graphs WHERE iri = ? AND dropped_at IS NULL) AND q.g IN (SELECT graph_id FROM scope) AND "
                    + ScopeSql.current("q", ScopeSql.knownAt(scope)) + " ORDER BY q.s, q.p, q.o";
            List<long[]> rows = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, graph.value());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)});
                    }
                }
            }
            Set<Long> ids = new HashSet<>();
            rows.forEach(r -> {
                ids.add(r[0]);
                ids.add(r[1]);
                ids.add(r[2]);
            });
            Map<Long, Term> t = TermDecoder.decode(c, ids, Map.of());
            return rows.stream().map(r -> new Quad(graph, t.get(r[0]), (Term.Iri) t.get(r[1]), t.get(r[2]))).toList().stream();
        });
    }

    /** Refuses a query whose join gives a path more starting nodes than {@link SqlCompiler#MAX_PATH_SEEDS}, before the query runs. */
    private static void checkSeeds(Connection c, SqlCompiler.Compiled q) throws SQLException {
        for (String check : q.seedChecks()) {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(check)) {
                rs.next();
                if (rs.getLong(1) > SqlCompiler.MAX_PATH_SEEDS) {
                    throw new GraphException(GraphException.Kind.UNSUPPORTED, TOO_MANY_SEEDS);
                }
            }
        }
    }

    private static boolean anyTrue(Connection c, List<String> checks) throws SQLException {
        for (String check : checks) {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(check)) {
                if (rs.next() && rs.getBoolean(1)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The statement stopped at a limit: the time limit, or the role's temporary space. */
    static boolean stopped(SQLException e) {
        return TIMEOUT.equals(e.getSQLState()) || TEMP_LIMIT.equals(e.getSQLState());
    }

    private interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T inTransaction(QueryLimits limits, Work<T> work) {
        try (Connection c = ds.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try {
                begin(c, limits);
                return work.run(c);
            } finally {
                c.rollback();
                c.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            if (stopped(e)) {
                throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph query took longer than its time limit.", e);
            }
            // PostgreSQL's message can quote the statement or values from rows the caller may not see: it goes to the server log only,
            // and the caller gets a fixed sentence with an id to find it there (and no cause, which a handler might print)
            String id = java.util.UUID.randomUUID().toString();
            LOG.log(System.Logger.Level.ERROR, "Graph query " + id + " failed", e);
            throw new GraphException(GraphException.Kind.UNAVAILABLE, "The graph query failed; its id in the server log is " + id + ".");
        }
    }


    /** Starts a reader's transaction: read only, with the caller's limits. */
    private static void begin(Connection c, QueryLimits limits) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("SET TRANSACTION READ ONLY");
        }
        setLimits(c, limits);
    }

    private static void setLimits(Connection c, QueryLimits limits) throws SQLException {
        // never 0, which PostgreSQL reads as no limit at all: a recursive path must always stop
        java.time.Duration t = limits.timeout() == null || limits.timeout().isZero() || limits.timeout().isNegative()
                ? QueryLimits.DEFAULT.timeout() : limits.timeout();
        long ms = Math.max(1, t.toMillis());
        try (Statement st = c.createStatement()) {
            st.execute("SET LOCAL statement_timeout = " + ms);
            st.execute("SET LOCAL standard_conforming_strings = on");
        }
    }

    /** An answer held in memory (at most the caller's row limit). */
    static final class ListSolutions implements Solutions {
        private final List<String> vars;
        private final Iterator<Map<String, Term>> rows;
        private final Truncation by;

        ListSolutions(List<String> vars, List<Map<String, Term>> rows, Truncation by) {
            this.vars = List.copyOf(vars);
            this.rows = rows.iterator();
            this.by = by;
        }

        @Override
        public List<String> vars() {
            return vars;
        }

        @Override
        public boolean truncated() {
            return by != null;
        }

        @Override
        public Truncation truncatedBy() {
            return by;
        }

        @Override
        public boolean hasNext() {
            return rows.hasNext();
        }

        @Override
        public Map<String, Term> next() {
            if (!rows.hasNext()) {
                throw new NoSuchElementException();
            }
            return rows.next();
        }

        @Override
        public void close() {
        }
    }
}
