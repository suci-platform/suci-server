// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Reads an append-only log in position order without ever skipping a row that commits late (Sprint 10, taken out of the graph outbox
 * relay): the relay and the Graph Lens read {@code graph_outbox} with it, and VisibleNow, search (S11) and the change feed (S12) read
 * {@code publication_log}. The log has a {@code position} (an identity) and the writing transaction's {@code tx_id}.
 *
 * <p><b>The horizon.</b> Positions are taken before commit, so a lower position can commit after a higher one. A cursor reads only rows
 * whose transaction is older than every transaction still running ({@code tx_id < pg_snapshot_xmin(pg_current_snapshot())}), server-wide.
 *
 * <p><b>Contiguity.</b> That alone is not enough: a transaction may get its id before another and its position after it, so a committed
 * row can be older than a running one while a lower position is still on its way. So positions must also be contiguous. A gap is waited out
 * until every transaction that was running when the gap was first seen has ended; a gap that is still there then is a rolled-back
 * transaction's, and is passed over. The gap and the transaction id that settles it are kept together, so a barrier taken for one gap is
 * never used to pass another.
 *
 * <p><b>The barrier</b> is a transaction id given out after the gap was seen, so it is above that of whoever holds the gap: a writer has
 * its id before it takes a position (the {@code *_writer_id} triggers). A snapshot's xmax will not do: it is one past the newest
 * <em>finished</em> transaction, and a running one can be at or above it. A reader in autocommit takes the barrier at once; a reader inside
 * a transaction has its own id from before the gap, so it takes its next transaction's.
 *
 * <p>One cursor belongs to one reader; it is not shared between threads that read different positions. Its state is only the gap being
 * waited out: {@link #reset} forgets it (a reader that lost its lease starts afresh).
 *
 * @param <R> what a row is read as
 */
public final class OutboxCursor<R> {

    /** Reads one row; the position is column 1, and the reader may read it again. */
    @FunctionalInterface
    public interface RowReader<R> {
        R read(ResultSet rs) throws SQLException;
    }

    /** A row and its position. */
    public record Entry<R>(long position, R row) {
    }

    private static final Pattern NAME = Pattern.compile("^[a-z_][a-z0-9_]*$");

    private final String sql;
    private final RowReader<R> reader;
    private Long gapPosition;
    private Long gapSeenBy;       // the reader's transaction when the gap was first seen
    private Long gapBarrier;      // null: not taken yet

    /**
     * @param table   the log ({@code graph_outbox}, {@code publication_log})
     * @param columns the columns read after {@code position}, as SQL (the class's own constants, never a request's)
     * @param reader  reads a row: column 1 is {@code position}, then {@code columns}
     */
    public OutboxCursor(String table, String columns, RowReader<R> reader) {
        if (!NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("not a table name: " + table);
        }
        this.reader = Objects.requireNonNull(reader, "reader");
        this.sql = "SELECT position" + (columns == null || columns.isBlank() ? "" : ", " + columns) + " FROM " + table
                + " WHERE position > ? AND tx_id < pg_snapshot_xmin(pg_current_snapshot()) ORDER BY position LIMIT ?";
    }

    /**
     * The rows after {@code after} that may be applied now, at most {@code limit}: settled (older than every running transaction) and
     * contiguous from {@code after + 1}, except across a gap proven to be a rolled-back transaction's. Empty while a gap is waited out.
     */
    public synchronized List<Entry<R>> next(Connection c, long after, int limit) throws SQLException {
        long before = oldestRunning(c);
        List<Entry<R>> rows = read(c, after, limit);
        List<Entry<R>> out = new ArrayList<>();
        long expected = after + 1;
        boolean gapSeen = false;
        for (Entry<R> r : rows) {
            if (r.position() != expected) {
                gapSeen = true;
                if (gapPosition == null || gapPosition != expected) {
                    gapPosition = expected;
                    gapSeenBy = transactionId(c);
                    gapBarrier = c.getAutoCommit() ? gapSeenBy : null;
                    break;
                }
                if (gapBarrier == null) {
                    long own = transactionId(c);
                    gapBarrier = c.getAutoCommit() || own != gapSeenBy ? Long.valueOf(own) : null;
                    break;
                }
                if (before < gapBarrier) {
                    break;
                }
                reset();
                gapSeen = false;
            }
            out.add(r);
            expected = r.position() + 1;
        }
        if (!gapSeen) {
            reset();
        }
        return out;
    }

    /** The position of the gap being waited out, or null. */
    public synchronized Long waitingAt() {
        return gapPosition;
    }

    /** Forgets the gap being waited out. */
    public synchronized void reset() {
        gapPosition = null;
        gapSeenBy = null;
        gapBarrier = null;
    }

    private List<Entry<R>> read(Connection c, long after, int limit) throws SQLException {
        List<Entry<R>> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, after);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Entry<>(rs.getLong(1), reader.read(rs)));
                }
            }
        }
        return out;
    }

    /** The xmin of a fresh snapshot: every transaction below it has ended. */
    private static long oldestRunning(Connection c) throws SQLException {
        return id(c, "SELECT pg_snapshot_xmin(pg_current_snapshot())::text");
    }

    /** The id of the connection's transaction, given out now if it had none (in autocommit: a new one). */
    private static long transactionId(Connection c) throws SQLException {
        return id(c, "SELECT pg_current_xact_id()::text");
    }

    private static long id(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return Long.parseLong(rs.getString(1));
        }
    }

    /** The highest position of {@code table} this connection's snapshot sees (0 when none): the head a reader's applied position is compared with. */
    public static long head(Connection c, String table) throws SQLException {
        if (!NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("not a table name: " + table);
        }
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COALESCE(max(position), 0) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
