// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.cluster.ClusterException;
import com.ash.suci.core.cluster.Lease;
import com.ash.suci.diff.DiffItem;
import com.ash.suci.diff.SemanticDiff;
import com.ash.suci.persistence.OutboxCursor;
import com.ash.suci.persistence.PgCluster;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;

/**
 * Impact Ripple's engine (S16 §3). It never runs inside a publish: the publish transaction does nothing new, so the time to publish cannot
 * follow who depends on the document.
 *
 * <p><b>Following the log</b> ({@link #follow()}, under the {@value #LEASE} lease, one node at a time). Like the S13 shelf matcher it reads
 * {@code publication_log} through {@link OutboxCursor}, below the shared horizon, by position: for each PUBLISHED or RELEASED Edition with an
 * earlier Edition of its Volume that readers could read then, it writes one {@code ripple_runs} row (unique on the card, so following again
 * changes nothing) and one {@code ripple.run} job, in the same fenced transaction as its position. A first Edition makes no run. Withdrawals,
 * quarantines and shreds ripple in S17.
 *
 * <p><b>A run</b> ({@link #runOne()}, any node; the job is claimed, so two nodes never run one at once, and a dead node's claim runs out).
 * It waits for the diff from the previous Edition to the new one (the diff lane's {@code diff.compute}) and for the new Edition's passages;
 * then, outside any transaction, it reads what changed (the diff's CHANGED and REMOVED numbers and triples of the document, never an
 * extractor's), the dependents one hop away ({@link Dependents}), who owns each ({@link VolumeOwners}) and which edges count
 * ({@link Boundary}). An edge that does not count is never stored, audited or shown: it only adds one to the run's withheld count, which
 * ripple.oversee alone reads. Past {@link RippleVocabulary#MAX_EDGES} counted edges the run stops and is truncated. Every task and notice of
 * the run is then written in one short transaction at its end, together with the run's DONE, so a run killed at any point leaves nothing and
 * is run again whole; a half-written run would show its order, which is by node id, hidden ones included. That transaction holds the cards'
 * keys while it checks them: if the source or its previous Edition has been shredded the run fails and writes nothing, and an edge into a
 * shredded dependent is dropped (the schema refuses it too).
 *
 * <p>Threading: {@link #follow()} is synchronized (one cursor position per node); {@link #runOne()} keeps no shared mutable state, each call
 * on its own connections, so any number of threads may run jobs.
 */
public final class RippleMatcher {

    /** The kind of the one work_queue row that holds the matcher's position (never claimed: it is state, not work). */
    public static final String STATE_KIND = "ripple.match";
    /** The lease that lets one node follow the log at a time. */
    public static final String LEASE = "ripple-matcher";
    /** Log rows read in one transaction, and transactions in one {@link #follow()}. */
    static final int LIMIT = 500, MOST_STEPS = 20;
    /** Edges asked of {@link Dependents} at most, hidden ones included; a run that reaches it is truncated. */
    static final int RAW_MOST = 100_000;
    /** Claims of one job at most (waits for the diff and failed attempts together) before its run is given up as FAILED. */
    static final int MOST_ATTEMPTS = 120;
    /** How long a job waits before it is tried again. */
    static final Duration WAIT = Duration.ofSeconds(30);

    static final String NOT_MADE = "The diff this ripple needs was not made.";
    static final String SHREDDED = "An Edition of this ripple was shredded.";
    static final String NOT_WORKED = "The ripple could not be worked out.";
    static final String NO_RUN = "The queued ripple names no run.";

    private static final System.Logger LOG = System.getLogger(RippleMatcher.class.getName());

    /** What one {@link #follow()} did; {@code holder} false when another node holds the lease. */
    public record Follow(boolean holder, int rows, int runs, long position) {
    }

    /** A claimed {@code ripple.run} job. */
    record Claim(long work, String run, int attempts) {
    }

    /** A counted edge and the owner its task is for (null for a pin). */
    record Counted(Edge edge, Owner owner) {
    }

    /** What a run will write: its counted edges in node id order, the withheld count, whether it was truncated, the answers to notify. */
    record Plan(RippleRun run, UUID sourceVolume, List<Counted> counted, int withheld, boolean truncated, List<UUID> answers) {
        Plan {
            counted = List.copyOf(counted);
            answers = List.copyOf(answers);
        }
    }

