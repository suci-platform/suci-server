// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.keys.MasterKey;
import com.ash.suci.diff.DiffReader;
import com.ash.suci.diff.ItemKind;
import com.ash.suci.diff.Ref;
import com.ash.suci.diff.Section;
import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import javax.sql.DataSource;

/**
 * Tasks as their readers see them (S16 §3, ruling 5): who sees a task is worked out at read time from the reader's scope now, nothing about it
 * is stored. A task is shown only to someone who reads its document now and
 * <ul>
 * <li>for a quote or a citation: is its owner, a member of its owning group, or holds task.work and content.curate at its document;</li>
 * <li>for a pin (no assignee, read through {@code shelf_id}): is one of the Shelf's editors (content.curate at a homed Shelf's home, a Study
 * Table's owner, or a current EDIT share, directly or through a group).</li>
 * </ul>
 * Anyone else, and every agent, gets the 404 of a missing task. One SQL condition decides this for a list and for one task alike. Closing
 * needs task.work at the document, takes one sentence of note, sealed, and is audited as {@code task.close}. Keeps no state of its own.
 */
public final class Tasks {

    /** Tasks in one list, at most. */
    public static final int MOST = 100;
    /** A closing note's length, at most. */
    public static final int NOTE_MOST = 500;

    /** A document affected by an Edition, for the Edition's page ("Affected documents you can read"). */
    public record Affected(UUID document, String callNumber, TaskKind kind) {
    }

    private final DataSource ds;
    private final String node;
    private final TaskNotes notes;

    /**
     * @param node    this server's node name, for audit lines
     * @param masters a key ring's master key by (provider, master_ref): seals and opens closing notes
     */
    public Tasks(DataSource ds, String node, BiFunction<String, String, MasterKey> masters) {
        this.ds = ds;
        this.node = node;
        this.notes = new TaskNotes(masters);
    }

    /** The reader's tasks in this state, newest first, at most {@code limit} (1 to {@link #MOST}). */
    public List<TaskView> list(Reader r, TaskState state, int limit) {
        if (r.agent()) {
            return List.of();
        }
        int n = Math.max(1, Math.min(MOST, limit));
        try (Connection c = ds.getConnection()) {
            List<TaskView> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(SELECT + " WHERE t.state = ? AND " + visible(r) + " ORDER BY t.created_at DESC, t.task_id LIMIT ?")) {
                ps.setString(1, state.name());
                int next = bind(c, ps, 2, r);
                ps.setInt(next, n);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Row> rows = new ArrayList<>();
                    while (rs.next()) {
                        rows.add(row(rs));
                    }
                    for (Row row : rows) {
                        out.add(view(c, r, row));
                    }
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("The tasks could not be read.", e);
        }
    }

    /** One task, if the reader may see it now; otherwise the 404 of a missing task. */
    public TaskView get(Reader r, UUID task) {
        if (r.agent()) {
            throw RippleException.noTask();
        }
        try (Connection c = ds.getConnection()) {
            Row row = find(c, r, task, false);
            if (row == null) {
                throw RippleException.noTask();
            }
            return view(c, r, row);
        } catch (SQLException e) {
            throw new IllegalStateException("The task could not be read.", e);
        }
    }

    /**
     * Closes an open task as DONE or DISMISSED with one sentence of note, sealed. A task the reader may not see is the 404 of a missing task; one
     * they see without task.work at its document is refused; a closed one is not closed again. Audited as {@code task.close}.
     */
    public TaskView close(Reader r, UUID task, TaskState to, String note) {
        if (to != TaskState.DONE && to != TaskState.DISMISSED) {
            throw new RippleException(RippleException.Kind.INVALID, "A task is closed as DONE or DISMISSED.");
        }
        String text = note == null ? "" : note.strip();
        if (text.isEmpty() || text.length() > NOTE_MOST || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
            throw new RippleException(RippleException.Kind.INVALID, "A closing note is one sentence of at most " + NOTE_MOST + " characters.");
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                Row row = r.agent() ? null : find(c, r, task, true);
                if (row == null) {
                    throw RippleException.noTask();
                }
                if (!mayClose(r, row.kind(), row.callNumber())) {
                    throw new RippleException(RippleException.Kind.FORBIDDEN, "Closing a task needs task.work at its document.");
                }
                if (row.state() != TaskState.OPEN) {
                    throw new RippleException(RippleException.Kind.INVALID, "This task is already closed.");
                }
                TaskNotes.Sealed sealed = notes.seal(c, task, text);
                try (PreparedStatement ps = c.prepareStatement("UPDATE tasks SET state = ?, closed_by = ?, closed_at = now(), closed_why = 'PERSON', note_enc = ?, "
                        + "key_enc = ? WHERE task_id = ? AND state = 'OPEN'")) {
                    ps.setString(1, to.name());
                    ps.setString(2, r.principal());
                    ps.setBytes(3, sealed.note());
                    ps.setBytes(4, sealed.key());
                    ps.setObject(5, task);
                    ps.executeUpdate();
                }
                RippleAudit.line(c, node, r.principal(), RippleVocabulary.AUDIT_TASK_CLOSE, task.toString(), "ALLOWED", "{\"state\":\"" + to.name() + "\"}");
                c.commit();
            } catch (RippleException e) {
                c.rollback();
                RippleAudit.line(c, node, r.principal(), RippleVocabulary.AUDIT_TASK_CLOSE, task.toString(), "DENIED", null);
                c.commit();
                throw e;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
            Row closed = find(c, r, task, false);
            if (closed == null) {
                throw RippleException.noTask();
            }
            return view(c, r, closed);
        } catch (SQLException e) {
            throw new IllegalStateException("The task could not be closed.", e);
        }
    }

