// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Passages' vectors ({@code chunk_vectors}, Sprint 11), of every Edition whatever its state; like {@link PgChunks}, not a door for readers. A
 * vector exists only beside its passage: it is stored while the passage's row is held, and deleted with it. So a shred, or search turned off,
 * either finds the vector and deletes it or was first, and then nothing is stored.
 */
public final class PgVectors {

    /**
     * An embedding model ({@code embed_models}). {@code kind} is {@code file} (pinned by its file's SHA-256, which the in-server embedder or the
     * worker must be running) or {@code hosted} (S15: reached at an endpoint; {@code sha256} is that of {@code identity}, its canonical JSON).
     */
    public record Model(String id, String sha256, int dimensions, String kind, String identity) {
        public static final String FILE = "file";
        public static final String HOSTED = "hosted";

        /** A file model, as every model was before S15. */
        public Model(String id, String sha256, int dimensions) {
            this(id, sha256, dimensions, FILE, null);
        }

        public boolean hosted() {
            return HOSTED.equals(kind);
        }
    }

    /** A passage with no vector yet: its text in {@code content}, or sealed under the Edition's key in {@code sealed}. */
    public record Passage(long chunkId, int ordinal, String heading, String content, byte[] sealed) {
    }

    /** An Edition's passages and vectors as stored; {@code sha256} covers the vectors in the passages' order (null: there are none). */
    public record Stored(int passages, int vectors, String sha256) {
    }

    private PgVectors() {
    }

    public static Model model(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT model_id, sha256, dimensions, kind, identity::text FROM embed_models "
                + "WHERE model_id = embed_model_used()"); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new SQLException("the embedding model in use is not in embed_models");
            }
            return new Model(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5));
        }
    }

    /** A model by its id, whether or not it is in use. */
    public static Optional<Model> byId(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT model_id, sha256, dimensions, kind, identity::text FROM embed_models WHERE model_id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new Model(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5))) : Optional.empty();
            }
        }
    }

    /** Every model in {@code embed_models}, oldest first. */
    public static List<Model> all(Connection c) throws SQLException {
        List<Model> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT model_id, sha256, dimensions, kind, identity::text FROM embed_models ORDER BY added_at, model_id");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Model(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5)));
            }
        }
        return out;
    }

    public static boolean anyPassage(Connection c, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM catalog_chunks WHERE card_id = ?)")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /** The title the document's front matter gives, if any. */
    public static Optional<String> title(Connection c, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT value #>> '{}' FROM extractions WHERE card_id = ? AND tier = 1 AND kind = 'FRONTMATTER' "
                + "AND label = 'title' ORDER BY ordinal LIMIT 1")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)).filter(s -> !s.isBlank()) : Optional.empty();
            }
        }
    }

    /** An Edition's passages without a vector of this model, in order. */
    public static List<Passage> missing(Connection c, UUID card, Model model) throws SQLException {
        List<Passage> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT chunk_id, ordinal, heading, content, content_enc FROM catalog_chunks k WHERE card_id = ? "
                + "AND NOT EXISTS (SELECT 1 FROM chunk_vectors v WHERE v.chunk_id = k.chunk_id AND v.model_id = ?) ORDER BY ordinal")) {
            ps.setObject(1, card);
            ps.setString(2, model.id());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Passage(rs.getLong(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getBytes(5)));
                }
            }
        }
        return out;
    }

    /**
     * Stores vectors (one for each passage, in the same order) of the passages that still exist, and returns how many those are. A vector
     * already there stays: it is never computed twice into two values. Readers' copy is left to {@link #finish}.
     */
    public static int store(Connection c, Model model, List<Passage> passages, List<? extends List<Float>> vectors) throws SQLException {
        Set<Long> there = new HashSet<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT chunk_id FROM catalog_chunks WHERE chunk_id = ANY (?) ORDER BY chunk_id FOR KEY SHARE")) {
            ps.setArray(1, c.createArrayOf("bigint", passages.stream().map(Passage::chunkId).toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    there.add(rs.getLong(1));
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO chunk_vectors (chunk_id, model_id, embedding) VALUES (?, ?, ?::halfvec) "
                + "ON CONFLICT (chunk_id, model_id) DO NOTHING")) {
            for (int i = 0; i < passages.size(); i++) {
                if (there.contains(passages.get(i).chunkId())) {
                    ps.setLong(1, passages.get(i).chunkId());
                    ps.setString(2, model.id());
                    ps.setString(3, vectors.get(i).toString());
                    ps.addBatch();
                }
            }
            ps.executeBatch();
        }
        return there.size();
    }

    /**
     * Puts the document's vectors where readers search, if it is shown now: the refresh decides that, holding the document's lock, so an Edition
     * hidden or superseded meanwhile gets nothing there. Returns what is stored for the Edition.
     */
    public static Stored finish(Connection c, UUID card, UUID volume, Model model) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT chunk_index_refresh(?)")) {
            ps.setObject(1, volume);
            ps.execute();
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*), count(v.chunk_id), encode(sha256(string_agg(halfvec_send(v.embedding), ''::bytea "
                + "ORDER BY k.ordinal)), 'hex') FROM catalog_chunks k LEFT JOIN chunk_vectors v ON v.chunk_id = k.chunk_id AND v.model_id = ? "
                + "WHERE k.card_id = ?")) {
            ps.setString(1, model.id());
            ps.setObject(2, card);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                Stored s = new Stored(rs.getInt(1), rs.getInt(2), rs.getString(3));
                if (s.passages() == s.vectors()) {
                    try (PreparedStatement all = c.prepareStatement("UPDATE chunk_state SET vectors_of = ? WHERE card_id = ?")) {
                        all.setString(1, model.id());
                        all.setObject(2, card);
                        all.executeUpdate();
                    }
                }
                return s;
            }
        }
    }

    /** Records on the job's own row what it did ({@code payload.detail}). */
    public static void detail(Connection c, long workId, String json) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET payload = payload || jsonb_build_object('detail', ?::jsonb) WHERE work_id = ?")) {
            ps.setString(1, json);
            ps.setLong(2, workId);
            ps.executeUpdate();
        }
    }
}
