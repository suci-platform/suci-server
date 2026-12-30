// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import com.ash.suci.core.CallNumber;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.sql.DataSource;

/**
 * Facts as data (Sprint 10): the serving copy of what the tiers read as quantities. A projection: Tiers 1 and 2 replace their own rows when
 * they run again, Tier 3 appends a generation. Readers reach a row only through its Edition, by the one publication rule
 * ({@link ReaderSql#published}) and, for an as-of read, only rows recorded by then; a count never includes a row the reader cannot see,
 * because the rows it does not see are never selected.
 */
public final class PgFacts {

    /** One fact as stored ({@code recordedAt} is the database's, set when the row is written). */
    public record Row(int tier, int ordinal, String kind, String subjectIri, String conceptIri, String op, BigDecimal value, BigDecimal valueHi,
            String valueText, LocalDate valueDate, String unitUcum, String currency, LocalDate asOf, String asOfBasis, String spanRef,
            String tableRef, String extractor, Double confidence, Instant recordedAt) {
    }

    /** A fact a reader may see, with its Edition. */
    public record Found(UUID cardId, String editionDn, CallNumber volume, Row row) {
    }

    /**
     * A search. {@code allowed} and {@code denied}: the reader's subtrees (already met with {@code under}); the other fields narrow it.
     * {@code after}: the last row of the page before ({@code cardId}, {@code tier}, {@code ordinal}), or null. {@code shelf} (Sprint 13):
     * when set, only facts of the Shelf's member Editions this reader sees, given as the catalogue's membership SQL ({@code MembershipSql.cards},
     * rows with a {@code card_id}; built by Sūci, never from request text); {@link #NO_MEMBERS} when the Shelf can have none for this reader.
     */
    public record Query(List<CallNumber> allowed, List<CallNumber> denied, String concept, String currency, String kind, BigDecimal min,
            BigDecimal max, Instant validAt, Instant knownAt, Object[] after, int limit, String shelf) {

        /** A search that names no Shelf. */
        public Query(List<CallNumber> allowed, List<CallNumber> denied, String concept, String currency, String kind, BigDecimal min, BigDecimal max,
                Instant validAt, Instant knownAt, Object[] after, int limit) {
            this(allowed, denied, concept, currency, kind, min, max, validAt, knownAt, after, limit, null);
        }
    }

    /** The {@code shelf} of a {@link Query} whose Shelf has no member this reader can see: no rows. */
    public static final String NO_MEMBERS = "SELECT NULL::uuid AS card_id WHERE FALSE";

    /** A Markdown table Tier 1 found: its number in the Edition (from 1), its heading, its header and its rows. */
    public record Table(int n, String label, String valueJson, String spanRef) {
    }

    private final DataSource ds;

    public PgFacts(DataSource ds) {
        this.ds = ds;
    }