    /**
     * The documents an Edition's ripple gave a task about, among those the reader reads now: the ordinary read of tasks cut to the reader's
     * scope, with no total and no hint of the rest. Pins are not documents and are left out. An Edition the reader may not read now is the 404
     * of a missing one.
     */
    public List<Affected> affected(Reader r, UUID sourceCard) {
        try (Connection c = ds.getConnection()) {
            CallNumber source = null;
            boolean open = false;
            try (PreparedStatement ps = c.prepareStatement("SELECT n.call_number, " + RippleSql.openNow("cc.card_id") + " FROM catalog_cards cc "
                    + "JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE cc.card_id = ?")) {
                ps.setObject(1, sourceCard);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        source = CallNumber.parse(rs.getString(1));
                        open = rs.getBoolean(2);
                    }
                }
            }
            if (source == null || !open || !r.read().covers(source)) {
                throw RippleException.noEdition();
            }
            List<Affected> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT t.node_id, n.call_number, t.kind FROM tasks t JOIN library_nodes n ON n.node_id = t.node_id "
                    + "WHERE t.source_card = ? AND t.kind <> 'ripple.pin' AND t.shredded_at IS NULL AND " + r.read().sql("n.ltree_path") + " ORDER BY t.node_id, t.kind")) {
                ps.setObject(1, sourceCard);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Affected(rs.getObject(1, UUID.class), rs.getString(2), TaskKind.of(rs.getString(3))));
                    }
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("The affected documents could not be read.", e);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------ reading

    // ripple tasks only: the S17 kinds (review.step, disposition.review, ...) share the table and are read by their own lanes
    private static final String SELECT = "SELECT t.task_id, t.kind, t.node_id, n.call_number, t.shelf_id, t.state, t.created_at, t.replaced_at, t.closed_at, "
            + "t.closed_why, t.note_enc, t.key_enc, t.source_volume, sn.call_number, t.source_card, sc.version_num, r.previous_card_id, pc.version_num, "
            + "t.shredded_at IS NOT NULL, t.detail IS NOT NULL FROM tasks t JOIN library_nodes n ON n.node_id = t.node_id AND t.kind LIKE 'ripple.%' "
            + "LEFT JOIN library_nodes sn ON sn.node_id = t.source_volume LEFT JOIN catalog_cards sc ON sc.card_id = t.source_card "
            + "LEFT JOIN ripple_runs r ON r.run_id = t.source_run LEFT JOIN catalog_cards pc ON pc.card_id = r.previous_card_id";

    private record Row(UUID task, TaskKind kind, UUID node, CallNumber callNumber, UUID shelf, TaskState state, Instant created, Instant replaced,
            Instant closed, String closedWhy, byte[] noteEnc, byte[] keyEnc, UUID sourceVolume, String sourceCallNumber, UUID sourceCard,
            Integer edition, UUID previousCard, Integer previousEdition, boolean shredded, boolean hasDetail) {
    }

    /**
     * Who may see a task now, as SQL over {@code t} (tasks) and {@code n} (its document's node); its parameters are bound by {@link #bind}. The
     * scopes' SQL is built from Call Numbers only.
     */
    private static String visible(Reader r) {
        // the reader also reads the source Volume, and its Edition is open now (review B1): a task never tells anyone of a change they may not read
        return "(" + r.read().sql("n.ltree_path") + " AND sn.ltree_path IS NOT NULL AND " + r.read().sql("sn.ltree_path") + " AND "
                + RippleSql.openNow("t.source_card") + " AND ((t.kind <> 'ripple.pin' AND (t.assignee_principal = ? OR t.assignee_group = ANY (?::text[]) OR ("
                + r.taskWork().sql("n.ltree_path") + " AND " + r.curate().sql("n.ltree_path") + "))) "
                + "OR (t.kind = 'ripple.pin' AND EXISTS (SELECT 1 FROM shelves s LEFT JOIN library_nodes h ON h.node_id = s.home_node_id WHERE s.shelf_id = t.shelf_id AND ("
                + "(s.kind = 'SHELF' AND h.ltree_path IS NOT NULL AND " + r.curate().sql("h.ltree_path") + ") OR (s.kind = 'STUDY_TABLE' AND s.owner = ?) "
                + "OR EXISTS (SELECT 1 FROM shelf_shares sh WHERE sh.shelf_id = s.shelf_id AND sh.role = 'EDIT' AND sh.tx_to IS NULL AND sh.valid_from <= now() "
                + "AND (sh.valid_to IS NULL OR sh.valid_to > now()) AND (sh.principal_id = ? OR sh.principal_id = ANY (?::text[]))))))))";
    }

    /** Binds {@link #visible}'s parameters from {@code at}; the next free index. */
    private static int bind(Connection c, PreparedStatement ps, int at, Reader r) throws SQLException {
        Array groups = RippleSql.texts(c, r.groups());
        ps.setString(at, r.principal());
        ps.setArray(at + 1, groups);
        ps.setString(at + 2, r.principal());
        ps.setString(at + 3, r.principal());
        ps.setArray(at + 4, groups);
        return at + 5;
    }

    private static Row find(Connection c, Reader r, UUID task, boolean lock) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(SELECT + " WHERE t.task_id = ? AND " + visible(r) + (lock ? " FOR UPDATE OF t" : ""))) {
            ps.setObject(1, task);
            bind(c, ps, 2, r);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? row(rs) : null;
            }
        }
    }

    private static Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getObject(1, UUID.class), TaskKind.of(rs.getString(2)), rs.getObject(3, UUID.class), CallNumber.parse(rs.getString(4)),
                rs.getObject(5, UUID.class), TaskState.valueOf(rs.getString(6)), instant(rs.getTimestamp(7)), instant(rs.getTimestamp(8)),
                instant(rs.getTimestamp(9)), rs.getString(10), rs.getBytes(11), rs.getBytes(12), rs.getObject(13, UUID.class), rs.getString(14),
                rs.getObject(15, UUID.class), (Integer) rs.getObject(16), rs.getObject(17, UUID.class), (Integer) rs.getObject(18), rs.getBoolean(19),
                rs.getBoolean(20));
    }

    private TaskView view(Connection c, Reader r, Row row) throws SQLException {
        String note = null;
        if (row.noteEnc() != null) {
            try {
                note = notes.open(c, row.task(), row.noteEnc(), row.keyEnc());
            } catch (RuntimeException unopened) {
                note = null;                                      // a ring gone or a key refused: the task is still shown, without its note
            }
        }
        TaskView.Source source = null;
        if (row.sourceCard() != null && row.sourceCallNumber() != null && r.read().covers(CallNumber.parse(row.sourceCallNumber()))
                && RippleSql.open(c, row.sourceCard())) {
            // each side only for an Edition the diff would show this reader (S16 §3 and diff review B3): readable now and, if not the current
            // one, shown for a stretch at either end of which the reader's card reached the source
            CallNumber src = CallNumber.parse(row.sourceCallNumber());
            boolean old = row.previousCard() != null && RippleSql.open(c, row.previousCard())
                    && DiffReader.shownTo(c, r.then(), src, row.sourceVolume(), row.previousCard());
            boolean now = DiffReader.shownTo(c, r.then(), src, row.sourceVolume(), row.sourceCard());
            List<TaskView.Change> changes = row.hasDetail() ? changes(c, row.task(), old, now) : List.of();
            source = new TaskView.Source(row.sourceVolume(), row.sourceCallNumber(), row.sourceCard(), row.edition(), old ? row.previousEdition() : null, changes);
        }
        List<TaskDetail.FactKey> facts = new ArrayList<>();
        List<Ref.Quad> quads = new ArrayList<>();
        if (row.hasDetail()) {
            try (PreparedStatement ps = c.prepareStatement("SELECT (f ->> 'card')::uuid, (f ->> 'tier')::int, (f ->> 'ordinal')::int FROM tasks t "
                    + "CROSS JOIN LATERAL jsonb_array_elements(t.detail -> 'facts') f WHERE t.task_id = ?")) {
                ps.setObject(1, row.task());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        facts.add(new TaskDetail.FactKey(rs.getObject(1, UUID.class), rs.getInt(2), rs.getInt(3)));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT (q ->> 0)::bigint, (q ->> 1)::bigint, (q ->> 2)::bigint, (q ->> 3)::bigint FROM tasks t "
                    + "CROSS JOIN LATERAL jsonb_array_elements(t.detail -> 'quads') q WHERE t.task_id = ?")) {
                ps.setObject(1, row.task());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        quads.add(new Ref.Quad(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)));
                    }
                }
            }
        }
        return new TaskView(row.task(), row.kind(), row.node(), row.callNumber().toString(), row.shelf(), row.state(), row.created(), row.replaced(),
                row.closed(), note, row.shredded(), source, facts, quads, sentence(row), row.state() == TaskState.OPEN && mayClose(r, row.kind(), row.callNumber()));
    }

    /** The diff items behind a task, each side's value or quad given only for an Edition the diff would show the reader ({@code old}, {@code now}). */
    private static List<TaskView.Change> changes(Connection c, UUID task, boolean old, boolean now) throws SQLException {
        List<TaskView.Change> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT d.section, d.ordinal, d.kind, d.a_quad, d.b_quad, "
                + "fa.op, fa.value, fa.value_hi, fa.value_date, fa.unit_ucum, fa.currency, fa.as_of, "
                + "fb.op, fb.value, fb.value_hi, fb.value_date, fb.unit_ucum, fb.currency, fb.as_of "
                + "FROM tasks t JOIN ripple_runs r ON r.run_id = t.source_run CROSS JOIN LATERAL jsonb_array_elements(t.detail -> 'items') i "
                + "JOIN edition_diff_items d ON d.diff_id = (t.detail ->> 'diff')::uuid AND d.section = i ->> 'section' AND d.ordinal = (i ->> 'ordinal')::int "
                + "LEFT JOIN facts fa ON d.section = 'NUMBERS' AND fa.card_id = r.previous_card_id AND fa.tier = d.a_tier AND fa.ordinal = d.a_ordinal "
                + "LEFT JOIN facts fb ON d.section = 'NUMBERS' AND fb.card_id = r.card_id AND fb.tier = d.b_tier AND fb.ordinal = d.b_ordinal "
                + "WHERE t.task_id = ?")) {
            ps.setObject(1, task);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Section section = Section.valueOf(rs.getString(1));
                    TaskView.Value a = old && section == Section.NUMBERS ? value(rs, 6) : null;
                    TaskView.Value b = now && section == Section.NUMBERS ? value(rs, 13) : null;
                    Ref.Quad qa = old && section == Section.TRIPLES ? quad(rs.getArray(4)) : null;
                    Ref.Quad qb = now && section == Section.TRIPLES ? quad(rs.getArray(5)) : null;
                    out.add(new TaskView.Change(section, rs.getInt(2), ItemKind.valueOf(rs.getString(3)), a, b, qa, qb));
                }
            }
        }
        out.sort(Comparator.comparing(TaskView.Change::section).thenComparingInt(TaskView.Change::ordinal));
        return out;
    }

    private static TaskView.Value value(ResultSet rs, int at) throws SQLException {
        String op = rs.getString(at);
        if (op == null) {
            return null;
        }
        return new TaskView.Value(op, (BigDecimal) rs.getObject(at + 1), (BigDecimal) rs.getObject(at + 2), date(rs.getDate(at + 3)), rs.getString(at + 4),
                rs.getString(at + 5), date(rs.getDate(at + 6)));
    }

    private static Ref.Quad quad(Array a) throws SQLException {
        if (a == null) {
            return null;
        }
        Object[] q = (Object[]) a.getArray();
        return new Ref.Quad(((Number) q[0]).longValue(), ((Number) q[1]).longValue(), ((Number) q[2]).longValue(), ((Number) q[3]).longValue());
    }

    /**
     * Whether a reader who sees the task may close it (ruling 2 of the review): task.work at its document, or, for a pin, being one of its Shelf's
     * editors, which seeing a pin task already means. An agent closes nothing.
     */
    private static boolean mayClose(Reader r, TaskKind kind, CallNumber document) {
        return !r.agent() && (kind == TaskKind.PIN || r.taskWork().covers(document));
    }

    private static String sentence(Row row) {
        if (row.shredded()) {
            return "This task was closed because a document it referred to was shredded.";
        }
        return switch (row.kind()) {
            case QUOTE -> "A figure this document quotes has changed in its source.";
            case CITATION -> "A document this one cites has changed.";
            case PIN -> "A pinned Edition has been followed by a newer one.";
        };
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static LocalDate date(Date d) {
        return d == null ? null : d.toLocalDate();
    }
}
