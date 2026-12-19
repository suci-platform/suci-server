// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.write;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Removes dictionary terms that no statement uses any more, once a graph is dropped (S8 gate, carried into Sprint 9). A literal can hold
 * the plaintext of a shredded Edition, so dropping its graph is not enough: the term must go too, unless another graph still states it.
 *
 * <p><b>Why a lock.</b> A writer reuses a term without locking its row ({@code INSERT ... ON CONFLICT DO NOTHING} finds it there), and only
 * later, in the same transaction, inserts the statement that uses it. A collector that checked for references in between would see none
 * and delete a term about to be used. So every writer of terms holds a shared transaction lock on {@link #LOCK} from before it reuses a
 * term until it commits, and the collector takes the same lock exclusively before it looks: it waits for every writer in flight to commit
 * (their statements are then visible to its next statement, which reads a fresh snapshot), and writers that start later wait for it, then
 * insert again whatever it removed. Writers never wait for each other on this lock.
 *
 * <p><b>Lock order.</b> The exclusive lock is always taken first among the graph store's locks: the writer takes it at the start of a
 * change list that drops a graph, before any {@code rdf_graphs} or {@code rdf_terms} row lock, and a shred's transaction calls the writer
 * after locking only its key and catalogue rows, which no term writer waits for while holding the shared lock. (The one exception is an
 * orphaned Edition graph retired by a create, rare by construction.) The terms freed by every drop of a change list are collected once,
 * at its end.
 *
 * <p>Kept, whatever the dropped graph held: a term any statement still uses (current or retired: history is read as of earlier times), a
 * datatype a literal names, and the IRI of a graph that is not dropped (a scope binds {@code ?g} through it).
 */
public final class TermCollector {

    /** The advisory lock writers share and the collector takes alone ("SuciTerm"). */
    public static final long LOCK = 0x5375636954657266L;

    /** Terms checked per statement, so a large reference graph does not make one huge statement. */
    static final int BATCH = 10_000;

    private static final String UNUSED = "NOT EXISTS (SELECT 1 FROM rdf_quads q WHERE q.s = t.term_id) "
            + "AND NOT EXISTS (SELECT 1 FROM rdf_quads q WHERE q.p = t.term_id) AND NOT EXISTS (SELECT 1 FROM rdf_quads q WHERE q.o = t.term_id)";

    private TermCollector() {
    }

    /** Called by a writer before it inserts or reuses terms; held until its transaction ends. */
    public static void share(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock_shared(?)")) {
            ps.setLong(1, LOCK);
            ps.execute();
        }
    }

    /** Taken before the statements of a dropped graph are deleted: from here until commit no writer reuses a term. */
    public static void exclusive(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
            ps.setLong(1, LOCK);
            ps.execute();
        }
    }

    /**
     * Deletes a graph's statements and returns the distinct term ids they used, with the datatypes of their literals: the candidates for
     * {@link #collect}. The caller holds {@link #exclusive}.
     */
    static long[] deleteStatements(Connection c, long graphId) throws SQLException {
        List<Long> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("WITH gone AS (DELETE FROM rdf_quads WHERE g = ? RETURNING s, p, o), "
                + "used AS (SELECT DISTINCT x FROM gone, LATERAL (VALUES (gone.s), (gone.p), (gone.o)) v(x)) "
                + "SELECT x FROM used UNION SELECT t.datatype_id FROM rdf_terms t JOIN used ON t.term_id = used.x WHERE t.datatype_id IS NOT NULL "
                + "ORDER BY 1")) {
            ps.setLong(1, graphId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getLong(1));
                }
            }
        }
        return out.stream().mapToLong(Long::longValue).toArray();
    }

    /**
     * Deletes those of {@code candidates} that nothing uses any more; returns how many. The caller holds {@link #exclusive} and has deleted
     * the statements in an earlier statement of the same transaction.
     */
    public static int collect(Connection c, long[] candidates) throws SQLException {
        int removed = 0;
        for (int from = 0; from < candidates.length; from += BATCH) {
            Long[] ids = Arrays.stream(Arrays.copyOfRange(candidates, from, Math.min(candidates.length, from + BATCH))).boxed().toArray(Long[]::new);
            // literals first: a literal names its datatype, which may be a candidate too
            removed += delete(c, "DELETE FROM rdf_terms t WHERE t.term_id = ANY(?) AND t.kind = 3 AND " + UNUSED, ids);
            removed += delete(c, "DELETE FROM rdf_terms t WHERE t.term_id = ANY(?) AND t.kind IN (1, 2) AND " + UNUSED
                    + " AND NOT EXISTS (SELECT 1 FROM rdf_terms d WHERE d.datatype_id = t.term_id)"
                    + " AND NOT EXISTS (SELECT 1 FROM rdf_graphs g WHERE g.iri = t.lexical AND g.dropped_at IS NULL)", ids);
        }
        return removed;
    }

    private static int delete(Connection c, String sql, Long[] ids) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setArray(1, c.createArrayOf("bigint", ids));
            return ps.executeUpdate();
        }
    }
}
