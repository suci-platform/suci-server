// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.exam;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * {@code exam_runs} and their {@code exam.run} work. A run is queued with its work in one transaction, claimed by one node at a time (a
 * dead node's claim runs out and another takes the run again), and finished once: the row's trigger refuses any change after that, and
 * logs {@code EXAM_COMPLETED} to the feed in the finishing transaction.
 */
@Component
public class ExamRuns {

    public static final String KIND = "exam.run";

    /** A run as stored. {@code report} and the rest are null until it finishes. */
    public record Run(UUID runId, String examId, String examVersion, String examKind, String examSha256, String corpusSha256, UUID cardId, String cardSha256,
            String state, String startedBy, Timestamp queuedAt, Timestamp startedAt, Timestamp finishedAt, String report, String markdown, String reportSha256,
            byte[] signature, String signingKeyId, String error) {
    }

    /** A claimed piece of work. */
    public record Claim(long workId, UUID runId) {
    }

    private static final String COLUMNS = "run_id, exam_id, exam_version, exam_kind, exam_sha256, corpus_sha256, model_card_id, model_card_sha256, state, "
            + "started_by, queued_at, started_at, finished_at, report::text, report_markdown, report_sha256, signature, signing_key_id, error";

    private final DataSource ds;

    public ExamRuns(DataSource ds) {
        this.ds = ds;
    }

    @FunctionalInterface
    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    <T> T tx(Work<T> w) {
        try (Connection c = ds.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                T out = w.run(c);
                c.commit();
                return out;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The exam runs could not be read or written.", e);
        }
    }

    static int exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps.executeUpdate();
        }
    }

    /** Queues a run and its work; returns the run's id. */
    public UUID queue(String examId, String version, String kind, String examSha, String corpusSha, UUID libraryId, UUID cardId, String cardSha, String by) {
        return tx(c -> {
            UUID run = UUID.randomUUID();
            exec(c, "INSERT INTO exam_runs (run_id, exam_id, exam_version, exam_kind, exam_sha256, corpus_sha256, exam_library_id, model_card_id, "
                    + "model_card_sha256, started_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", run, examId, version, kind, examSha, corpusSha, libraryId, cardId,
                    cardSha, by);
            long work;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload) VALUES (?, ?, jsonb_build_object('run', ?::text)) "
                    + "RETURNING work_id")) {
                ps.setString(1, KIND);
                ps.setString(2, run.toString());
                ps.setString(3, run.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    work = rs.getLong(1);
                }
            }
            exec(c, "UPDATE exam_runs SET work_id = ? WHERE run_id = ?", work, run);
            return run;
        });
    }

    /** The oldest ready run (or one whose node's claim ran out), claimed for {@code lease}. */
    public Optional<Claim> claim(String node, Duration lease) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'CLAIMED', claimed_by = ?, attempts = attempts + 1, "
                    + "claim_expires = now() + make_interval(secs => ?) WHERE work_id = (SELECT work_id FROM work_queue WHERE kind = ? AND "
                    + "((state = 'READY' AND available_at <= now()) OR (state = 'CLAIMED' AND claim_expires < now())) ORDER BY work_id "
                    + "FOR UPDATE SKIP LOCKED LIMIT 1) RETURNING work_id, payload->>'run'")) {
                ps.setString(1, node);
                ps.setDouble(2, lease.toSeconds());
                ps.setString(3, KIND);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(new Claim(rs.getLong(1), UUID.fromString(rs.getString(2)))) : Optional.empty();
                }
            }
        });
    }

    /** Keeps a long run's claim alive; false when the claim is no longer this node's. */
    public boolean extend(Claim claim, String node, Duration lease) {
        return tx(c -> exec(c, "UPDATE work_queue SET claim_expires = now() + make_interval(secs => ?) WHERE work_id = ? AND state = 'CLAIMED' AND claimed_by = ?",
                (double) lease.toSeconds(), claim.workId(), node) == 1);
    }

    /** Marks the run RUNNING; false when it has finished already (its work is then closed). */
    public boolean start(Claim claim) {
        return tx(c -> {
            int n = exec(c, "UPDATE exam_runs SET state = 'RUNNING', started_at = now() WHERE run_id = ? AND finished_at IS NULL", claim.runId());
            if (n == 0) {
                exec(c, "UPDATE work_queue SET state = 'DONE', finished_at = now() WHERE work_id = ?", claim.workId());
            }
            return n == 1;
        });
    }

    /** Finishes a run with its signed report, and closes its work, in one transaction. */
    public void finish(Claim claim, String node, boolean passed, String reportJson, String markdown, String reportSha, byte[] signature, String keyId) {
        tx(c -> {
            exec(c, "UPDATE exam_runs SET state = ?, finished_at = now(), report = ?::jsonb, report_markdown = ?, report_sha256 = ?, signature = ?, "
                    + "signing_key_id = ? WHERE run_id = ? AND finished_at IS NULL", passed ? "PASSED" : "FAILED", reportJson, markdown, reportSha, signature, keyId,
                    claim.runId());
            exec(c, "UPDATE work_queue SET state = 'DONE', finished_at = now(), error = NULL WHERE work_id = ? AND claimed_by = ?", claim.workId(), node);
            return null;
        });
    }

    /** The run could not finish: ERROR with one sentence. */
    public void error(Claim claim, String sentence) {
        String why = sentence == null || sentence.isBlank() ? "The exam could not finish." : sentence.length() > 1000 ? sentence.substring(0, 1000) : sentence;
        tx(c -> {
            exec(c, "UPDATE exam_runs SET state = 'ERROR', finished_at = now(), error = ? WHERE run_id = ? AND finished_at IS NULL", why, claim.runId());
            exec(c, "UPDATE work_queue SET state = 'FAILED', finished_at = now(), error = ? WHERE work_id = ?", why, claim.workId());
            return null;
        });
    }

    public Optional<Run> find(UUID run) {
        List<Run> l = list("run_id = ?", run);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.getFirst());
    }

    /** Runs, newest first, of one exam or one card when given. */
    public List<Run> recent(String examId, String cardSha, int limit) {
        return list("(?::text IS NULL OR exam_id = ?) AND (?::text IS NULL OR model_card_sha256 = ?) ORDER BY queued_at DESC, run_id LIMIT " + limit, examId,
                examId, cardSha, cardSha);
    }

    private List<Run> list(String where, Object... args) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS + " FROM exam_runs WHERE " + where)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    List<Run> out = new ArrayList<>();
                    while (rs.next()) {
                        out.add(new Run(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                                rs.getObject(7, UUID.class), rs.getString(8), rs.getString(9), rs.getString(10), rs.getTimestamp(11), rs.getTimestamp(12),
                                rs.getTimestamp(13), rs.getString(14), rs.getString(15), rs.getString(16), rs.getBytes(17), rs.getString(18), rs.getString(19)));
                    }
                    return out;
                }
            }
        });
    }
}
