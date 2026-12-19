// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.query.SparqlParser;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A query that PostgreSQL rejects must not tell the caller why in PostgreSQL's words: those can quote the statement and values from rows
 * outside the caller's scope. The caller gets one fixed sentence and an id; the real error is in the server log under that id.
 */
class PgGraphErrorTest {

    static GraphTestDatabase db;
    static final Instant T = Instant.parse("2100-01-01T00:00:00Z");
    static final GraphScope SCOPE = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), T, T), T, "p", null);

    @BeforeAll
    static void open() throws SQLException {
        db = GraphTestDatabase.create(2);
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    /** A pool whose compiled query is swapped for one PostgreSQL refuses with a message that quotes a value and names a table. */
    static DataSource failing(DataSource real) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (p, m, a) -> {
            Object r = call(real, m, a);
            return r instanceof Connection c ? connection(c) : r;
        });
    }

    static Connection connection(Connection c) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (p, m, a) -> {
            Object r = call(c, m, a);
            return r instanceof Statement s && !(r instanceof java.sql.PreparedStatement) ? statement(s) : r;
        });
    }

    static Statement statement(Statement s) {
        return (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[] {Statement.class}, (p, m, a) -> {
            if (m.getName().equals("executeQuery")) {
                return s.executeQuery("SELECT 'Merger with Hidden Bank plc'::int FROM rdf_quads UNION ALL SELECT 'Merger with Hidden Bank plc'::int");
            }
            return call(s, m, a);
        });
    }

    static Object call(Object target, java.lang.reflect.Method m, Object[] a) throws Throwable {
        try {
            return m.invoke(target, a);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    void aFailingQueryTellsTheCallerNoSqlAndNoData() {
        PgGraphReader reader = new PgGraphReader(failing(db.ds));
        GraphException e = assertThrows(GraphException.class,
                () -> reader.select(SparqlParser.parse("SELECT ?s WHERE { ?s ?p ?o }").plan(), SCOPE, QueryLimits.DEFAULT));
        assertEquals(GraphException.Kind.UNAVAILABLE, e.kind());
        String said = e.getMessage();
        assertTrue(said.matches("The graph query failed; its id in the server log is [0-9a-f-]{36}\\."), said);
        String lower = said.toLowerCase(Locale.ROOT);
        for (String leak : List.of("hidden", "merger", "select", "rdf_", "integer", "syntax", "error:")) {
            assertFalse(lower.contains(leak), "the caller is told " + said);
        }
        assertNull(e.getCause(), "no PostgreSQL error rides along for a handler to print");
    }

    /**
     * A query stopped at its time limit answers what it read so far, decoded in a fresh transaction: that transaction is read only too. The
     * pool's connection reports, before each rollback, whether the transaction it ends was read only.
     */
    @Test
    void afterATimeoutTheDecodingTransactionIsStillReadOnly() throws Exception {
        List<String> readOnly = new java.util.ArrayList<>();
        DataSource slow = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (p, m, a) -> {
            Object r = call(db.ds, m, a);
            if (!(r instanceof Connection c)) {
                return r;
            }
            return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (p2, m2, a2) -> {
                if (m2.getName().equals("rollback") && (a2 == null || a2.length == 0)) {
                    try (Statement st = c.createStatement(); java.sql.ResultSet rs = st.executeQuery("SHOW transaction_read_only")) {
                        rs.next();
                        readOnly.add(rs.getString(1));
                    } catch (java.sql.SQLException e) {
                        readOnly.add("aborted");             // the timeout ended the query's transaction; it is rolled back next
                    }
                }
                Object r2 = call(c, m2, a2);
                if (r2 instanceof Statement s && !(r2 instanceof java.sql.PreparedStatement)) {
                    return Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[] {Statement.class}, (p3, m3, a3) ->
                            m3.getName().equals("executeQuery") && a3 != null && String.valueOf(a3[0]).contains("rdf_quads")
                                    ? s.executeQuery("SELECT 1::bigint FROM pg_sleep(2)") : call(s, m3, a3));
                }
                return r2;
            });
        });
        PgGraphReader reader = new PgGraphReader(slow);
        var answer = reader.select(SparqlParser.parse("SELECT ?s WHERE { ?s ?p ?o }").plan(), SCOPE, new QueryLimits(10, java.time.Duration.ofMillis(100)));
        assertTrue(answer.truncated(), "stopped at the time limit");
        assertEquals(List.of("aborted", "on"), readOnly, "the transaction the answer is decoded in, after the timeout, is read only");
    }
}
