// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/**
 * The indexes of {@code rdf_quads}, dropped for a rebuild load and built again exactly as the schema file declares them. The text of each
 * is read from the catalog before the drop, so this class never carries a second copy of the definitions; the copies below are only for a
 * store a crashed load left without them. Each partition's indexes are built on their own connection, in parallel, with a large
 * {@code maintenance_work_mem}, and attached to the parent's index at the end, which makes the parent's index valid.
 */
final class QuadIndexes {

    /** The schema file's declarations (db/suci-schema.sql, Knowledge graphs), used only when the catalog has none. */
    static final List<String> DECLARED = List.of(
            "CREATE UNIQUE INDEX rdf_quads_current ON ONLY rdf_quads USING btree (g, s, p, o) WHERE (tx_to IS NULL)",
            "CREATE INDEX rdf_quads_spo ON ONLY rdf_quads USING btree (s, p, o, g)",
            "CREATE INDEX rdf_quads_pos ON ONLY rdf_quads USING btree (p, o, s, g)",
            "CREATE INDEX rdf_quads_osp ON ONLY rdf_quads USING btree (o, s, p, g)",
            "CREATE INDEX rdf_quads_gpso ON ONLY rdf_quads USING btree (g, p, s, o)",
            "CREATE INDEX rdf_quads_gpos ON ONLY rdf_quads USING btree (g, p, o, s)");

    private static final Pattern DEF = Pattern.compile("^(CREATE (?:UNIQUE )?INDEX )(\\S+)( ON )ONLY (\\S+?)(rdf_quads)( .*)$");

    record Def(String name, String sql, boolean unique) {
        /** The same index on one partition, named after it. */
        String onPartition(String partition) {
            Matcher m = DEF.matcher(sql);
            if (!m.matches()) {
                throw new IllegalStateException("cannot read the index definition: " + sql);
            }
            return m.group(1) + partition + "_" + name.replaceFirst("^rdf_quads_", "") + m.group(3) + m.group(4) + partition + m.group(6);
        }

        String childName(String partition) {
            return partition + "_" + name.replaceFirst("^rdf_quads_", "");
        }
    }

    private QuadIndexes() {
    }

    static Def parse(String sql) {
        Matcher m = DEF.matcher(sql);
        if (!m.matches()) {
            throw new IllegalStateException("cannot read the index definition: " + sql);
        }
        return new Def(m.group(2), sql, sql.startsWith("CREATE UNIQUE"));
    }

    /** The parent's indexes now, in a stable order (the unique one first). */
    static List<Def> capture(Connection c) throws SQLException {
        List<Def> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = current_schema() AND tablename = 'rdf_quads' ORDER BY indexname")) {
            while (rs.next()) {
                out.add(parse(rs.getString(1)));
            }
        }
        if (out.isEmpty()) {
            DECLARED.forEach(d -> out.add(parse(d)));
        }
        out.sort((a, b) -> Boolean.compare(b.unique(), a.unique()));
        return out;
    }

    static List<String> partitions(Connection c) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid WHERE i.inhparent = 'rdf_quads'::regclass ORDER BY 1")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    static void drop(Connection c, List<Def> defs) throws SQLException {
        try (Statement st = c.createStatement()) {
            for (Def d : defs) {
                st.execute("DROP INDEX IF EXISTS " + d.name());
            }
        }
    }

    /** Builds every index again; returns the duplicate statements removed from partitions so the unique index could be built. */
    static long rebuild(DataSource ds, List<Def> defs, int threads, String maintenanceWorkMem) throws SQLException {
        List<String> partitions;
        try (Connection c = ds.getConnection()) {
            partitions = partitions(c);
            try (Statement st = c.createStatement()) {
                for (Def d : defs) {
                    st.execute("DROP INDEX IF EXISTS " + d.name());      // a crashed load's invalid leftovers
                    st.execute(d.sql());                                 // the parent's index: ON ONLY, so invalid until every partition is attached
                }
            }
        }
        AtomicLong removed = new AtomicLong();
        ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(threads, partitions.size()));
        try {
            List<Future<?>> done = new ArrayList<>();
            for (String part : partitions) {
                done.add(pool.submit(() -> {
                    try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                        st.execute("SET maintenance_work_mem = '" + maintenanceWorkMem + "'");
                        st.execute("SET synchronous_commit = off");
                        for (Def d : defs) {
                            st.execute("DROP INDEX IF EXISTS " + d.childName(part));      // an unattached leftover of a build thrown away
                            try {
                                st.execute(d.onPartition(part));
                            } catch (SQLException e) {
                                if (!"23505".equals(e.getSQLState())) {
                                    throw e;
                                }
                                // the file repeated a statement: a graph holds each current statement once, so keep the first
                                synchronized (locks.computeIfAbsent(part, k -> new Object())) {
                                    removed.addAndGet(st.executeUpdate("DELETE FROM " + part + " WHERE ctid IN (SELECT ctid FROM ("
                                            + "SELECT ctid, row_number() OVER (PARTITION BY g, s, p, o ORDER BY ctid) rn FROM " + part
                                            + " WHERE tx_to IS NULL) x WHERE rn > 1)"));
                                }
                                st.execute("DROP INDEX IF EXISTS " + d.childName(part));
                                st.execute(d.onPartition(part));
                            }
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> f : done) {
                f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException("index build interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof SQLException s ? s : new SQLException("index build failed: " + e.getCause(), e.getCause());
        } finally {
            pool.shutdownNow();
        }
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            for (String part : partitions) {
                for (Def d : defs) {
                    st.execute("ALTER INDEX " + d.name() + " ATTACH PARTITION " + d.childName(part));
                }
            }
        }
        return removed.get();
    }
}