    /** Replaces what a tier read as facts for an Edition (in the caller's transaction): running the tier again gives exactly its new rows. */
    public static void write(Connection c, UUID card, int tier, List<Row> rows) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM facts WHERE card_id = ? AND tier = ?")) {
            ps.setObject(1, card);
            ps.setShort(2, (short) tier);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO facts (card_id, tier, ordinal, kind, subject_iri, concept_iri, op, value, value_hi, "
                + "value_text, value_date, unit_ucum, currency, as_of, as_of_basis, span_ref, table_ref, extractor, confidence) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            for (Row r : rows) {
                int i = 1;
                ps.setObject(i++, card);
                ps.setShort(i++, (short) tier);
                ps.setInt(i++, r.ordinal());
                ps.setString(i++, r.kind());
                ps.setString(i++, r.subjectIri());
                ps.setString(i++, r.conceptIri());
                ps.setString(i++, r.op());
                ps.setBigDecimal(i++, r.value());
                ps.setBigDecimal(i++, r.valueHi());
                ps.setString(i++, r.valueText());
                ps.setObject(i++, r.valueDate(), Types.DATE);
                ps.setString(i++, r.unitUcum());
                ps.setString(i++, r.currency());
                ps.setObject(i++, r.asOf(), Types.DATE);
                ps.setString(i++, r.asOfBasis());
                ps.setString(i++, r.spanRef());
                ps.setString(i++, r.tableRef());
                ps.setString(i++, r.extractor());
                if (r.confidence() == null) {
                    ps.setNull(i, Types.REAL);
                } else {
                    ps.setFloat(i, r.confidence().floatValue());
                }
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static final String COLUMNS = "f.tier, f.ordinal, f.kind, f.subject_iri, f.concept_iri, f.op, f.value, f.value_hi, f.value_text, f.value_date, "
            + "f.unit_ucum, f.currency, f.as_of, f.as_of_basis, f.span_ref, f.table_ref, f.extractor, f.confidence, f.recorded_at";

    private static Row row(ResultSet rs, int at) throws SQLException {
        int i = at;
        int tier = rs.getInt(i++), ordinal = rs.getInt(i++);
        String kind = rs.getString(i++), subject = rs.getString(i++), concept = rs.getString(i++), op = rs.getString(i++);
        BigDecimal value = rs.getBigDecimal(i++), hi = rs.getBigDecimal(i++);
        String text = rs.getString(i++);
        LocalDate date = rs.getObject(i++, LocalDate.class);
        String unit = rs.getString(i++), currency = rs.getString(i++);
        LocalDate asOf = rs.getObject(i++, LocalDate.class);
        String basis = rs.getString(i++), span = rs.getString(i++), table = rs.getString(i++), extractor = rs.getString(i++);
        float conf = rs.getFloat(i++);
        Double confidence = rs.wasNull() ? null : (double) conf;
        Instant recorded = rs.getTimestamp(i).toInstant();
        return new Row(tier, ordinal, kind, subject, concept, op, value, hi, text, date, unit, currency, asOf, basis, span, table, extractor,
                confidence, recorded);
    }

    /** Every fact row of an Edition, in key order (the lake copy; never a reader's answer). */
    public List<Row> of(UUID card) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS + " FROM facts f WHERE f.card_id = ? "
                + "ORDER BY f.tier, f.ordinal")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                List<Row> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(row(rs, 1));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the facts could not be read: " + e.getMessage(), e);
        }
    }

    /** Whether an Edition has any fact or table to copy to the lake (decided as it is published, so it must be one index probe each). */
    public boolean anyFactOrTable(UUID card) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM facts WHERE card_id = ?) "
                + "OR EXISTS (SELECT 1 FROM extractions WHERE card_id = ? AND tier = 1 AND kind = 'TABLE')")) {
            ps.setObject(1, card);
            ps.setObject(2, card);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the facts could not be read: " + e.getMessage(), e);
        }
    }

    /**
     * The facts a reader may see: under their subtrees, of the Edition the reader sees of each document at {@code validAt} as known at
     * {@code knownAt}, and recorded by {@code knownAt}; then narrowed by concept, currency, kind and value. {@code min} and {@code max} bound
     * the value; a range ({@code between}) matches when it meets them. At most {@code limit} rows, in key order.
     */
    public List<Found> query(Query q) {
        if (q.allowed().isEmpty()) {
            return List.of();
        }
        // a Shelf's facts are read from its members' side: the membership query starts from the reader's own ranges and each member card
        // reaches its facts by key, so a hidden member is never read; the membership holds the publication rule (or a pin the reader may read)
        String from = q.shelf() == null ? "facts f" : "(SELECT DISTINCT sm.card_id FROM (" + q.shelf() + ") sm) shelf_c JOIN facts f ON f.card_id = shelf_c.card_id";
        StringBuilder sql = new StringBuilder("SELECT f.card_id, cc.edition_dn, n.call_number, " + COLUMNS + " FROM " + from + " "
                + "JOIN catalog_cards cc ON cc.card_id = f.card_id JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE (");
        sql.append(q.allowed().stream().map(a -> "n.ltree_path <@ ?::ltree").collect(Collectors.joining(" OR "))).append(")");
        if (!q.denied().isEmpty()) {
            sql.append(" AND NOT (").append(q.denied().stream().map(a -> "n.ltree_path <@ ?::ltree").collect(Collectors.joining(" OR "))).append(")");
        }
        if (q.shelf() == null) {
            // S14 §5: the Edition the reader saw then, still readable now (at now the same as the rule of now)
            sql.append(" AND ").append(ReaderSql.publishedAsOf("f", q.validAt(), q.knownAt()));
        }
        sql.append(" AND f.recorded_at <= ").append(ReaderSql.ts(q.knownAt()));
        List<Object> args = new ArrayList<>();
        q.allowed().forEach(a -> args.add(a.ltree()));
        q.denied().forEach(d -> args.add(d.ltree()));
        if (q.concept() != null) {
            sql.append(" AND f.concept_iri = ?");
            args.add(q.concept());
        }
        if (q.currency() != null) {
            sql.append(" AND f.currency = ?");
            args.add(q.currency());
        }
        if (q.kind() != null) {
            sql.append(" AND f.kind = ?");
            args.add(q.kind());
        }
        if (q.min() != null) {
            sql.append(" AND COALESCE(f.value_hi, f.value) >= ?");
            args.add(q.min());
        }
        if (q.max() != null) {
            sql.append(" AND f.value <= ?");
            args.add(q.max());
        }
        if (q.after() != null) {
            sql.append(" AND (f.card_id, f.tier, f.ordinal) > (?, ?, ?)");
            args.add(q.after()[0]);
            args.add(((Number) q.after()[1]).shortValue());
            args.add(q.after()[2]);
        }
        sql.append(" ORDER BY f.card_id, f.tier, f.ordinal LIMIT ").append(Math.max(1, q.limit()));
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                List<Found> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(new Found(rs.getObject(1, UUID.class), rs.getString(2), CallNumber.parse(rs.getString(3)), row(rs, 4)));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the facts could not be read: " + e.getMessage(), e);
        }
    }

    /** The Markdown tables Tier 1 found in an Edition, numbered from 1 in the order they appear. */
    public List<Table> tables(UUID card) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT label, value::text, span_ref FROM extractions "
                + "WHERE card_id = ? AND tier = 1 AND kind = 'TABLE' ORDER BY ordinal")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                List<Table> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(new Table(out.size() + 1, rs.getString(1), rs.getString(2), rs.getString(3)));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the tables could not be read: " + e.getMessage(), e);
        }
    }
}
