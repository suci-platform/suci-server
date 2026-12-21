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
     * Replaces an Edition's passages, in the caller's transaction: running the step again gives exactly its new rows. Where search is turned
     * off, it leaves none.
     */
    public static void write(Connection c, UUID card, List<Row> rows) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM catalog_chunks WHERE card_id = ?")) {
            ps.setObject(1, card);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT chunks_may_be_written(?)")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (!rs.getBoolean(1)) {
                    return;
                }
            }
        }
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
