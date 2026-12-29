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
 * waited out: {@link #reset} forgets it (a reader that lost its lease starts afresh). A reader that keeps no state between calls (the change
 * feed, Sprint 12) holds the gap itself as a {@link Pending} and uses {@link #next(Connection, long, int, Pending)} or {@link #horizon}: one
 * rule ({@code settle}) serves every reader of either log, so the relay, VisibleNow, the Graph Lens and the feed wait for the same horizon.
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

    /**
     * The gap being waited out, as a value (Sprint 12): {@code position} is the first missing one, {@code seenBy} the reader's transaction when
     * it was first seen, {@code barrier} the transaction id that settles it (null: not taken yet). A reader that keeps no state between calls
     * (the change feed, which seals it into its cursor) passes it back on its next call; the barrier stays tied to its gap.
     */
    public record Pending(long position, long seenBy, Long barrier) {
    }

    /** What one read may pass: the rows (contiguous from {@code after + 1}, except across a gap proven empty) and the gap still waited out. */
    public record Step<R>(List<Entry<R>> rows, Pending pending) {
        public Step {
            rows = List.copyOf(rows);
        }
    }

    /** How far a log is settled from a position: every position in {@code (after, upTo]} may be read now; {@code upTo == after} when none. */
    public record Horizon(long upTo, Pending pending) {
    }

    private static final Pattern NAME = Pattern.compile("^[a-z_][a-z0-9_]*$");

    private final String sql;
    private final RowReader<R> reader;
    private Pending pending;

    /**
     * @param table   the log ({@code graph_outbox}, {@code publication_log})
     * @param columns the columns read after {@code position}, as SQL (the class's own constants, never a request's)
     * @param reader  reads a row: column 1 is {@code position}, then {@code columns}
     */
    public OutboxCursor(String table, String columns, RowReader<R> reader) {
        this.reader = Objects.requireNonNull(reader, "reader");
        this.sql = "SELECT position" + (columns == null || columns.isBlank() ? "" : ", " + columns) + " FROM " + table(table)
                + " WHERE position > ? AND tx_id < pg_snapshot_xmin(pg_current_snapshot()) ORDER BY position LIMIT ?";
    }

    /**
     * The rows after {@code after} that may be applied now, at most {@code limit}: settled (older than every running transaction) and
     * contiguous from {@code after + 1}, except across a gap proven to be a rolled-back transaction's. Empty while a gap is waited out.
     */
    public synchronized List<Entry<R>> next(Connection c, long after, int limit) throws SQLException {
        Step<R> step = next(c, after, limit, pending);
        pending = step.pending();
        return step.rows();
    }

    /** {@link #next(Connection, long, int)} for a reader that keeps the gap itself: {@code pending} is what its last call returned (null at first). */
    public Step<R> next(Connection c, long after, int limit, Pending pending) throws SQLException {
        long before = oldestRunning(c);
        List<Entry<R>> rows = read(c, after, limit);
        long[] positions = rows.stream().mapToLong(Entry::position).toArray();
        Settled s = settle(c, after, positions, pending, before);
        return new Step<>(rows.subList(0, s.passed), s.pending);
    }

    /**
     * How far {@code table} is settled after {@code after}, looking at no more than {@code window} positions ahead: the shared horizon the
     * change feed serves below (Sprint 12). It reads positions only, never rows, so its cost follows the log's global volume and nothing a
     * reader may or may not see. {@code pending} as for {@link #next(Connection, long, int, Pending)}. When the window holds no settled
     * position, the first settled one past it is looked at too, so a gap wider than the window is waited out and passed like any other.
     */
    public static Horizon horizon(Connection c, String table, long after, int window, Pending pending) throws SQLException {
        if (window < 1) {
            throw new IllegalArgumentException("window must be at least 1");
        }
        long before = oldestRunning(c);
        List<Long> found = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT position FROM " + table(table) + " WHERE position > ? AND position <= ? "
                + "AND tx_id < pg_snapshot_xmin(pg_current_snapshot()) ORDER BY position")) {
            ps.setLong(1, after);
            ps.setLong(2, after + window);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found.add(rs.getLong(1));
                }
            }
        }
        if (found.isEmpty()) {
            // a gap as wide as the window or wider (a large rolled-back batch): the first settled row past it is the one the gap is waited out
            // against, so the gap's barrier is taken and, once settled, passed, instead of the window standing still on it for ever
            try (PreparedStatement ps = c.prepareStatement("SELECT min(position) FROM " + table(table) + " WHERE position > ? "
                    + "AND tx_id < pg_snapshot_xmin(pg_current_snapshot())")) {
                ps.setLong(1, after);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    long first = rs.getLong(1);
                    if (!rs.wasNull()) {
                        found.add(first);
                    }
                }
            }
        }
        long[] positions = found.stream().mapToLong(Long::longValue).toArray();
        Settled s = settle(c, after, positions, pending, before);
        return new Horizon(s.passed == 0 ? after : positions[s.passed - 1], s.pending);
    }

    /** The position of the gap being waited out, or null. */
    public synchronized Long waitingAt() {
        return pending == null ? null : pending.position();
    }

    /** Forgets the gap being waited out. */
    public synchronized void reset() {
        pending = null;
    }

    private record Settled(int passed, Pending pending) {
    }

    /**
     * The one rule, for every reader: how many of the settled {@code positions} (ascending, all above {@code after}) may be passed, and the gap
     * left. {@code before} is the xmin of a snapshot taken before the positions were read.
     */
    private static Settled settle(Connection c, long after, long[] positions, Pending pending, long before) throws SQLException {
        long expected = after + 1;
        boolean gapSeen = false;
        int passed = 0;
        for (long p : positions) {
            if (p != expected) {
                gapSeen = true;
                if (pending == null || pending.position() != expected) {
                    long seenBy = transactionId(c);
                    pending = new Pending(expected, seenBy, c.getAutoCommit() ? Long.valueOf(seenBy) : null);
                    break;
                }
                if (pending.barrier() == null) {
                    long own = transactionId(c);
                    if (c.getAutoCommit() || own != pending.seenBy()) {
                        pending = new Pending(pending.position(), pending.seenBy(), own);
                    }
                    break;
                }
                if (before < pending.barrier()) {
                    break;
                }
                pending = null;
                gapSeen = false;
            }
            passed++;
            expected = p + 1;
        }
        return new Settled(passed, gapSeen ? pending : null);
    }

    private static String table(String table) {
        if (table == null || !NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("not a table name: " + table);
        }
        return table;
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
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COALESCE(max(position), 0) FROM " + table(table))) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