    /** A run may start: its diff (DONE or TOO_LARGE), and whether the new Edition's passages are there for the notices. */
    private record Ready(UUID diff, boolean passages) {
    }

    private record Row(String kind, UUID card, Instant at) {
    }

    private record State(long workId, long position, OutboxCursor.Pending pending, long token) {
    }

    private final DataSource ds;
    private final Cluster cluster;
    private final String node;
    private final Duration ttl;
    private final Dependents dependents;
    private final Supplier<Boundary> boundaries;
    private final VolumeOwners owners;
    private final int cap;
    private final OutboxCursor<Row> cursor = new OutboxCursor<>("publication_log", "kind, card_id, at",
            rs -> new Row(rs.getString(2), rs.getObject(3, UUID.class), rs.getTimestamp(4).toInstant()));

    /**
     * @param node       this server's node name: the lease holder, the job's claimer, the audit lines' node
     * @param ttl        the lease's and a job claim's life
     * @param boundaries a fresh {@link Boundary} for each run ({@link PgBoundary#forRun()})
     */
    public RippleMatcher(DataSource ds, Cluster cluster, String node, Duration ttl, Dependents dependents, Supplier<Boundary> boundaries, VolumeOwners owners) {
        this(ds, cluster, node, ttl, dependents, boundaries, owners, RippleVocabulary.MAX_EDGES);
    }

    /** With another cap on counted edges (tests). */
    RippleMatcher(DataSource ds, Cluster cluster, String node, Duration ttl, Dependents dependents, Supplier<Boundary> boundaries, VolumeOwners owners, int cap) {
        this.ds = Objects.requireNonNull(ds, "ds");
        this.cluster = cluster;
        this.node = Objects.requireNonNull(node, "node");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        this.dependents = Objects.requireNonNull(dependents, "dependents");
        this.boundaries = Objects.requireNonNull(boundaries, "boundaries");
        this.owners = Objects.requireNonNull(owners, "owners");
        if (cap < 1) {
            throw new IllegalArgumentException("A run counts at least one edge.");
        }
        this.cap = cap;
    }

    // ------------------------------------------------------------------------------------------------------------------------ following

    /** Takes or extends the lease and schedules a run for each new Edition settled in the log since the last call, a batch a transaction. */
    public synchronized Follow follow() {
        Optional<Lease> lease;
        try {
            lease = cluster.acquire(LEASE, node, ttl);
        } catch (ClusterException e) {
            return new Follow(false, 0, 0, 0);
        }
        if (lease.isEmpty()) {
            return new Follow(false, 0, 0, 0);
        }
        int rows = 0, runs = 0;
        long position = 0;
        try {
            for (int i = 0; i < MOST_STEPS; i++) {
                long[] r = step(lease.get());
                rows += (int) r[0];
                runs += (int) r[2];
                position = r[1];
                if (r[0] < LIMIT) {
                    break;
                }
            }
        } catch (ClusterException e) {
            return new Follow(false, rows, runs, position);
        } catch (SQLException e) {
            throw new IllegalStateException("The ripple matcher could not follow the log.", e);
        }
        return new Follow(true, rows, runs, position);
    }

    /** Gives the lease up (a clean stop), so the next node need not wait for it to run out. */
    public void stop() {
        try {
            cluster.acquire(LEASE, node, ttl).ifPresent(cluster::release);
        } catch (RuntimeException ignored) {
            // stopping: the lease runs out by itself
        }
    }

