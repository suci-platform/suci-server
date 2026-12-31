// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The Receiving Dock's storage (F-DOCK-01, §8.7): acquisitions, the saga's steps done ({@code saga_steps}, the outbox), the shared work
 * queue ({@code work_queue}, claimed with {@code FOR UPDATE SKIP LOCKED}; a claim not finished in time returns to the queue), progress
 * events ({@code progress_events}) and what extraction found ({@code extractions}).
 *
 * <p>A step is finished by {@link #finish}: in one transaction it records the step (once: a second finish of the same step changes
 * nothing), writes the step's results, the progress event and the next step's work, and closes the claim, but only while the claim is
 * still this node's (a node that lost its claim to a timeout cannot finish a step another node now owns).
 */
public final class PgDock {

    public static final String KIND = "dock.step";

    /**
     * Work claimed from the queue. {@code kind}: {@link #KIND} for a saga step, or an after-publish job's kind ({@code lake-tables},
     * {@code extract3}), which runs once the Edition is published and never holds publication back.
     */
    public record Work(long id, String kind, String payloadJson, int attempts) {
        /** A saga step's work. */
        public Work(long id, String payloadJson, int attempts) {
            this(id, KIND, payloadJson, attempts);
        }
    }

    public record Step(String step, Instant doneAt, String node, String detailJson) {
    }

    public record Acquisition(UUID id, UUID cardId, UUID volumeId, CallNumber volume, String editionDn, String acquiredBy, String state,
            Instant createdAt, Instant finishedAt, String error, Map<String, Step> steps) {
    }

    public record Event(long id, Instant at, String bodyJson) {
    }

    public record Extraction(int tier, int ordinal, String kind, String label, String valueJson, String spanRef) {
    }

    /** Writes a step's results in the step's transaction. */
    public interface Results {
        void write(Connection c) throws SQLException;
    }

