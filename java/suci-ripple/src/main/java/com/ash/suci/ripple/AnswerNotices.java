// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.ReaderSql;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Stale-answer notices (S16 §3, owner decision 4, ruling 3): one {@code answer_notices} row per Librarian answer that used a passage of a run's
 * previous Edition whose chunk_sha256 the new Edition no longer has. A notice is only a notice: no answer is written again.
 *
 * <p>When the asker reads them, each is checked as S14 checks an old answer: every used passage must still be the Edition the rule gives at
 * the answer's own pair, readable now, in a Volume the asker reads now. A notice that fails is not shown, and nothing says it exists (seen of
 * one is the 404 of a missing notice). NEW goes to SEEN once. An agent gets no notice. Keeps no state of its own.
 */
public final class AnswerNotices {

    /** Notices read at most, newest first. */
    static final int MOST = 200;

    /**
     * A notice as its asker sees it.
     *
     * @param previousCard the Edition the answer relied on, and {@code card} the one after it: the console links the diff between them
     * @param sentence     the one sentence ({@link RippleVocabulary#NOTICE}), with the answer's date (UTC)
     * @param volume       the Call Number of the Volume that changed, read by the asker (every used passage passed the check), with the Edition
     *                     numbers {@code from} and {@code to}: the diff the notice links to
     */
    public record Notice(UUID answer, UUID run, UUID previousCard, UUID card, String state, Instant createdAt, String sentence, String volume, int from,
            int to) {
    }

    private final DataSource ds;

    public AnswerNotices(DataSource ds) {
        this.ds = ds;
    }

    /**
     * The answers to notify for a run: those with a used passage of the previous card whose hash is not among the new card's passages, and whose
     * text is not forgotten. In answer id order.
     */
    static List<UUID> affected(Connection c, UUID previous, UUID card) throws SQLException {
        List<UUID> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT p.answer_id FROM librarian_answer_passages p JOIN librarian_answers a ON a.answer_id = p.answer_id "
                + "WHERE p.card_id = ? AND p.used AND a.purged IS NULL "
                + "AND NOT EXISTS (SELECT 1 FROM catalog_chunks k WHERE k.card_id = ? AND k.chunk_sha256 = p.chunk_sha256) ORDER BY 1")) {
            ps.setObject(1, previous);
            ps.setObject(2, card);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getObject(1, UUID.class));
                }
            }
        }
        return out;
    }

    /** The reader's own notices that pass the check now, newest first. */
    public List<Notice> list(Reader r) {
        if (r.agent()) {
            return List.of();
        }
        try (Connection c = ds.getConnection()) {
            return visible(c, r, null);
        } catch (SQLException e) {
            throw new IllegalStateException("The notices could not be read.", e);
        }
    }

    /**
     * Marks the reader's notices about this answer SEEN: true when one went from NEW to SEEN, false when they were all seen already. A notice the
     * reader does not have, or one that fails the check now, is the 404 of a missing notice.
     */
    public boolean seen(Reader r, UUID answer) {
        if (r.agent()) {
            throw RippleException.noNotice();
        }
        try (Connection c = ds.getConnection()) {
            List<Notice> mine = visible(c, r, answer);
            if (mine.isEmpty()) {
                throw RippleException.noNotice();
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE answer_notices SET state = 'SEEN', seen_at = now() WHERE answer_id = ? AND state = 'NEW' "
                    + "AND run_id = ANY (?::uuid[])")) {
                ps.setObject(1, answer);
                ps.setArray(2, c.createArrayOf("uuid", mine.stream().map(Notice::run).toArray()));
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The notice could not be marked seen.", e);
        }
    }

    /** The reader's notices (of one answer, or all when null) that pass the check now. */
    private static List<Notice> visible(Connection c, Reader r, UUID only) throws SQLException {
        record Row(UUID answer, UUID run, UUID previous, UUID card, String state, Instant created, Instant answeredAt, String volume, int from, int to) {
        }
        List<Row> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT x.answer_id, x.run_id, rr.previous_card_id, rr.card_id, x.state, x.created_at, a.at, vn.call_number, "
                + "pc.version_num, nc.version_num FROM answer_notices x JOIN librarian_answers a ON a.answer_id = x.answer_id JOIN ripple_runs rr ON rr.run_id = x.run_id "
                + "JOIN catalog_cards nc ON nc.card_id = rr.card_id JOIN catalog_cards pc ON pc.card_id = rr.previous_card_id "
                + "JOIN library_nodes vn ON vn.node_id = nc.volume_node_id "
                // the Edition that changed the passage is open now (review B2): no notice of a change readers may not read yet, or no longer
                + "WHERE " + RippleSql.openNow("rr.card_id") + " AND a.principal = ? AND (?::uuid IS NULL OR x.answer_id = ?::uuid) ORDER BY x.created_at DESC, x.answer_id, x.run_id LIMIT ?")) {
            ps.setString(1, r.principal());
            ps.setObject(2, only);
            ps.setObject(3, only);
            ps.setInt(4, MOST);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                            rs.getString(5), instant(rs.getTimestamp(6)), instant(rs.getTimestamp(7)), rs.getString(8), rs.getInt(9), rs.getInt(10)));
                }
            }
        }
        // the check runs even with no notice, so a notice that fails it costs what no notice costs (review L10)
        // every used passage of each answer: the Edition the rule gave at the answer's own pair, still readable now, in a Volume read now
        Map<UUID, Boolean> ok = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT p.answer_id, n.call_number, " + ReaderSql.publishedAsOf("cc", "a.valid_at", "a.known_at")
                + " FROM librarian_answer_passages p JOIN librarian_answers a ON a.answer_id = p.answer_id JOIN catalog_cards cc ON cc.card_id = p.card_id "
                + "JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE p.answer_id = ANY (?::uuid[]) AND p.used ORDER BY p.answer_id, p.rank")) {
            ps.setArray(1, c.createArrayOf("uuid", rows.stream().map(Row::answer).distinct().toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID a = rs.getObject(1, UUID.class);
                    boolean pass = rs.getBoolean(3) && r.read().covers(CallNumber.parse(rs.getString(2)));
                    ok.merge(a, pass, Boolean::logicalAnd);
                }
            }
        }
        List<Notice> out = new ArrayList<>();
        for (Row row : rows) {
            if (Boolean.TRUE.equals(ok.get(row.answer()))) {
                LocalDate on = row.answeredAt().atOffset(ZoneOffset.UTC).toLocalDate();
                out.add(new Notice(row.answer(), row.run(), row.previous(), row.card(), row.state(), row.created(), RippleVocabulary.NOTICE.formatted(on),
                        row.volume(), row.from(), row.to()));
            }
        }
        return out;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