    /** One batch: {rows passed, position after, runs scheduled}. */
    private long[] step(Lease lease) throws SQLException {
        State from;
        OutboxCursor.Step<Row> step;
        // the log is read in autocommit, so a gap's barrier is taken at once
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            from = state(c, false).orElse(null);
            long after = from == null ? start(c) : from.position();
            step = cursor.next(c, after, LIMIT, from == null ? null : from.pending());
            if (from == null) {
                from = new State(0, after, null, 0);
            }
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                PgCluster.fence(c, lease);
                State now = state(c, true).orElse(null);
                if (now != null && now.token() > lease.fencingToken()) {
                    throw new ClusterException("fenced: the ripple matcher was moved with token " + now.token() + ", newer than " + lease.fencingToken());
                }
                if ((now == null && from.workId() != 0) || (now != null && now.position() != from.position())) {
                    c.rollback();   // moved under us: read again next time
                    return new long[] {0, now == null ? 0 : now.position(), 0};
                }
                int runs = 0;
                for (OutboxCursor.Entry<Row> e : step.rows()) {
                    Row r = e.row();
                    if ((r.kind().equals("PUBLISHED") || r.kind().equals("RELEASED")) && r.card() != null && schedule(c, r.card(), r.at(), e.position())) {
                        runs++;
                    }
                }
                long position = step.rows().isEmpty() ? from.position() : step.rows().getLast().position();
                save(c, now, position, step.pending(), lease.fencingToken());
                c.commit();
                return new long[] {step.rows().size(), position, runs};
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    /**
     * The run of a newly readable Edition, from the newest earlier Edition of its Volume that readers could read when it was logged; true when a
     * run was written now (false: a first Edition, or a run already there).
     */
    private static boolean schedule(Connection c, UUID card, Instant at, long position) throws SQLException {
        UUID previous = null;
        try (PreparedStatement ps = c.prepareStatement("SELECT p.card_id FROM catalog_cards n JOIN catalog_cards p ON p.volume_node_id = n.volume_node_id "
                + "AND p.version_num < n.version_num WHERE n.card_id = ? AND edition_readable(p.card_id, ?) ORDER BY p.version_num DESC LIMIT 1")) {
            ps.setObject(1, card);
            ps.setTimestamp(2, Timestamp.from(at));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    previous = rs.getObject(1, UUID.class);
                }
            }
        }
        if (previous == null) {
            return false;
        }
        UUID run = null;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO ripple_runs (card_id, previous_card_id, log_position) VALUES (?, ?, ?) "
                + "ON CONFLICT (card_id) DO NOTHING RETURNING run_id")) {
            ps.setObject(1, card);
            ps.setObject(2, previous);
            ps.setLong(3, position);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    run = rs.getObject(1, UUID.class);
                }
            }
        }
        if (run == null) {
            return false;
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload) VALUES (?, ?, jsonb_build_object('runId', ?::text))")) {
            ps.setString(1, RippleVocabulary.WORK);
            ps.setString(2, card.toString());
            ps.setString(3, run.toString());
            ps.executeUpdate();
        }
        return true;
    }

    /** Where a matcher with no recorded position starts: the log's first row, so nothing logged before its first run is missed. */
    private static long start(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(min(position) - 1, 0) FROM publication_log"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static Optional<State> state(Connection c, boolean lock) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT work_id, (payload ->> 'position')::bigint, (payload -> 'pending' ->> 'position')::bigint, "
                + "(payload -> 'pending' ->> 'seenBy')::bigint, (payload -> 'pending' ->> 'barrier')::bigint, COALESCE((payload ->> 'token')::bigint, 0) "
                + "FROM work_queue WHERE kind = ? ORDER BY work_id LIMIT 1" + (lock ? " FOR UPDATE" : ""))) {
            ps.setString(1, STATE_KIND);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Long pendingAt = (Long) rs.getObject(3);
                OutboxCursor.Pending pending = pendingAt == null ? null
                        : new OutboxCursor.Pending(pendingAt, rs.getLong(4), (Long) rs.getObject(5));
                return Optional.of(new State(rs.getLong(1), rs.getLong(2), pending, rs.getLong(6)));
            }
        }
    }

    private static void save(Connection c, State now, long position, OutboxCursor.Pending pending, long token) throws SQLException {
        StringBuilder p = new StringBuilder("{\"position\":").append(position).append(",\"token\":").append(token);
        if (pending != null) {
            p.append(",\"pending\":{\"position\":").append(pending.position()).append(",\"seenBy\":").append(pending.seenBy());
            if (pending.barrier() != null) {
                p.append(",\"barrier\":").append(pending.barrier().longValue());
            }
            p.append('}');
        }
        p.append('}');
        if (now == null) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload, state) VALUES (?, ?, ?::jsonb, 'READY')")) {
                ps.setString(1, STATE_KIND);
                ps.setString(2, STATE_KIND);
                ps.setString(3, p.toString());
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET payload = ?::jsonb WHERE work_id = ?")) {
                ps.setString(1, p.toString());
                ps.setLong(2, now.workId());
                ps.executeUpdate();
            }
        }
    }

    // ----------------------------------------------------------------------------------------------------------------------------- runs

    /** Claims one due {@code ripple.run} job and works it; false when none was due. */
    public boolean runOne() {
        Claim claim;
        try {
            claim = claim();
        } catch (SQLException e) {
            throw new IllegalStateException("A ripple could not be claimed.", e);
        }
        if (claim == null) {
            return false;
        }
        try {
            work(claim);
        } catch (SQLException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Ripple job {0} failed this time: {1}", claim.work(), e.getClass().getSimpleName());
            try {
                retry(claim);
            } catch (SQLException again) {
                throw new IllegalStateException("A ripple could not be put back on the queue.", again);
            }
        }
        return true;
    }

    private Claim claim() throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'CLAIMED', claimed_by = ?, "
                + "claim_expires = now() + (? * interval '1 second'), attempts = attempts + 1 WHERE work_id = (SELECT work_id FROM work_queue WHERE kind = ? "
                + "AND ((state = 'READY' AND available_at <= now()) OR (state = 'CLAIMED' AND claim_expires < now())) ORDER BY work_id LIMIT 1 "
                + "FOR UPDATE SKIP LOCKED) RETURNING work_id, payload ->> 'runId', attempts")) {
            c.setAutoCommit(true);
            ps.setString(1, node);
            ps.setLong(2, Math.max(1, ttl.toSeconds()));
            ps.setString(3, RippleVocabulary.WORK);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Claim(rs.getLong(1), rs.getString(2), rs.getInt(3)) : null;
            }
        }
    }

    /** Works one claimed job: waits, fails, or plans and commits the run. */
    void work(Claim claim) throws SQLException {
        UUID id = uuid(claim.run());
        RippleRun run;
        Ready ready;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            run = id == null ? null : RippleRuns.byId(c, id);
            if (run == null) {
                finish(c, claim.work(), "FAILED", NO_RUN);
                return;
            }
            if (run.state() == RunState.DONE || run.state() == RunState.FAILED) {
                finish(c, claim.work(), "DONE", null);
                return;
            }
            if (RippleSql.shredded(c, List.of(run.card(), run.previousCard()))) {
                fail(c, run, claim.work(), SHREDDED);
                return;
            }
            ready = ready(c, run);
            if (ready == null) {
                if (claim.attempts() >= MOST_ATTEMPTS) {
                    fail(c, run, claim.work(), NOT_MADE);
                } else {
                    later(c, claim.work(), null);
                }
                return;
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE ripple_runs SET state = 'RUNNING', started_at = COALESCE(started_at, now()), diff_id = ? "
                    + "WHERE run_id = ? AND state IN ('PENDING', 'RUNNING')")) {
                ps.setObject(1, ready.diff());
                ps.setObject(2, run.run());
                ps.executeUpdate();
            }
            run = RippleRuns.byId(c, id);
        }
        commit(plan(run, ready.passages()), claim.work());
    }

    /** The run's diff when it is finished (DONE or TOO_LARGE) and the new Edition's passages are there, or search is off for it; else null. */
    private static Ready ready(Connection c, RippleRun run) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT d.diff_id, d.state, EXISTS (SELECT 1 FROM chunk_state s WHERE s.card_id = cc.card_id), "
                + "search_is_off(cc.volume_node_id) FROM catalog_cards cc LEFT JOIN edition_diffs d ON d.card_a = ? AND d.card_b = cc.card_id AND d.algo = ? "
                + "WHERE cc.card_id = ?")) {
            ps.setObject(1, run.previousCard());
            ps.setString(2, SemanticDiff.ALGO);
            ps.setObject(3, run.card());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                UUID diff = rs.getObject(1, UUID.class);
                String state = rs.getString(2);
                boolean passages = rs.getBoolean(3), off = rs.getBoolean(4);
                if (diff == null || !("DONE".equals(state) || "TOO_LARGE".equals(state)) || !(passages || off)) {
                    return null;
                }
                return new Ready(diff, passages);
            }
        }
    }

    /**
     * Works out what a run will write, outside any transaction: the changed items, the dependents, their owners, which edges count (in node id
     * order, until the cap), and the answers to notify (only when the new Edition's passages are there to compare with).
     */
    Plan plan(RippleRun run, boolean passages) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            UUID source = null;
            try (PreparedStatement ps = c.prepareStatement("SELECT volume_node_id FROM catalog_cards WHERE card_id = ?")) {
                ps.setObject(1, run.card());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        source = rs.getObject(1, UUID.class);
                    }
                }
            }
            List<DiffItem> changed = run.diff() == null ? List.of() : DiffItems.rippling(c, run.diff());
            List<Counted> counted = new ArrayList<>();
            int withheld = 0;
            boolean truncated = false;
            if (!changed.isEmpty()) {
                List<Edge> edges = dependents.of(c, run, changed, RAW_MOST);
                truncated = edges.size() >= RAW_MOST;
                Boundary boundary = boundaries.get();
                for (Edge e : edges) {
                    Owner owner = e.kind() == TaskKind.PIN ? null : owners.now(c, e.node());
                    if (boundary.counts(c, e, owner, run.card())) {
                        if (counted.size() == cap) {
                            truncated = true;
                            break;
                        }
                        counted.add(new Counted(e, owner));
                    } else {
                        withheld++;
                    }
                }
            }
            List<UUID> answers = passages ? AnswerNotices.affected(c, run.previousCard(), run.card()) : List.of();
            return new Plan(run, source, counted, withheld, truncated, answers);
        }
    }

    /**
     * Writes a planned run in one transaction: its tasks (a later ripple replaces an open task's references), its notices, and its DONE with the
     * withheld count; true when it wrote. A run already finished writes nothing; a run whose source or previous Edition was shredded fails.
     */
    boolean commit(Plan p, long work) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                RunState state;
                try (PreparedStatement ps = c.prepareStatement("SELECT state FROM ripple_runs WHERE run_id = ? FOR UPDATE")) {
                    ps.setObject(1, p.run().run());
                    try (ResultSet rs = ps.executeQuery()) {
                        state = rs.next() ? RunState.valueOf(rs.getString(1)) : null;
                    }
                }
                if (state == null || state == RunState.DONE || state == RunState.FAILED) {
                    finish(c, work, "DONE", null);
                    c.commit();
                    return false;
                }
                if (RippleSql.shredded(c, List.of(p.run().card(), p.run().previousCard()))) {
                    failIn(c, p.run(), work, SHREDDED);
                    c.commit();
                    return false;
                }
                Set<UUID> gone = RippleSql.shreddedAmong(c, p.counted().stream().map(k -> k.edge().card()).toList());
                Map<TaskKind, Integer> made = new EnumMap<>(TaskKind.class);
                for (TaskKind k : TaskKind.values()) {
                    made.put(k, 0);
                }
                for (Counted k : p.counted()) {
                    if (gone.contains(k.edge().card())) {
                        continue;                                 // a dependent shredded since it was read: nothing is written about it
                    }
                    task(c, p, k);
                    made.merge(k.edge().kind(), 1, Integer::sum);
                }
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO answer_notices (answer_id, run_id) VALUES (?, ?) ON CONFLICT DO NOTHING")) {
                    for (UUID a : p.answers()) {
                        ps.setObject(1, a);
                        ps.setObject(2, p.run().run());
                        ps.addBatch();
                    }
                    if (!p.answers().isEmpty()) {
                        ps.executeBatch();
                    }
                }
                try (PreparedStatement ps = c.prepareStatement("UPDATE ripple_runs SET state = 'DONE', started_at = COALESCE(started_at, now()), withheld = ?, "
                        + "truncated = ?, finished_at = now() WHERE run_id = ?")) {
                    ps.setInt(1, p.withheld());
                    ps.setBoolean(2, p.truncated());
                    ps.setObject(3, p.run().run());
                    ps.executeUpdate();
                }
                // the run's id, the card and its tasks by kind: never the withheld count, never a dependent's id
                StringBuilder detail = new StringBuilder("{\"run\":\"").append(p.run().run()).append("\",\"card\":\"").append(p.run().card()).append("\",\"tasks\":{");
                for (TaskKind k : TaskKind.values()) {
                    detail.append(k.ordinal() == 0 ? "" : ",").append('"').append(k.code()).append("\":").append(made.get(k));
                }
                detail.append("}}");
                RippleAudit.line(c, node, RippleAudit.SYSTEM, RippleVocabulary.AUDIT_RUN, p.run().card().toString(), "ALLOWED", detail.toString());
                finish(c, work, "DONE", null);
                c.commit();
                return true;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    /** One task: a new one, or the open one of its document, source Volume, kind and Shelf with its references replaced. */
    private static void task(Connection c, Plan p, Counted k) throws SQLException {
        Edge e = k.edge();
        Owner o = e.kind() == TaskKind.PIN ? null : k.owner();
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO tasks (kind, node_id, source_volume, shelf_id, assignee_principal, assignee_group, by_permission, "
                + "source_run, source_card, dependent_card, detail) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb) "
                + "ON CONFLICT (node_id, source_volume, kind, shelf_id) WHERE state = 'OPEN' DO UPDATE SET assignee_principal = EXCLUDED.assignee_principal, "
                + "assignee_group = EXCLUDED.assignee_group, by_permission = EXCLUDED.by_permission, source_run = EXCLUDED.source_run, "
                + "source_card = EXCLUDED.source_card, dependent_card = EXCLUDED.dependent_card, detail = EXCLUDED.detail, replaced_at = now()")) {
            ps.setString(1, e.kind().code());
            ps.setObject(2, e.node());
            ps.setObject(3, p.sourceVolume());
            ps.setObject(4, e.shelf());
            ps.setString(5, o instanceof Owner.Person x ? x.principal() : null);
            ps.setString(6, o instanceof Owner.Group x ? x.group() : null);
            ps.setString(7, o instanceof Owner.Curators ? Owner.Curators.PERMISSION : null);
            ps.setObject(8, p.run().run());
            ps.setObject(9, p.run().card());
            ps.setObject(10, e.card());
            ps.setString(11, TaskDetail.of(p.run().diff(), e).toJson());
            ps.executeUpdate();
        }
    }

    /** The run FAILED and its job FAILED with one sentence, in one transaction of its own. */
    private void fail(Connection c, RippleRun run, long work, String why) throws SQLException {
        boolean auto = c.getAutoCommit();
        c.setAutoCommit(false);
        try {
            failIn(c, run, work, why);
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(auto);
        }
    }

    private void failIn(Connection c, RippleRun run, long work, String why) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE ripple_runs SET state = 'FAILED', started_at = COALESCE(started_at, now()), finished_at = now() "
                + "WHERE run_id = ? AND state NOT IN ('DONE', 'FAILED')")) {
            ps.setObject(1, run.run());
            ps.executeUpdate();
        }
        RippleAudit.line(c, node, RippleAudit.SYSTEM, RippleVocabulary.AUDIT_RUN, run.card().toString(), "FAILED",
                "{\"run\":\"" + run.run() + "\",\"card\":\"" + run.card() + "\"}");
        finish(c, work, "FAILED", why);
    }

    /** A job that failed this time: tried again later, or, past {@link #MOST_ATTEMPTS}, its run given up. */
    private void retry(Claim claim) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            UUID id = uuid(claim.run());
            RippleRun run = id == null ? null : RippleRuns.byId(c, id);
            if (run != null && claim.attempts() >= MOST_ATTEMPTS) {
                fail(c, run, claim.work(), NOT_WORKED);
            } else {
                later(c, claim.work(), NOT_WORKED);
            }
        }
    }

    private static void later(Connection c, long work, String error) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'READY', claimed_by = NULL, claim_expires = NULL, error = ?, "
                + "available_at = now() + (? * interval '1 second') WHERE work_id = ?")) {
            ps.setString(1, error);
            ps.setLong(2, WAIT.toSeconds());
            ps.setLong(3, work);
            ps.executeUpdate();
        }
    }

    private static void finish(Connection c, long work, String state, String error) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = ?, error = ?, claim_expires = NULL, finished_at = now() WHERE work_id = ?")) {
            ps.setString(1, state);
            ps.setString(2, error);
            ps.setLong(3, work);
            ps.executeUpdate();
        }
    }

    private static UUID uuid(String s) {
        try {
            return s == null ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