    /** This node's claim ran out and another node took the work: what this node did is discarded. */
    public static final class LostClaim extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        public LostClaim(long work) {
            super("work " + work + " was taken over by another node");
        }
    }

    private final DataSource ds;
    private final Duration staleAfter;

    public PgDock(DataSource ds) {
        this(ds, null);
    }

    /** {@code staleAfter}: a claim held by a node unheard for this long, or restarted since it claimed, is taken back at once. */
    public PgDock(DataSource ds, Duration staleAfter) {
        this.ds = ds;
        this.staleAfter = staleAfter;
    }

    /**
     * Inside the Edition's commit: the acquisition, the steps already done ({@code done}: step to detail JSON), their progress events,
     * and the work for {@code next}.
     */
    public static void start(Connection c, UUID acquisition, UUID card, UUID volume, String by, String node, Map<String, String> done,
            String next) throws SQLException {
        start(c, acquisition, card, volume, by, null, node, done, next);
    }

    /** As above, with the Idempotency-Key the upload came with ({@code UNIQUE (acquired_by, idem_key)}: a second run fails here). */
    public static void start(Connection c, UUID acquisition, UUID card, UUID volume, String by, String idemKey, String node, Map<String, String> done,
            String next) throws SQLException {
        exec(c, "INSERT INTO acquisitions (acquisition_id, card_id, volume_node_id, acquired_by, idem_key) VALUES (?, ?, ?, ?, ?)", acquisition, card,
                volume, by, idemKey);
        for (Map.Entry<String, String> d : done.entrySet()) {
            exec(c, "INSERT INTO saga_steps (card_id, step, node_id, detail) VALUES (?, ?, ?, ?::jsonb)", card, d.getKey(), node, d.getValue());
            event(c, acquisition, "{\"step\":\"" + d.getKey() + "\",\"state\":\"DONE\",\"node\":\"" + node + "\",\"detail\":" + d.getValue() + "}");
        }
        enqueue(c, acquisition, card, next);
    }

    /** The acquisition a person made with this Idempotency-Key: {acquisition, card}. */
    public Optional<UUID[]> byKey(String by, String idemKey) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT acquisition_id, card_id FROM acquisitions WHERE acquired_by = ? AND idem_key = ?")) {
            bind(ps, by, idemKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new UUID[] {rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)}) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** The next saga step this node may do, if any: ready work, or work whose claim ran out. */
    public Optional<Work> claim(String node, Duration lease) {
        return claim(node, lease, List.of(KIND));
    }

    /** The next piece of work of one of {@code kinds} this node may do, if any, oldest first. */
    public Optional<Work> claim(String node, Duration lease, List<String> kinds) {
        return claim(node, lease, kinds, false);
    }

    /** As above; {@code newestFirst}: a new document's work goes before an older backlog of the same kinds. */
    public Optional<Work> claim(String node, Duration lease, List<String> kinds, boolean newestFirst) {
        String[] k = kinds.toArray(String[]::new);
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'CLAIMED', claimed_by = ?, attempts = attempts + 1, "
                    + "claim_expires = now() + make_interval(secs => ?) WHERE work_id = (SELECT work_id FROM work_queue WHERE kind = ANY(?) AND "
                    + "((state = 'READY' AND available_at <= now()) OR (state = 'CLAIMED' AND claim_expires < now())" + (staleAfter == null ? "" :
                    // its node is gone (unheard, or restarted since): the claim died with it; no need to wait out the lease
                    " OR (state = 'CLAIMED' AND NOT EXISTS (SELECT 1 FROM cluster_members m WHERE m.node_id = work_queue.claimed_by "
                    + "AND m.heartbeat_at > now() - make_interval(secs => ?) AND m.started_at <= work_queue.claim_expires - make_interval(secs => ?)))")
                    + ") ORDER BY work_id" + (newestFirst ? " DESC" : "") + " FOR UPDATE SKIP LOCKED LIMIT 1) RETURNING work_id, kind, payload::text, attempts")) {
                java.sql.Array kindArray = c.createArrayOf("text", k);
                if (staleAfter == null) {
                    bind(ps, node, (double) lease.toSeconds(), kindArray);
                } else {
                    bind(ps, node, (double) lease.toSeconds(), kindArray, (double) staleAfter.toSeconds(), (double) lease.toSeconds());
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(new Work(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4))) : Optional.empty();
                }
            }
        });
    }

    /**
     * Finishes a step (see the class comment). {@code next}: the following step, or null when this was the last (the acquisition is
     * then DONE). Returns false when the step had been done already (its results are not written again).
     */
    public boolean finish(Work work, String node, UUID acquisition, UUID card, String step, String detailJson, Results results, String next) {
        return tx(c -> {
            int mine;
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'DONE', finished_at = now(), error = NULL "
                    + "WHERE work_id = ? AND state = 'CLAIMED' AND claimed_by = ?")) {
                bind(ps, work.id(), node);
                mine = ps.executeUpdate();
            }
            if (mine != 1) {
                throw new LostClaim(work.id());
            }
            int fresh = run(c, "INSERT INTO saga_steps (card_id, step, node_id, detail) VALUES (?, ?, ?, ?::jsonb) ON CONFLICT DO NOTHING",
                    card, step, node, detailJson);
            if (fresh == 0) {
                return false;
            }
            results.write(c);
            event(c, acquisition, "{\"step\":\"" + step + "\",\"state\":\"DONE\",\"node\":\"" + node + "\",\"detail\":" + detailJson + "}");
            if (next != null) {
                enqueue(c, acquisition, card, next);
            } else {
                exec(c, "UPDATE acquisitions SET state = 'DONE', finished_at = now() WHERE acquisition_id = ?", acquisition);
                event(c, acquisition, "{\"state\":\"DONE\"}");
            }
            return true;
        });
    }

    /** A step failed: retried after {@code retryAfter} while attempts remain; otherwise the acquisition fails. */
    public void failed(Work work, String node, UUID acquisition, String step, String error, boolean retry, Duration retryAfter) {
        tx(c -> {
            String reason = error == null ? "failed" : error.length() > 2000 ? error.substring(0, 2000) : error;
            if (retry) {
                exec(c, "UPDATE work_queue SET state = 'READY', claimed_by = NULL, claim_expires = NULL, error = ?, "
                        + "available_at = now() + make_interval(secs => ?) WHERE work_id = ? AND claimed_by = ?", reason, (double) retryAfter.toSeconds(),
                        work.id(), node);
                event(c, acquisition, json("step", step, "state", "RETRY", "node", node, "error", reason, "attempt", work.attempts()));
            } else {
                exec(c, "UPDATE work_queue SET state = 'FAILED', finished_at = now(), error = ? WHERE work_id = ?", reason, work.id());
                exec(c, "UPDATE acquisitions SET state = 'FAILED', finished_at = now(), error = ? WHERE acquisition_id = ?", step + ": " + reason, acquisition);
                event(c, acquisition, json("step", step, "state", "FAILED", "node", node, "error", reason));
                event(c, acquisition, json("state", "FAILED", "error", step + ": " + reason));
            }
            return null;
        });
    }

    /**
     * A step or a job ({@code acquisition} null) is held, not failed (Sprint 12: no APPROVED model card): it waits and is claimed again, and the
     * claim does not count as an attempt. The acquisition's progress says so once, not on every retry.
     */
    public void held(Work work, String node, UUID acquisition, String step, String reason, Duration retryAfter) {
        tx(c -> {
            boolean news;
            try (PreparedStatement ps = c.prepareStatement("SELECT error IS DISTINCT FROM ? FROM work_queue WHERE work_id = ? AND claimed_by = ? FOR UPDATE")) {
                bind(ps, reason, work.id(), node);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    news = rs.getBoolean(1);
                }
            }
            exec(c, "UPDATE work_queue SET state = 'READY', claimed_by = NULL, claim_expires = NULL, attempts = GREATEST(attempts - 1, 0), error = ?, "
                    + "available_at = now() + make_interval(secs => ?) WHERE work_id = ?", reason, (double) Math.max(1, retryAfter.toSeconds()), work.id());
            if (news && acquisition != null) {
                event(c, acquisition, json("step", step, "state", "HELD", "node", node, "error", reason));
            }
            return null;
        });
    }

    /** Why the Edition's waiting step waits, when its reason starts with {@code prefix}. */
    public Optional<String> waitingFor(UUID card, String prefix) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT error FROM work_queue WHERE kind = ? AND partition_key = ? AND state IN ('READY','CLAIMED') "
                    + "AND starts_with(error, ?) ORDER BY work_id DESC LIMIT 1")) {
                bind(ps, KIND, card.toString(), prefix);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
                }
            }
        });
    }

    /** A step has begun on a node (progress only). */
    public void started(UUID acquisition, String step, String node) {
        tx(c -> {
            event(c, acquisition, json("step", step, "state", "STARTED", "node", node));
            return null;
        });
    }

    public List<Event> events(UUID acquisition, long after, int limit) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT event_id, at, body::text FROM progress_events WHERE stream = ? AND event_id > ? "
                    + "ORDER BY event_id LIMIT ?")) {
                bind(ps, "dock:" + acquisition, after, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Event> out = new ArrayList<>();
                    while (rs.next()) {
                        out.add(new Event(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getString(3)));
                    }
                    return out;
                }
            }
        });
    }

    public Optional<Acquisition> acquisition(UUID id) {
        List<Acquisition> one = list("a.acquisition_id = ?", 1, id);
        return one.isEmpty() ? Optional.empty() : Optional.of(one.getFirst());
    }

    public Optional<Acquisition> acquisitionOf(UUID card) {
        List<Acquisition> one = list("a.card_id = ?", 1, card);
        return one.isEmpty() ? Optional.empty() : Optional.of(one.getFirst());
    }

    /** The newest acquisitions by a person, or into a Volume. */
    public List<Acquisition> recent(String by, UUID volume, int limit) {
        return by != null ? list("a.acquired_by = ?", limit, by) : list("a.volume_node_id = ?", limit, volume);
    }

    private List<Acquisition> list(String where, int limit, Object arg) {
        return tx(c -> {
            Map<UUID, Acquisition> out = new LinkedHashMap<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT a.acquisition_id, a.card_id, a.volume_node_id, v.call_number, cc.edition_dn, "
                    + "a.acquired_by, a.state, a.created_at, a.finished_at, a.error FROM acquisitions a JOIN library_nodes v ON v.node_id = a.volume_node_id "
                    + "JOIN catalog_cards cc ON cc.card_id = a.card_id WHERE " + where + " ORDER BY a.created_at DESC LIMIT ?")) {
                bind(ps, arg, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        UUID id = rs.getObject(1, UUID.class);
                        out.put(id, new Acquisition(id, rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), CallNumber.parse(rs.getString(4)),
                                rs.getString(5), rs.getString(6), rs.getString(7), instant(rs.getTimestamp(8)), instant(rs.getTimestamp(9)),
                                rs.getString(10), new LinkedHashMap<>()));
                    }
                }
            }
            for (Acquisition a : out.values()) {
                try (PreparedStatement ps = c.prepareStatement("SELECT step, done_at, node_id, detail::text FROM saga_steps WHERE card_id = ? ORDER BY done_at")) {
                    bind(ps, a.cardId());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            a.steps().put(rs.getString(1), new Step(rs.getString(1), instant(rs.getTimestamp(2)), rs.getString(3), rs.getString(4)));
                        }
                    }
                }
            }
            return new ArrayList<>(out.values());
        });
    }

    /** Replaces what a tier found for an Edition (in the step's transaction): running a tier again gives exactly its new result. */
    public static void writeExtractions(Connection c, UUID card, int tier, List<Extraction> rows) throws SQLException {
        exec(c, "DELETE FROM extractions WHERE card_id = ? AND tier = ?", card, (short) tier);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO extractions (card_id, tier, ordinal, kind, label, value, span_ref) "
                + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)")) {
            for (Extraction e : rows) {
                bind(ps, card, (short) tier, e.ordinal(), e.kind(), e.label(), e.valueJson(), e.spanRef());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    public List<Extraction> extractions(UUID card) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT tier, ordinal, kind, label, value::text, span_ref FROM extractions WHERE card_id = ? "
                    + "ORDER BY tier, ordinal")) {
                bind(ps, card);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Extraction> out = new ArrayList<>();
                    while (rs.next()) {
                        out.add(new Extraction(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)));
                    }
                    return out;
                }
            }
        });
    }

    /** The Edition's PUBLISHED event (the saga's last step). */
    public static void published(Connection c, UUID card, String actor, String detailJson) throws SQLException {
        exec(c, "INSERT INTO edition_events (card_id, kind, actor, detail) VALUES (?, 'PUBLISHED', ?, ?::jsonb)", card, actor, detailJson);
    }

    /** What the saga's last step must write for readers to see the Edition. */
    public enum Publication {
        /** Never shown yet: PUBLISHED. */
        PUBLISH,
        /** Held, then passed on revalidation: the quarantine is still open, so RELEASED ends it. */
        RELEASE,
        /** A curator released it already: nothing. */
        NONE
    }

    public Publication publication(UUID card) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM edition_events q WHERE q.card_id = ? AND q.kind = 'QUARANTINED' "
                    + "AND NOT EXISTS (SELECT 1 FROM edition_events r WHERE r.card_id = q.card_id AND r.kind = 'RELEASED' AND r.at > q.at)), "
                    + "EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = ? AND e.kind IN ('PUBLISHED','RELEASED'))")) {
                bind(ps, card, card);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getBoolean(1) ? Publication.RELEASE : rs.getBoolean(2) ? Publication.NONE : Publication.PUBLISH;
                }
            }
        });
    }

    /** Who released the Edition from the Hold Shelf and from which hold ({@code [holdId, by]}), if a curator did; the publish step credits them. */
    public Optional<String[]> releasedFromHold(UUID card) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT hold_id::text, resolved_by FROM hold_shelf WHERE card_id = ? AND resolution = 'RELEASED' "
                    + "ORDER BY resolved_at DESC LIMIT 1")) {
                bind(ps, card);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(new String[] {rs.getString(1), rs.getString(2)}) : Optional.empty();
                }
            }
        });
    }

    /**
     * The Edition's RELEASED event, strictly later than its newest quarantine (edition_readable lets a release end only a quarantine before
     * it, and a quarantine and a release at the same instant leave the Edition hidden).
     */
    public static void released(Connection c, UUID card, String actor, String detailJson) throws SQLException {
        exec(c, "INSERT INTO edition_events (card_id, kind, actor, detail, at) VALUES (?, 'RELEASED', ?, ?::jsonb, GREATEST(clock_timestamp(), "
                + "(SELECT max(at) FROM edition_events WHERE card_id = ? AND kind = 'QUARANTINED') + interval '1 microsecond'))", card, actor, detailJson, card);
    }

    /** What the validate step found wrong: why, against which bindings, the canonical report, its SHA-256 and how many results. */
    public record Hold(String reason, String bindingsJson, String reportTtl, String reportSha256, int violations) {
    }

    /**
     * The validate step refused the Edition: in one transaction, the work is closed without a step row (so revalidating can still record
     * one), the acquisition is HELD, the Hold Shelf gets its row and the Edition its QUARANTINED event. Nothing further is queued. Answers the
     * open hold (the one made now, or the one a retry finds); empty when the step had passed already.
     */
    public Optional<UUID> hold(Work work, String node, UUID acquisition, UUID card, Hold h) {
        return tx(c -> {
            int mine;
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'DONE', finished_at = now(), error = NULL "
                    + "WHERE work_id = ? AND state = 'CLAIMED' AND claimed_by = ?")) {
                bind(ps, work.id(), node);
                mine = ps.executeUpdate();
            }
            if (mine != 1) {
                throw new LostClaim(work.id());
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM saga_steps WHERE card_id = ? AND step = 'validate'")) {
                bind(ps, card);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.empty();
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT hold_id FROM hold_shelf WHERE card_id = ? AND resolved_at IS NULL")) {
                bind(ps, card);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.of(rs.getObject(1, UUID.class));
                    }
                }
            }
            UUID id;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO hold_shelf (card_id, reason, bindings, report_ttl, report_sha256, violations) "
                    + "VALUES (?, ?, ?::jsonb, ?, ?, ?) RETURNING hold_id")) {
                bind(ps, card, h.reason(), h.bindingsJson(), h.reportTtl(), h.reportSha256(), h.violations());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    id = rs.getObject(1, UUID.class);
                }
            }
            exec(c, "UPDATE acquisitions SET state = 'HELD' WHERE acquisition_id = ?", acquisition);
            exec(c, "INSERT INTO edition_events (card_id, kind, actor, detail) VALUES (?, 'QUARANTINED', 'dock', ?::jsonb)", card,
                    json("holdId", id, "reason", h.reason(), "reportSha256", h.reportSha256()));
            event(c, acquisition, "{\"step\":\"validate\",\"state\":\"HELD\",\"node\":\"" + node + "\",\"detail\":"
                    + json("holdId", id, "reason", h.reason(), "violations", h.violations(), "reportSha256", h.reportSha256()) + "}");
            event(c, acquisition, json("state", "HELD", "holdId", id));
            return Optional.of(id);
        });
    }

    /** A review an Edition owes: the workflow definition's hash for the hold, and what writes the run and its first task. */
    public record Owed(String definitionSha256, Results run) {
    }

    /** Whether an Edition owes a review, read in the hold's own transaction. */
    public interface Review {
        Optional<Owed> owed(Connection c) throws SQLException;
    }

    /**
     * The review gate (S17 §7), in one transaction: while the claim is this node's, {@code review} says whether the Edition owes one. If not,
     * nothing changes and the answer is false. If so, the claimed work is closed without a step row, the acquisition is HELD, the Hold Shelf
     * gets its REVIEW row and the Edition its QUARANTINED event, and the run and its first task are written. A hold already open is left as it
     * is (only the work is closed). The last approval releases it ({@link PgHoldShelf#approvedByWorkflow}).
     */
    public boolean holdForReview(Work work, String node, UUID acquisition, UUID card, Review review) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM work_queue WHERE work_id = ? AND state = 'CLAIMED' AND claimed_by = ? FOR UPDATE")) {
                bind(ps, work.id(), node);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new LostClaim(work.id());
                    }
                }
            }
            Optional<Owed> owed = review.owed(c);
            if (owed.isEmpty()) {
                return false;
            }
            exec(c, "UPDATE work_queue SET state = 'DONE', finished_at = now(), error = NULL WHERE work_id = ?", work.id());
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM hold_shelf WHERE card_id = ? AND resolved_at IS NULL")) {
                bind(ps, card);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return true;
                    }
                }
            }
            UUID id;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO hold_shelf (card_id, reason, report_sha256) VALUES (?, 'REVIEW', ?) RETURNING hold_id")) {
                bind(ps, card, owed.get().definitionSha256());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    id = rs.getObject(1, UUID.class);
                }
            }
            exec(c, "UPDATE acquisitions SET state = 'HELD' WHERE acquisition_id = ?", acquisition);
            exec(c, "INSERT INTO edition_events (card_id, kind, actor, detail) VALUES (?, 'QUARANTINED', 'dock', ?::jsonb)", card,
                    json("holdId", id, "reason", "REVIEW"));
            event(c, acquisition, "{\"step\":\"review\",\"state\":\"HELD\",\"node\":\"" + node + "\",\"detail\":"
                    + json("holdId", id, "reason", "REVIEW") + "}");
            event(c, acquisition, json("state", "HELD", "holdId", id));
            owed.get().run().write(c);
            return true;
        });
    }

    /** A review's progress on the Edition's acquisition: a state code only, never a sentence. */
    public static void reviewEvent(Connection c, UUID card, String state) throws SQLException {
        exec(c, "INSERT INTO progress_events (stream, body) SELECT 'dock:' || acquisition_id, ?::jsonb FROM acquisitions WHERE card_id = ?",
                json("step", "review", "state", state), card);
    }

    /** A step's recorded detail (JSON), if the step is done. */
    public Optional<String> stepDetail(UUID card, String step) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT detail::text FROM saga_steps WHERE card_id = ? AND step = ?")) {
                bind(ps, card, step);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
                }
            }
        });
    }

    /**
     * Queues an after-publish job for an Edition, in the publishing transaction (so it exists exactly when the Edition is published); it
     * runs later, on any node, and never holds publication back.
     */
    public static void enqueueJob(Connection c, String kind, UUID card) throws SQLException {
        if (KIND.equals(kind)) {
            throw new IllegalArgumentException("a saga step is not a job");
        }
        exec(c, "INSERT INTO work_queue (kind, partition_key, payload) VALUES (?, ?, ?::jsonb)", kind, card.toString(),
                "{\"card\":\"" + card + "\",\"kind\":\"" + kind + "\"}");
        exec(c, "SELECT pg_notify('suci_work', ?)", kind);
    }

    /**
     * Finishes an after-publish job: its results and the closing of its claim in one transaction, only while the claim is still this node's.
     */
    public void jobDone(Work work, String node, Results results) {
        tx(c -> {
            int mine;
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'DONE', finished_at = now(), error = NULL "
                    + "WHERE work_id = ? AND state = 'CLAIMED' AND claimed_by = ?")) {
                bind(ps, work.id(), node);
                mine = ps.executeUpdate();
            }
            if (mine != 1) {
                throw new LostClaim(work.id());
            }
            results.write(c);
            return null;
        });
    }

    /** An after-publish job failed: retried after {@code retryAfter} while attempts remain, otherwise FAILED (the Edition stays published). */
    public void jobFailed(Work work, String node, String error, boolean retry, Duration retryAfter) {
        tx(c -> {
            String reason = error == null ? "failed" : error.length() > 2000 ? error.substring(0, 2000) : error;
            if (retry) {
                exec(c, "UPDATE work_queue SET state = 'READY', claimed_by = NULL, claim_expires = NULL, error = ?, "
                        + "available_at = now() + make_interval(secs => ?) WHERE work_id = ? AND claimed_by = ?", reason, (double) retryAfter.toSeconds(),
                        work.id(), node);
            } else {
                exec(c, "UPDATE work_queue SET state = 'FAILED', finished_at = now(), error = ? WHERE work_id = ?", reason, work.id());
            }
            return null;
        });
    }

    static void enqueue(Connection c, UUID acquisition, UUID card, String step) throws SQLException {
        exec(c, "INSERT INTO work_queue (kind, partition_key, payload) VALUES (?, ?, ?::jsonb)", KIND, card.toString(),
                "{\"acquisition\":\"" + acquisition + "\",\"card\":\"" + card + "\",\"step\":\"" + step + "\"}");
        exec(c, "SELECT pg_notify('suci_work', ?)", KIND);
    }

    static void event(Connection c, UUID acquisition, String bodyJson) throws SQLException {
        exec(c, "INSERT INTO progress_events (stream, body) VALUES (?, ?::jsonb)", "dock:" + acquisition, bodyJson);
    }

    /** A flat JSON object from name, value pairs (strings escaped; numbers as they are). */
    static String json(Object... kv) {
        StringBuilder b = new StringBuilder("{");
        for (int i = 0; i < kv.length; i += 2) {
            if (i > 0) {
                b.append(',');
            }
            b.append('"').append(kv[i]).append("\":");
            Object v = kv[i + 1];
            if (v instanceof Number) {
                b.append(v);
            } else {
                b.append('"');
                for (char ch : String.valueOf(v).toCharArray()) {
                    if (ch == '"' || ch == '\\') {
                        b.append('\\').append(ch);
                    } else if (ch < 0x20) {
                        b.append(String.format("\\u%04x", (int) ch));
                    } else {
                        b.append(ch);
                    }
                }
                b.append('"');
            }
        }
        return b.append('}').toString();
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    static void exec(Connection c, String sql, Object... args) throws SQLException {
        run(c, sql, args);
    }

    private static int run(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            if (sql.startsWith("SELECT")) {
                ps.execute();
                return 0;
            }
            return ps.executeUpdate();
        }
    }

    interface Work2<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T tx(Work2<T> work) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                T out = work.run(c);
                c.commit();
                return out;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Dock storage failed: " + e.getMessage(), e);
        }
    }
}
