// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code edition_diffs} and {@code edition_diff_items}, written and read in the caller's transaction. References only (ruling 1): an item is
 * a section, an ordinal, a kind, a cause and two references (a fact key, a quad's ids, or a passage ordinal with its hash). Nothing here can
 * write text, a value or a label, and the schema has no column that could hold one.
 *
 * <p>A stored diff names the earlier Edition first; the schema refuses the other order and refuses any write about a shredded Edition
 * ({@code edition_diffs_check}, SQLSTATE 42501), which {@link #write} reports as {@link Written#SHREDDED}. Stateless.
 */
public final class DiffStore {

    /**
     * A stored diff's row. {@code stale}: finished, but a side's readings changed since ({@code diff_readings}, S16 review B4), so its
     * references may name other facts or statements; it is not used, and {@link #current} works the pair out again.
     */
    public record Row(UUID diffId, UUID volume, UUID cardA, UUID cardB, String algo, DiffState state, String diffSha256, boolean coarse,
            boolean ontologiesDiffer, boolean stale) {

        /** Finished and still true to both sides. */
        public boolean usable() {
            return (state == DiffState.DONE || state == DiffState.TOO_LARGE) && !stale;
        }
    }

    /** Both sides' readings, as {@code diff_readings} gives them, taken in the snapshot the diff was worked out from. */
    public record Readings(String a, String b) {
    }

    /** What a write did. */
    public enum Written {
        /** The items and the finished state are stored. */
        DONE,
        /** The diff was finished already (by another node or request): nothing written. */
        ALREADY,
        /** Its row is gone (a shred took it) or a card is shredded: nothing written. */
        SHREDDED
    }

    static final String SHREDDED_STATE = "42501";

    private DiffStore() {
    }

    /** The diff of (cardA, cardB) by {@code algo}, if one is stored. */
    public static Optional<Row> find(Connection c, UUID cardA, UUID cardB, String algo) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(SELECT + "WHERE card_a = ? AND card_b = ? AND algo = ?")) {
            ps.setObject(1, cardA);
            ps.setObject(2, cardB);
            ps.setString(3, algo);
            return one(ps);
        }
    }

    /** The diff by its id. */
    public static Optional<Row> byId(Connection c, UUID diffId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(SELECT + "WHERE diff_id = ?")) {
            ps.setObject(1, diffId);
            return one(ps);
        }
    }

    private static final String SELECT = "SELECT diff_id, volume_node_id, card_a, card_b, algo, state, diff_sha256, coarse, ontologies_differ, "
            + "state IN ('DONE', 'TOO_LARGE') AND (readings_a IS DISTINCT FROM diff_readings(card_a) OR readings_b IS DISTINCT FROM diff_readings(card_b)) "
            + "FROM edition_diffs ";

    private static Optional<Row> one(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return Optional.empty();
            }
            return Optional.of(new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                    rs.getString(5), DiffState.valueOf(rs.getString(6)), rs.getString(7), rs.getBoolean(8), rs.getBoolean(9), rs.getBoolean(10)));
        }
    }

    /**
     * The PENDING row of (cardA, cardB) under {@link SemanticDiff#ALGO}, made if there is none, with a {@code diff.compute} job when it is new
     * and {@code queue} asks for one (a request that writes the result in the same transaction needs none).
     * Returns the row as it is now (it may already be finished), or empty when the schema refuses because a card is shredded (the insert is
     * undone to a savepoint, so the caller's transaction goes on). The later Edition first is a caller's error and is thrown.
     */
    public static Optional<Row> pending(Connection c, UUID volume, UUID cardA, UUID cardB, boolean queue) throws SQLException {
        UUID made = null;
        java.sql.Savepoint sp = c.setSavepoint();
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_diffs (volume_node_id, card_a, card_b, algo) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (card_a, card_b, algo) DO NOTHING RETURNING diff_id")) {
            ps.setObject(1, volume);
            ps.setObject(2, cardA);
            ps.setObject(3, cardB);
            ps.setString(4, SemanticDiff.ALGO);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    made = rs.getObject(1, UUID.class);
                }
            }
        } catch (SQLException e) {
            c.rollback(sp);
            if (SHREDDED_STATE.equals(e.getSQLState())) {
                return Optional.empty();
            }
            throw e;
        }
        c.releaseSavepoint(sp);
        if (made != null && queue) {
            queue(c, made);
        }
        return find(c, cardA, cardB, SemanticDiff.ALGO);
    }

    /**
     * {@link #pending}, except that a stale finished row (a side's readings changed since) is deleted first, with its items, and the pair asked
     * for again: the row returned is never stale. Empty when a card is shredded.
     */
    public static Optional<Row> current(Connection c, UUID volume, UUID cardA, UUID cardB, boolean queue) throws SQLException {
        Optional<Row> row = pending(c, volume, cardA, cardB, queue);
        if (row.isPresent() && row.get().stale()) {
            forget(c, row.get().diffId());
            row = pending(c, volume, cardA, cardB, queue);
        }
        return row;
    }

    /** Deletes a finished diff and its items (a ripple run that named it keeps its run and loses the link, as after a shred). */
    static void forget(Connection c, UUID diffId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM edition_diffs WHERE diff_id = ? AND state IN ('DONE', 'TOO_LARGE')")) {
            ps.setObject(1, diffId);
            ps.executeUpdate();
        }
    }

    /** Both cards' readings now, in the caller's snapshot. */
    public static Readings readings(Connection c, UUID cardA, UUID cardB) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT diff_readings(?), diff_readings(?)")) {
            ps.setObject(1, cardA);
            ps.setObject(2, cardB);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new Readings(rs.getString(1), rs.getString(2));
            }
        }
    }

    /** A {@code diff.compute} job for the diff, keyed by its Volume so one document's diffs run in order. */
    static void queue(Connection c, UUID diffId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload) SELECT ?, volume_node_id::text, "
                + "jsonb_build_object('diffId', diff_id::text) FROM edition_diffs WHERE diff_id = ?")) {
            ps.setString(1, DiffVocabulary.WORK);
            ps.setObject(2, diffId);
            ps.executeUpdate();
        }
    }

    /**
     * Writes a finished result into the diff's row, which is locked first: its items and its DONE state, or TOO_LARGE with nothing, and the
     * readings it was worked out from (taken in the same snapshot as the sides). Writes
     * nothing when the row is finished already or gone; reports SHREDDED when the schema refuses because a card is shredded (the caller rolls
     * back).
     */
    public static Written write(Connection c, UUID diffId, DiffResult r, Readings readings) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT state FROM edition_diffs WHERE diff_id = ? FOR UPDATE")) {
            ps.setObject(1, diffId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Written.SHREDDED;
                }
                String s = rs.getString(1);
                if (s.equals("DONE") || s.equals("TOO_LARGE")) {
                    return Written.ALREADY;
                }
            }
        }
        try {
            if (r.state() == DiffState.DONE) {
                insertItems(c, diffId, r.items());
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE edition_diffs SET state = ?, diff_sha256 = ?, counts = ?::jsonb, coarse = ?, "
                    + "ontologies_differ = ?, readings_a = ?, readings_b = ?, computed_at = now() WHERE diff_id = ?")) {
                ps.setString(1, r.state().name());
                ps.setString(2, r.diffSha256());
                if (r.counts() == null) {
                    ps.setNull(3, Types.VARCHAR);
                } else {
                    ps.setString(3, r.counts().toJson());
                }
                ps.setBoolean(4, r.coarse());
                ps.setBoolean(5, r.ontologiesDiffer());
                ps.setString(6, readings.a());
                ps.setString(7, readings.b());
                ps.setObject(8, diffId);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            if (SHREDDED_STATE.equals(e.getSQLState())) {
                return Written.SHREDDED;
            }
            throw e;
        }
        return Written.DONE;
    }

    /** Marks a diff FAILED (its job gave up); a later request or job may still finish it. */
    public static void failed(Connection c, UUID diffId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE edition_diffs SET state = 'FAILED', computed_at = now() WHERE diff_id = ? AND state = 'PENDING'")) {
            ps.setObject(1, diffId);
            ps.executeUpdate();
        }
    }

    /** Asks again for a FAILED diff: PENDING once more, with a new job. */
    public static void retry(Connection c, UUID diffId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE edition_diffs SET state = 'PENDING', computed_at = NULL WHERE diff_id = ? AND state = 'FAILED'")) {
            ps.setObject(1, diffId);
            if (ps.executeUpdate() == 1) {
                queue(c, diffId);
            }
        }
    }

    private static void insertItems(Connection c, UUID diffId, List<DiffItem> items) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_diff_items (diff_id, section, ordinal, kind, cause, under, a_tier, a_ordinal, "
                + "a_sha256, a_quad, b_tier, b_ordinal, b_sha256, b_quad) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            int batch = 0;
            for (DiffItem i : items) {
                ps.setObject(1, diffId);
                ps.setString(2, i.section().name());
                ps.setInt(3, i.ordinal());
                ps.setString(4, i.kind().name());
                ps.setString(5, i.cause().name());
                if (i.under() == null) {
                    ps.setNull(6, Types.INTEGER);
                } else {
                    ps.setInt(6, i.under());
                }
                bindRef(c, ps, 7, i.a());
                bindRef(c, ps, 11, i.b());
                ps.addBatch();
                if (++batch == 1000) {
                    ps.executeBatch();
                    batch = 0;
                }
            }
            if (batch > 0) {
                ps.executeBatch();
            }
        }
    }

    /** One side's four columns from a reference: (tier, ordinal, sha256, quad), the columns its section does not use null. */
    private static void bindRef(Connection c, PreparedStatement ps, int at, Ref r) throws SQLException {
        ps.setNull(at, Types.SMALLINT);
        ps.setNull(at + 1, Types.INTEGER);
        ps.setNull(at + 2, Types.VARCHAR);
        ps.setNull(at + 3, Types.ARRAY);
        switch (r) {
            case null -> {
            }
            case Ref.Fact f -> {
                ps.setShort(at, (short) f.tier());
                ps.setInt(at + 1, f.ordinal());
            }
            case Ref.Passage p -> {
                ps.setInt(at + 1, p.ordinal());
                ps.setString(at + 2, p.chunkSha256());
            }
            case Ref.Quad q -> ps.setArray(at + 3, c.createArrayOf("int8", new Long[] {q.graph(), q.subject(), q.predicate(), q.object()}));
        }
    }

    /** A diff's items in the order shown: numbers, triples, text, each by ordinal. */
    public static List<DiffItem> items(Connection c, UUID diffId) throws SQLException {
        List<DiffItem> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT section, ordinal, kind, cause, under, a_tier, a_ordinal, a_sha256, a_quad, b_tier, b_ordinal, "
                + "b_sha256, b_quad FROM edition_diff_items WHERE diff_id = ? ORDER BY array_position(ARRAY['NUMBERS','TRIPLES','TEXT'], section), ordinal")) {
            ps.setObject(1, diffId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Section s = Section.valueOf(rs.getString(1));
                    Integer under = (Integer) rs.getObject(5);
                    out.add(new DiffItem(s, rs.getInt(2), ItemKind.valueOf(rs.getString(3)), Cause.valueOf(rs.getString(4)), ref(rs, s, 6),
                            ref(rs, s, 10), under));
                }
            }
        }
        return out;
    }

    private static Ref ref(ResultSet rs, Section s, int at) throws SQLException {
        return switch (s) {
            case NUMBERS -> rs.getObject(at) == null ? null : new Ref.Fact(rs.getShort(at), rs.getInt(at + 1));
            case TEXT -> rs.getObject(at + 1) == null ? null : new Ref.Passage(rs.getInt(at + 1), rs.getString(at + 2));
            case TRIPLES -> {
                Array a = rs.getArray(at + 3);
                if (a == null) {
                    yield null;
                }
                Long[] q = (Long[]) a.getArray();
                yield new Ref.Quad(q[0], q[1], q[2], q[3]);
            }
        };
    }
}
