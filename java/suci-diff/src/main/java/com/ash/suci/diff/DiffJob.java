// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The {@code diff.compute} work (S16 §1): one stored pair worked out and written. At publish the pair is (previous, new), asked for by
 * whoever follows {@code publication_log} ({@link #request}); any other pair is queued by {@link DiffReader} when it is not worked out within
 * {@link Caps#ANSWER_WITHIN}.
 *
 * <ul>
 * <li><b>One snapshot.</b> Both Editions are read in one REPEATABLE READ transaction, so a diff never mixes two moments.</li>
 * <li><b>Nothing about a shredded Edition.</b> A card shredded before the read is not read; one shredded after it is refused by the schema at
 * the write ({@code edition_diffs_check}), and the job ends having written nothing.</li>
 * <li><b>Fenced.</b> The write locks the work row and goes on only while the claim is still this node's; a finished diff is never written
 * again, so two nodes or a request racing a job store it once.</li>
 * <li><b>Retried, then FAILED.</b> A failure gives the claim back after a pause that grows; after {@value #MAX_ATTEMPTS} attempts the work and
 * the diff are FAILED and the audit says so (outcome FAILED, the diff id, nothing else).</li>
 * </ul>
 * Thread-safe: no state beyond its collaborators.
 */
public final class DiffJob {

    /** Claims of one job before it is given up. */
    public static final int MAX_ATTEMPTS = 5;
    static final String SYSTEM = "system";

    /** A claimed job. */
    public record Claim(long workId, UUID diffId) {
    }

    /** What one run did. */
    public enum Outcome {
        /** The diff is stored (DONE or TOO_LARGE). */
        STORED,
        /** Nothing to do or nothing allowed: the diff was finished already, or gone, or an Edition is shredded. The work is done. */
        NOTHING,
        /** The claim is no longer this node's: nothing was written. */
        FENCED
    }

    private final DataSource ds;
    private final SemanticDiff algo;
    private final SideReader sides;
    private final String node;

    public DiffJob(DataSource ds, SemanticDiff algo, SideReader sides, String node) {
        this.ds = ds;
        this.algo = algo;
        this.sides = sides;
        this.node = node;
    }

    /**
     * The stored pair (earlier, later) with a job to make it, in the caller's transaction; what a publish follower calls for (previous, new).
     * Idempotent: a pair asked for twice is one row and one job; a stored pair whose readings changed since is worked out again. Empty when a
     * card is shredded: nothing is written about it.
     */
    public static Optional<DiffStore.Row> request(Connection c, UUID volume, UUID earlier, UUID later) throws SQLException {
        return DiffStore.current(c, volume, earlier, later, true);
    }

    /** Claims the oldest ready job (or one whose claim ran out) for {@code ttl}. */
    public Optional<Claim> claim(Duration ttl) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'CLAIMED', claimed_by = ?, attempts = attempts + 1, "
                    + "claim_expires = now() + make_interval(secs => ?) WHERE work_id = (SELECT work_id FROM work_queue WHERE kind = ? AND "
                    + "((state = 'READY' AND available_at <= now()) OR (state = 'CLAIMED' AND claim_expires < now())) ORDER BY work_id LIMIT 1 FOR UPDATE SKIP LOCKED) "
                    + "RETURNING work_id, payload ->> 'diffId'")) {
                ps.setString(1, node);
                ps.setDouble(2, ttl.toMillis() / 1000.0);
                ps.setString(3, DiffVocabulary.WORK);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(new Claim(rs.getLong(1), UUID.fromString(rs.getString(2)))) : Optional.<Claim>empty();
                }
            }
        });
    }

    /** A worked-out diff and the readings of both sides it was worked out from. */
    public record Computed(DiffResult result, DiffStore.Readings readings) {
    }

    /** Works out the claimed diff and stores it. A failure is thrown; the caller then calls {@link #failed}. */
    public Outcome run(Claim claim) {
        Optional<DiffStore.Row> row = tx(c -> DiffStore.byId(c, claim.diffId()));
        if (row.isEmpty() || row.get().usable()) {
            return finishIfMine(claim) ? Outcome.NOTHING : Outcome.FENCED;
        }
        Optional<Computed> result = compute(row.get().cardA(), row.get().cardB());
        if (result.isEmpty()) {
            return finishIfMine(claim) ? Outcome.NOTHING : Outcome.FENCED;
        }
        DiffStore.Row was = row.get();
        Boolean stored = tx(c -> {
            if (!mine(c, claim)) {
                return null;
            }
            // a stale finished row is replaced by a new one for the pair; this job writes into it
            Optional<DiffStore.Row> target = was.stale() ? DiffStore.current(c, was.volume(), was.cardA(), was.cardB(), false) : Optional.of(was);
            DiffStore.Written w = target.isEmpty() ? DiffStore.Written.SHREDDED : DiffStore.write(c, target.get().diffId(), result.get().result(),
                    result.get().readings());
            if (w == DiffStore.Written.SHREDDED) {
                c.rollback();
                if (mine(c, claim)) {
                    finish(c, claim.workId(), "DONE", null);
                }
                return false;
            }
            finish(c, claim.workId(), "DONE", null);
            return w == DiffStore.Written.DONE;
        });
        return stored == null ? Outcome.FENCED : stored ? Outcome.STORED : Outcome.NOTHING;
    }

    /**
     * The diff of (cardA, cardB) worked out from one snapshot of both Editions, with both sides' readings from that snapshot, or empty when
     * either is shredded or gone. A sealed passage that does not open is a shred only if a fresh look says the card is shredded; otherwise
     * it is thrown, so the job tries again and in the end FAILS, and the read door answers FAILED. TOO_LARGE is decided from the passage
     * counts before any text is read.
     */
    public Optional<Computed> compute(UUID cardA, UUID cardB) {
        Read read;
        try {
            read = tx(c -> {
                c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                if (shredded(c, cardA, cardB)) {
                    return null;
                }
                DiffStore.Readings readings = DiffStore.readings(c, cardA, cardB);
                if (SideReader.passageCount(c, cardA) > Caps.MAX_PASSAGES || SideReader.passageCount(c, cardB) > Caps.MAX_PASSAGES) {
                    return new Read(null, null, null, readings);
                }
                try {
                    Side a = sides.read(c, cardA), b = sides.read(c, cardB);
                    return new Read(a, b, sides.terms(c, a, b), readings);
                } catch (SideReader.Gone e) {
                    return null;
                }
            });
        } catch (SideReader.Unopened e) {
            if (tx(c -> shredded(c, cardA, cardB))) {
                return Optional.empty();
            }
            throw e;
        }
        if (read == null) {
            return Optional.empty();
        }
        if (read.a() == null) {
            return Optional.of(new Computed(DiffResult.tooLarge(), read.readings()));
        }
        return Optional.of(new Computed(algo.diff(read.a(), read.b(), read.terms()), read.readings()));
    }

    private record Read(Side a, Side b, Terms terms, DiffStore.Readings readings) {
    }

    /** Whether either card is shredded: its key destroyed or a SHREDDED event. */
    static boolean shredded(Connection c, UUID a, UUID b) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM catalog_cards cc JOIN edition_keys k ON k.key_id = cc.key_id "
                + "WHERE cc.card_id IN (?, ?) AND k.state = 'DESTROYED') OR EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id IN (?, ?) AND e.kind = 'SHREDDED')")) {
            ps.setObject(1, a);
            ps.setObject(2, b);
            ps.setObject(3, a);
            ps.setObject(4, b);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /** Gives the claim back after a failure, or gives the job up after {@value #MAX_ATTEMPTS} attempts (the diff FAILED, audited). */
    public void failed(Claim claim, String sentence) {
        tx(c -> {
            int attempts;
            try (PreparedStatement ps = c.prepareStatement("SELECT attempts FROM work_queue WHERE work_id = ? AND state = 'CLAIMED' AND claimed_by = ? FOR UPDATE")) {
                ps.setLong(1, claim.workId());
                ps.setString(2, node);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    attempts = rs.getInt(1);
                }
            }
            if (attempts >= MAX_ATTEMPTS) {
                finish(c, claim.workId(), "FAILED", sentence);
                DiffStore.failed(c, claim.diffId());
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, action, target, outcome, node_id) VALUES (?, ?, ?, 'FAILED', ?)")) {
                    ps.setString(1, SYSTEM);
                    ps.setString(2, DiffVocabulary.WORK);
                    ps.setString(3, claim.diffId().toString());
                    ps.setString(4, node);
                    ps.executeUpdate();
                }
                return null;
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'READY', claimed_by = NULL, claim_expires = NULL, error = ?, "
                    + "available_at = now() + make_interval(secs => ?) WHERE work_id = ?")) {
                ps.setString(1, sentence);
                ps.setDouble(2, Math.min(600, 5L << Math.min(attempts, 7)));
                ps.setLong(3, claim.workId());
                ps.executeUpdate();
            }
            return null;
        });
    }

    private boolean finishIfMine(Claim claim) {
        return tx(c -> {
            if (!mine(c, claim)) {
                return false;
            }
            finish(c, claim.workId(), "DONE", null);
            return true;
        });
    }

    private boolean mine(Connection c, Claim claim) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM work_queue WHERE work_id = ? AND state = 'CLAIMED' AND claimed_by = ? FOR UPDATE")) {
            ps.setLong(1, claim.workId());
            ps.setString(2, node);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void finish(Connection c, long work, String state, String error) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = ?, finished_at = now(), claim_expires = NULL, error = ? WHERE work_id = ?")) {
            ps.setString(1, state);
            ps.setString(2, error);
            ps.setLong(3, work);
            ps.executeUpdate();
        }
    }

    @FunctionalInterface
    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T tx(Work<T> w) {
        try (Connection c = ds.getConnection()) {
            int isolation = c.getTransactionIsolation();
            c.setAutoCommit(false);
            try {
                T out = w.run(c);
                c.commit();
                return out;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
                c.setTransactionIsolation(isolation);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The diff job could not reach the database.", e);
        }
    }
}
