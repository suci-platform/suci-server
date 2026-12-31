// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.librarian;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * The answer record (S14 §0, §3): {@code librarian_answers}, {@code librarian_answer_passages} and {@code room_visits}. Append-only: an answer
 * and its passages are written once, in one transaction, and only the schema's own functions forget their sealed text. Nothing here reads
 * an answer for anyone but its asker, except {@link #byId}, whose callers decide who sees what of it. Thread-safe: no state of its own.
 */
@Component
public class LibrarianStore {

    /**
     * One passage as recorded, in prompt order ({@code rank} 1 is passage 1 when used). {@code chunkSha256} is null once the passage's
     * Edition is shredded ({@code librarian_forget}, leakage v11 ruling 5): its support is gone.
     */
    public record PassageRow(int rank, UUID cardId, int ordinal, String chunkSha256, boolean used, boolean injectionSuspect) {

        /** Whether the passage's Edition was shredded and its hash emptied with it. */
        public boolean supportGone() {
            return chunkSha256 == null;
        }
    }

    /** An answer as recorded. Sealed parts are bytes; never printed. */
    public record Answer(UUID answerId, String askKey, String principal, UUID shelfId, int shelfVersion, Instant validAt, Instant knownAt,
            String questionMac, String questionKeyId, byte[] questionEnc, byte[] keyEnc, String searchRequest, String promptId, Integer promptVersion,
            String promptSha256, String schemaSha256, String model, String modelDigest, UUID modelCardId, String params, UUID callId,
            String requestSha256, String responseSha256, byte[] responseEnc, String answerSha256, int dropped, String result, String purged,
            Instant purgedAt, Instant at, List<PassageRow> passages) {
        public Answer {
            passages = passages == null ? List.of() : List.copyOf(passages);
        }

        @Override
        public String toString() {
            return "Answer[" + answerId + " " + result + "]";
        }
    }

    private static final String COLUMNS = "answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, question_mac, question_key_id, "
            + "question_enc, key_enc, search_request::text, prompt_id, prompt_version, prompt_sha256, schema_sha256, model, model_digest, model_card_id, "
            + "params::text, call_id, request_sha256, response_sha256, response_enc, answer_sha256, dropped, result, purged, purged_at, at";

    private final DataSource ds;

    public LibrarianStore(DataSource ds) {
        this.ds = ds;
    }

    /** Records an answer and its passages, and the asker's visit to the room, in one transaction. False when the ask key was already used. */
    public boolean insert(Answer a) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, "
                    + "valid_at, known_at, question_mac, question_key_id, question_enc, key_enc, search_request, prompt_id, prompt_version, prompt_sha256, "
                    + "schema_sha256, model, model_digest, model_card_id, params, call_id, request_sha256, response_sha256, response_enc, answer_sha256, "
                    + "dropped, result) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?) "
                    + "ON CONFLICT (principal, ask_key) DO NOTHING")) {
                int i = 1;
                ps.setObject(i++, a.answerId());
                ps.setString(i++, a.askKey());
                ps.setString(i++, a.principal());
                ps.setObject(i++, a.shelfId());
                ps.setInt(i++, a.shelfVersion());
                ps.setTimestamp(i++, Timestamp.from(a.validAt()));
                ps.setTimestamp(i++, Timestamp.from(a.knownAt()));
                ps.setString(i++, a.questionMac());
                ps.setString(i++, a.questionKeyId());
                ps.setBytes(i++, a.questionEnc());
                ps.setBytes(i++, a.keyEnc());
                ps.setString(i++, a.searchRequest());
                ps.setString(i++, a.promptId());
                if (a.promptVersion() == null) {
                    ps.setNull(i++, Types.INTEGER);
                } else {
                    ps.setInt(i++, a.promptVersion());
                }
                ps.setString(i++, a.promptSha256());
                ps.setString(i++, a.schemaSha256());
                ps.setString(i++, a.model());
                ps.setString(i++, a.modelDigest());
                ps.setObject(i++, a.modelCardId());
                ps.setString(i++, a.params());
                ps.setObject(i++, a.callId());
                ps.setString(i++, a.requestSha256());
                ps.setString(i++, a.responseSha256());
                ps.setBytes(i++, a.responseEnc());
                ps.setString(i++, a.answerSha256());
                ps.setInt(i++, a.dropped());
                ps.setString(i, a.result());
                if (ps.executeUpdate() == 0) {
                    return false;
                }
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO librarian_answer_passages (answer_id, rank, card_id, ordinal, chunk_sha256, used, "
                    + "injection_suspect) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                for (PassageRow p : a.passages()) {
                    ps.setObject(1, a.answerId());
                    ps.setInt(2, p.rank());
                    ps.setObject(3, p.cardId());
                    ps.setInt(4, p.ordinal());
                    ps.setString(5, p.chunkSha256());
                    ps.setBoolean(6, p.used());
                    ps.setBoolean(7, p.injectionSuspect());
                    ps.addBatch();
                }
                if (!a.passages().isEmpty()) {
                    ps.executeBatch();
                }
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO room_visits (principal, shelf_id, last_at) VALUES (?, ?, now()) "
                    + "ON CONFLICT (principal, shelf_id) DO UPDATE SET last_at = now()")) {
                ps.setString(1, a.principal());
                ps.setObject(2, a.shelfId());
                ps.executeUpdate();
            }
            return true;
        });
    }

    /** The asker's own answer recorded under this ask key, if any (idempotency: a retry gets it and spends nothing). */
    public Optional<Answer> byAskKey(String principal, String askKey) {
        return tx(c -> one(c, "SELECT " + COLUMNS + " FROM librarian_answers WHERE principal = ? AND ask_key = ?", principal, askKey));
    }

    /** An answer by id, whoever asked it: the caller decides what of it the reader may see. */
    public Optional<Answer> byId(UUID answerId) {
        return tx(c -> one(c, "SELECT " + COLUMNS + " FROM librarian_answers WHERE answer_id = ?", answerId));
    }

    /** One page of the asker's own answers, newest first, after {@code after} ({@code at}, {@code answerId}; null from the start). */
    public List<Answer> own(String principal, Instant afterAt, UUID afterId, int limit) {
        return tx(c -> {
            String sql = "SELECT " + COLUMNS + " FROM librarian_answers WHERE principal = ?"
                    + (afterAt == null ? "" : " AND (at, answer_id) < (?, ?)") + " ORDER BY at DESC, answer_id DESC LIMIT ?";
            List<Answer> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                int i = 1;
                ps.setString(i++, principal);
                if (afterAt != null) {
                    ps.setTimestamp(i++, Timestamp.from(afterAt));
                    ps.setObject(i++, afterId);
                }
                ps.setInt(i, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(row(rs, List.of()));
                    }
                }
            }
            return out;
        });
    }

    /** The asker's recent rooms, newest first (never read for anyone else). */
    public List<UUID> visits(String principal, int limit) {
        return tx(c -> {
            List<UUID> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT shelf_id FROM room_visits WHERE principal = ? ORDER BY last_at DESC, shelf_id LIMIT ?")) {
                ps.setString(1, principal);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getObject(1, UUID.class));
                    }
                }
            }
            return out;
        });
    }

    /** Forgets the sealed text of answers recorded before {@code cutoff}, at most {@code batch}; how many ({@code librarian_expire}). */
    public int expire(Instant cutoff, int batch) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT librarian_expire(?, ?)")) {
                ps.setTimestamp(1, Timestamp.from(cutoff));
                ps.setInt(2, batch);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
    }

    private static Optional<Answer> one(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                UUID id = rs.getObject(1, UUID.class);
                return Optional.of(row(rs, passages(c, id)));
            }
        }
    }

    private static List<PassageRow> passages(Connection c, UUID answerId) throws SQLException {
        List<PassageRow> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT rank, card_id, ordinal, chunk_sha256, used, injection_suspect FROM librarian_answer_passages "
                + "WHERE answer_id = ? ORDER BY rank")) {
            ps.setObject(1, answerId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new PassageRow(rs.getInt(1), rs.getObject(2, UUID.class), rs.getInt(3), rs.getString(4), rs.getBoolean(5), rs.getBoolean(6)));
                }
            }
        }
        return out;
    }

    private static Answer row(ResultSet rs, List<PassageRow> passages) throws SQLException {
        int pv = rs.getInt(14);
        Integer promptVersion = rs.wasNull() ? null : pv;
        Timestamp purgedAt = rs.getTimestamp(29);
        return new Answer(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getObject(4, UUID.class), rs.getInt(5),
                rs.getTimestamp(6).toInstant(), rs.getTimestamp(7).toInstant(), rs.getString(8), rs.getString(9), rs.getBytes(10), rs.getBytes(11),
                rs.getString(12), rs.getString(13), promptVersion, rs.getString(15), rs.getString(16), rs.getString(17), rs.getString(18),
                rs.getObject(19, UUID.class), rs.getString(20), rs.getObject(21, UUID.class), rs.getString(22), rs.getString(23), rs.getBytes(24),
                rs.getString(25), rs.getInt(26), rs.getString(27), rs.getString(28), purgedAt == null ? null : purgedAt.toInstant(),
                rs.getTimestamp(30).toInstant(), passages);
    }

    @FunctionalInterface
    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    <T> T tx(Work<T> work) {
        try (Connection c = ds.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                T out = work.run(c);
                c.commit();
                return out;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The Librarian's record could not be read or written.", e);
        }
    }
}
