// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The {@code shelf.backfill} work (S13 §2): a rule version's matches over every card committed before it, then the switch to it.
 *
 * <ul>
 * <li><b>Fenced.</b> A claim takes a fencing token into {@code shelf_backfills}; every batch locks the work row and the backfill row and goes
 * on only while both are still this claim's. A node whose claim ran out and was taken over writes nothing more.</li>
 * <li><b>Resumable.</b> Each batch is one transaction that records the matches of {@code card_no} in (cursor, cursor + {@value #BATCH}] and
 * advances the cursor; a crash resumes from the cursor, and a batch run twice records nothing twice.</li>
 * <li><b>One lock order.</b> A batch locks its work row, then the Shelf ({@link ShelfVersions#lockShelf}), then its backfill row, the order
 * every writer of a Shelf's versions keeps, so a rule change or a rename never deadlocks with a batch.</li>
 * <li><b>Switched once.</b> The last batch closes the old version and makes the new one ACTIVE in its own transaction ({@link
 * ShelfVersions#activate}), so readers see the old rule until then and never a half-built one. A version no longer PENDING (the rule changed
 * again, the Shelf was retired) ends the work with nothing switched.</li>
 * </ul>
 *
 * <p>The upper bound is raised at each claim to the newest committed card: the claim runs after the version committed, so a card whose
 * transaction committed while the rule change was still running is covered here, and every card committed later reaches the matcher with
 * the version already visible. Nothing here stores or returns a count or a progress figure.
 */
public final class ShelfBackfill {

    /** Cards evaluated in one transaction. */
    public static final int BATCH = 5_000;
    /** Backfills running at once in the installation (S13 §2 caps). */
    public static final int MAX_RUNNING = 2;
    /** Claims in a row that committed no batch before the work is given up as FAILED. */
    static final int MAX_ATTEMPTS = 10;

    /** A claimed backfill. */
    public record Claim(long workId, UUID shelf, int version, long fencing) {
    }

    /** What one batch did. */
    public enum Outcome {
        /** Cards remain; the claim is still held. */
        MORE,
        /** The last batch ran and the version is ACTIVE. */
        ACTIVE,
        /** The version is no longer the PENDING one; the work is done with nothing switched. */
        ABANDONED,
        /** The claim or its fencing token is no longer this node's: nothing was written. */
        FENCED
    }

    private final DataSource ds;
    private final TypeExpander types;
    private final String node;
    private final int batch;

    public ShelfBackfill(DataSource ds, TypeExpander types, String node) {
        this(ds, types, node, BATCH);
    }

    /** {@code batch}: cards a transaction (smaller in tests, to see a backfill resume). */
    ShelfBackfill(DataSource ds, TypeExpander types, String node, int batch) {
        this.ds = ds;
        this.types = types;
        this.node = node;
        this.batch = batch;
    }

    /**
     * Claims the oldest ready backfill (or one whose claim ran out) for {@code ttl}, unless {@value #MAX_RUNNING} already run. Work whose
     * version is no longer PENDING is closed on the way.
     */
    public Optional<Claim> claim(Duration ttl) {
        for (int tries = 0; tries < 20; tries++) {
            Step s = tx(c -> claimOne(c, ttl));
            if (s.claim != null || !s.again) {
                return Optional.ofNullable(s.claim);
            }
        }
        return Optional.empty();
    }

    private record Step(Claim claim, boolean again) {
    }

    private Step claimOne(Connection c, Duration ttl) throws SQLException {
        // claims are taken one at a time, so two nodes never both pass the cap
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtext('suci.shelf-backfill-claim'))")) {
            ps.executeQuery().close();
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM work_queue WHERE kind = ? AND state = 'CLAIMED' AND claim_expires >= now()")) {
            ps.setString(1, ShelfVocabulary.BACKFILL_WORK);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (rs.getInt(1) >= MAX_RUNNING) {
                    return new Step(null, false);
                }
            }
        }
        long work;
        UUID shelf;
        int version, attempts;
        try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'CLAIMED', claimed_by = ?, attempts = attempts + 1, "
                + "claim_expires = now() + make_interval(secs => ?) WHERE work_id = (SELECT work_id FROM work_queue WHERE kind = ? AND "
                + "((state = 'READY' AND available_at <= now()) OR (state = 'CLAIMED' AND claim_expires < now())) ORDER BY work_id LIMIT 1 FOR UPDATE SKIP LOCKED) "
                + "RETURNING work_id, payload ->> 'shelfId', (payload ->> 'version')::int, attempts")) {
            ps.setString(1, node);
            ps.setDouble(2, ttl.toMillis() / 1000.0);
            ps.setString(3, ShelfVocabulary.BACKFILL_WORK);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new Step(null, false);
                }
                work = rs.getLong(1);
                shelf = UUID.fromString(rs.getString(2));
                version = rs.getInt(3);
                attempts = rs.getInt(4);
            }
        }
        if (attempts > MAX_ATTEMPTS) {
            finish(c, work, "FAILED", "The backfill was tried " + MAX_ATTEMPTS + " times and gave up.");
            ShelfAudit.line(c, node, "shelf.backfill", shelf.toString(), "FAILED");
            return new Step(null, true);
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE shelf_backfills b SET fencing = nextval('fencing_token_seq'), "
                + "upper_card_no = GREATEST(b.upper_card_no, (SELECT COALESCE(max(card_no), 0) FROM catalog_cards)) WHERE b.shelf_id = ? AND b.version = ? "
                + "AND b.state = 'RUNNING' AND EXISTS (SELECT 1 FROM shelf_versions v WHERE v.shelf_id = b.shelf_id AND v.version = b.version "
                + "AND v.state = 'PENDING' AND v.tx_to IS NULL) RETURNING fencing")) {
            ps.setObject(1, shelf);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new Step(new Claim(work, shelf, version, rs.getLong(1)), false);
                }
            }
        }
        abandonRow(c, shelf, version);
        finish(c, work, "DONE", null);
        return new Step(null, true);
    }

    /** The version's rule, compiled against its pinned ontology Editions: what every batch of the claim evaluates. */
    public RuleSql.Compiled compile(Claim claim) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT rule::text, compiled_for FROM shelf_versions WHERE shelf_id = ? AND version = ? "
                    + "AND rule IS NOT NULL ORDER BY tx_from DESC LIMIT 1")) {
                ps.setObject(1, claim.shelf());
                ps.setInt(2, claim.version());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException("shelf version " + claim.shelf() + "@" + claim.version() + " has no rule");
                    }
                    return RuleSql.compile(ShelfRule.parse(rs.getString(1)), types, pinned(rs.getArray(2)));
                }
            }
        });
    }

    /** One batch of the claim, in one transaction; {@code ttl} extends the claim. */
    public Outcome batch(Claim claim, RuleSql.Compiled rule, Duration ttl) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM work_queue WHERE work_id = ? AND state = 'CLAIMED' AND claimed_by = ? FOR UPDATE")) {
                ps.setLong(1, claim.workId());
                ps.setString(2, node);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Outcome.FENCED;
                    }
                }
            }
            // the Shelf before its backfill row, as every writer of its versions takes them (ShelfVersions): a rule change or a rename running at
            // the same time waits for this batch, or this batch for it, and neither holds what the other wants
            ShelfVersions.lockShelf(c, claim.shelf());
            long cursor, upper;
            try (PreparedStatement ps = c.prepareStatement("SELECT cursor_card_no, upper_card_no, state, fencing FROM shelf_backfills WHERE shelf_id = ? "
                    + "AND version = ? FOR UPDATE")) {
                ps.setObject(1, claim.shelf());
                ps.setInt(2, claim.version());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || rs.getLong(4) != claim.fencing()) {
                        return Outcome.FENCED;
                    }
                    if (!rs.getString(3).equals("RUNNING")) {
                        finish(c, claim.workId(), "DONE", null);
                        return Outcome.ABANDONED;
                    }
                    cursor = rs.getLong(1);
                    upper = rs.getLong(2);
                }
            }
            if (!pendingNow(c, claim)) {
                abandonRow(c, claim.shelf(), claim.version());
                finish(c, claim.workId(), "DONE", null);
                return Outcome.ABANDONED;
            }
            long to = Math.min(cursor + batch, upper);
            if (to > cursor) {
                ShelfMatches.fenceShreds(c, false);
                ShelfMatches.recordRange(c, claim.shelf(), claim.version(), rule, cursor, to);
                try (PreparedStatement ps = c.prepareStatement("UPDATE shelf_backfills SET cursor_card_no = ? WHERE shelf_id = ? AND version = ?")) {
                    ps.setLong(1, to);
                    ps.setObject(2, claim.shelf());
                    ps.setInt(3, claim.version());
                    ps.executeUpdate();
                }
            }
            if (to < upper) {
                // progress: the attempts count claims that got nowhere, so a long backfill survives any number of node restarts
                try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET claim_expires = now() + make_interval(secs => ?), attempts = 0 WHERE work_id = ?")) {
                    ps.setDouble(1, ttl.toMillis() / 1000.0);
                    ps.setLong(2, claim.workId());
                    ps.executeUpdate();
                }
                return Outcome.MORE;
            }
            if (!ShelfVersions.activate(c, claim.shelf(), claim.version())) {
                abandonRow(c, claim.shelf(), claim.version());
                finish(c, claim.workId(), "DONE", null);
                return Outcome.ABANDONED;
            }
            finish(c, claim.workId(), "DONE", null);
            ShelfAudit.line(c, node, "shelf.backfill", claim.shelf().toString(), "ALLOWED");
            return Outcome.ACTIVE;
        });
    }

    /**
     * Gives the claim back after a failure: tried again after a pause that grows with each attempt, or given up as FAILED (and audited) after
     * {@value #MAX_ATTEMPTS}. The version then stays PENDING and readers keep the old rule.
     */
    public void failed(Claim claim, String sentence) {
        tx(c -> {
            int attempts = 0;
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
                ShelfAudit.line(c, node, "shelf.backfill", claim.shelf().toString(), "FAILED");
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

    /** Whether the Dock has steps waiting: a backfill then pauses between batches, so it runs below the Dock (S13 §2). */
    public boolean dockWaiting() {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM work_queue WHERE kind = 'dock.step' AND state = 'READY' AND available_at <= now())");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        });
    }

    private static boolean pendingNow(Connection c, Claim claim) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM shelf_versions WHERE shelf_id = ? AND version = ? AND state = 'PENDING' AND tx_to IS NULL")) {
            ps.setObject(1, claim.shelf());
            ps.setInt(2, claim.version());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void abandonRow(Connection c, UUID shelf, int version) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE shelf_backfills SET state = 'ABANDONED', finished_at = now() WHERE shelf_id = ? AND version = ? "
                + "AND state = 'RUNNING'")) {
            ps.setObject(1, shelf);
            ps.setInt(2, version);
            ps.executeUpdate();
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

    static List<String> pinned(Array a) throws SQLException {
        return a == null ? List.of() : Arrays.asList((String[]) a.getArray());
    }

    @FunctionalInterface
    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T tx(Work<T> w) {
        try (Connection c = ds.getConnection()) {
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
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the shelf backfill could not run: " + e.getMessage(), e);
        }
    }
}
