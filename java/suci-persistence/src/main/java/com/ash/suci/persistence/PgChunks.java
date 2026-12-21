// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * An Edition's passages ({@code catalog_chunks}, Sprint 11): every Edition's, whatever its state. This is not a door for readers: what a
 * reader may search is decided by the Edition's publication, never by a passage being here.
 */
public final class PgChunks {

    /** One passage as stored: its text in {@code content}, or sealed under the Edition's key in {@code sealed}, never both. */
    public record Row(int ordinal, String kind, String lang, String heading, String spanRef, int words, String sha256, String chunkerVersion,
            String content, byte[] sealed, List<String> terms) {

        /** A passage no word finds. */
        public Row(int ordinal, String kind, String lang, String heading, String spanRef, int words, String sha256, String chunkerVersion, String content,
                byte[] sealed) {
            this(ordinal, kind, lang, heading, spanRef, words, sha256, chunkerVersion, content, sealed, List.of());
        }
    }

    private PgChunks() {
    }

    /**
     * Makes an Edition's passages exactly these, in the caller's transaction, and records the {@code version} they were made with. Where search
     * is turned off, it leaves none. Passages that are the same already stay, with their vectors: rewriting them would delete both. Returns
     * whether it changed anything.
     */
    public static boolean write(Connection c, UUID card, List<Row> rows, String version) throws SQLException {
        if (!yes(c, "SELECT chunks_may_be_written(?)", card)) {
            erase(c, card);
            return false;
        }
        // the document's lock, before any passage is touched: writers of one Edition take turns, and in the order a refresh locks
        run(c, "INSERT INTO chunk_index_documents AS d (volume_node_id) SELECT volume_node_id FROM catalog_cards WHERE card_id = ? "
                + "ON CONFLICT (volume_node_id) DO UPDATE SET next_at = d.next_at", card);
        boolean same = same(c, card, rows);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO chunk_state AS s (card_id, version, passages) VALUES (?, ?, ?) ON CONFLICT (card_id) DO UPDATE "
                + "SET version = EXCLUDED.version, passages = EXCLUDED.passages, indexed_at = now(), vectors_of = CASE WHEN ? THEN s.vectors_of END")) {
            ps.setObject(1, card);
            ps.setString(2, version);
            ps.setInt(3, rows.size());
            ps.setBoolean(4, same);
            ps.executeUpdate();
        }
        if (same) {
            return false;
        }
        run(c, "DELETE FROM catalog_chunks WHERE card_id = ?", card);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, "
                + "chunker_version, content, content_enc, lex, lex_length) SELECT card_id, card_no, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::tsvector, ? FROM catalog_cards WHERE card_id = ?")) {
            int n = 0;
            for (Row r : rows) {
                ps.setInt(1, r.ordinal());
                ps.setString(2, r.kind());
                ps.setString(3, r.lang());
                ps.setString(4, stored(r.heading()));
                ps.setString(5, r.spanRef());
                ps.setInt(6, r.words());
                ps.setString(7, r.sha256());
                ps.setString(8, r.chunkerVersion());
                ps.setString(9, stored(r.content()));
                ps.setBytes(10, r.sealed());
                ps.setString(11, vector(r.terms()));
                ps.setInt(12, r.terms().size());
                ps.setObject(13, card);
                ps.addBatch();
                if (++n % 500 == 0) {
                    ps.executeBatch();
                }
            }
            ps.executeBatch();
        }
        // the step runs before publish, when this adds nothing; run again on a shown Edition, it puts the new passages where readers search
        try (PreparedStatement ps = c.prepareStatement("SELECT chunk_index_refresh(volume_node_id) FROM catalog_cards WHERE card_id = ?")) {
            ps.setObject(1, card);
            ps.execute();
        }
        return true;
    }

    /** Whether the stored passages are these. A sealed text is compared by its hash: sealing it again never gives the same bytes. */
    private static boolean same(Connection c, UUID card, List<Row> rows) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM catalog_chunks WHERE card_id = ?")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (rs.getInt(1) != rows.size()) {
                    return false;
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT NOT EXISTS (SELECT 1 FROM unnest(?::int[], ?::text[], ?::text[], ?::text[], ?::text[], ?::text[], "
                + "?::text[], ?::boolean[], ?::text[]) AS n(ordinal, kind, lang, heading, span_ref, sha256, version, sealed, lex) WHERE NOT EXISTS (SELECT 1 "
                + "FROM catalog_chunks k WHERE k.card_id = ? AND k.ordinal = n.ordinal AND k.kind = n.kind AND k.lang = n.lang AND k.heading = n.heading "
                + "AND k.span_ref = n.span_ref AND k.chunk_sha256 = n.sha256 AND k.chunker_version = n.version AND (k.content IS NULL) = n.sealed "
                + "AND k.lex = n.lex::tsvector))")) {
            ps.setArray(1, c.createArrayOf("int", rows.stream().map(Row::ordinal).toArray()));
            int i = 2;
            for (java.util.function.Function<Row, String> column : List.<java.util.function.Function<Row, String>>of(Row::kind, Row::lang, r -> stored(r.heading()),
                    Row::spanRef, Row::sha256, Row::chunkerVersion)) {
                ps.setArray(i++, c.createArrayOf("text", rows.stream().map(column).toArray()));
            }
            ps.setArray(i++, c.createArrayOf("boolean", rows.stream().map(r -> r.sealed() != null).toArray()));
            ps.setArray(i++, c.createArrayOf("text", rows.stream().map(r -> vector(r.terms())).toArray()));
            ps.setObject(i, card);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    private static void erase(Connection c, UUID card) throws SQLException {
        run(c, "SELECT chunks_erase(ARRAY[?::uuid])", card);
    }

    private static void run(Connection c, String sql, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, card);
            ps.execute();
        }
    }

    private static boolean yes(Connection c, String sql, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /** Brings readers' search copy up to date where only the clock changed it (a window opened or shut); returns how many documents. */
    public static int sweep(javax.sql.DataSource ds, int most) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT chunk_index_sweep(?)")) {
            ps.setInt(1, most);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** The terms as a tsvector with their positions; PostgreSQL keeps at most 256 of a term's, more than ranking can tell apart. */
    static String vector(List<String> terms) {
        java.util.Map<String, StringBuilder> at = new java.util.LinkedHashMap<>();
        for (int i = 0; i < terms.size(); i++) {
            StringBuilder b = at.computeIfAbsent(terms.get(i), t -> new StringBuilder());
            b.append(b.isEmpty() ? "" : ",").append(Math.min(i + 1, 16_383));
        }
        StringBuilder out = new StringBuilder();
        at.forEach((t, p) -> out.append(quoted(t)).append(':').append(p).append(' '));
        return out.toString();
    }

    /** One term as tsvector and tsquery write it. */
    public static String quoted(String term) {
        return "'" + term.replace("\\", "\\\\").replace("'", "''") + "'";
    }

    /** PostgreSQL text cannot hold NUL; the span still says exactly where the passage is. */
    private static String stored(String s) {
        return s == null ? null : s.replace('\u0000', '\ufffd');
    }

    /** An Edition's passages in order, as stored. */
    public static List<Row> of(Connection c, UUID card) throws SQLException {
        List<Row> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT ordinal, kind, lang, heading, span_ref, words, chunk_sha256, chunker_version, content, content_enc "
                + "FROM catalog_chunks WHERE card_id = ? ORDER BY ordinal")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Row(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getInt(6), rs.getString(7),
                            rs.getString(8), rs.getString(9), rs.getBytes(10)));
                }
            }
        }
        return out;
    }
}
