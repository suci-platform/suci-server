// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence.epoch;

import com.ash.suci.core.epoch.EpochClock;
import com.ash.suci.persistence.OutboxCursor;
import com.ash.suci.persistence.ReaderSql;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.roaringbitmap.RoaringBitmap;
import org.roaringbitmap.buffer.ImmutableRoaringBitmap;

/**
 * The Editions readers see now, as a Roaring bitmap over {@code catalog_cards.card_no} (Sprint 10, §3): for every document, the Edition
 * the publication rule ({@code ReaderSql}) names now (published or released, not quarantined, superseded or shredded, inside its own and its
 * document's window). It is the same for every reader; a reader's Library Card is applied separately. The Graph Lens and S11 search use it.
 *
 * <p><b>How it stays current.</b> One worker thread reads {@code publication_log} with an {@link OutboxCursor} and recomputes each document a
 * row names, <i>after</i> reading the row; window and effective-date boundaries wait in a priority queue; a full recompute runs every
 * {@code fullEvery} (10 minutes). Notifications on {@code suci_visibility} only wake the worker sooner; it also polls.
 *
 * <p><b>When it may be used.</b> A {@link View} is exact for a statement only when the statement reads the log's head equal to the view's
 * {@link View#applied() applied} position and its {@code now()} before the view's {@link View#validUntil()}: every committed change is then
 * applied, and no time boundary has passed. {@link #usable} checks that, and also that the epoch listener is up (fail closed). Consumers read
 * the head and {@code now()} in the same statement as their own confirm step ({@link #HEAD_AND_NOW} shows the expressions) and use SQL
 * otherwise; nothing here is ever the leak boundary on its own.
 *
 * <p><b>Rules for consumers.</b> {@link #current} answering {@code Optional.empty()}, or {@link #usable} answering false, means "ask SQL": the
 * condition is {@code ReaderSql.publishedNow}, never this bitmap. A bitmap is exact only for the statement whose head and {@code now()}
 * were checked; it must not be combined with rows read in a later snapshot (another statement, another transaction) unless those rows go
 * through the SQL confirm step, which applies the publication rule again at that statement's {@code now()}.
 */
public final class VisibleNow implements AutoCloseable {

    /**
     * One state of the bitmap: {@code cards} are the visible Editions' {@code card_no}; {@code applied} the log position every change up to
     * which is in it; {@code validUntil} the first future boundary (null: none known); {@code ready} false until the first full compute.
     */
    public record View(ImmutableRoaringBitmap cards, long applied, Instant validUntil, Instant computedAt, boolean ready) {
    }

    /** The publication log's head and the database clock, in one statement. */
    public static final String HEAD_AND_NOW = "SELECT COALESCE((SELECT max(position) FROM publication_log), 0), now()";

    static final String FULL = "SELECT v.volume_node_id, cc.card_no FROM (SELECT DISTINCT volume_node_id FROM catalog_cards) v "
            + "JOIN catalog_cards cc ON cc.card_id = " + ReaderSql.editionNow("v.volume_node_id");

    static final String ONE = "SELECT v.vol, (SELECT cc.card_no FROM catalog_cards cc WHERE cc.card_id = " + ReaderSql.editionNow("v.vol") + "), "
            + boundaryOf("v.vol") + ", now() FROM unnest(?::uuid[]) v(vol)";

    /** Every instant after now at which what readers see of the documents could change without a log row: effective and expiry dates, event times. */
    static final String BOUNDARIES = "SELECT vol, min(t) FROM ("
            + "SELECT cc.volume_node_id vol, t FROM catalog_cards cc, LATERAL (VALUES (cc.effective_at), (cc.expires_at), (cc.committed_at)) x(t) WHERE t > now() "
            + "UNION ALL SELECT w.volume_node_id, t FROM volume_windows w, LATERAL (VALUES (w.effective_at), (w.expires_at), (w.tx_from), (w.tx_to)) x(t) "
            + "WHERE (w.tx_to IS NULL OR w.tx_to > now()) AND t > now() "
            + "UNION ALL SELECT cc.volume_node_id, e.at FROM edition_events e JOIN catalog_cards cc ON cc.card_id = e.card_id WHERE e.at > now()"
            + ") b GROUP BY vol";

    private static final System.Logger LOG = System.getLogger(VisibleNow.class.getName());
    private static final int BATCH = 1_000;

    private final DataSource ds;
    private final EpochClock clock;
    private final Duration fullEvery;
    private final Duration poll;
    private final OutboxCursor<UUID> cursor = new OutboxCursor<>("publication_log", "volume_node_id", rs -> (UUID) rs.getObject(2));
    private final Map<UUID, Integer> shown = new HashMap<>();
    private final RoaringBitmap bits = new RoaringBitmap();
    private final PriorityQueue<Due> due = new PriorityQueue<>();
    private final Object wake = new Object();
    private volatile View view = new View(new RoaringBitmap().toMutableRoaringBitmap(), -1, null, Instant.EPOCH, false);
    private volatile boolean running;
    private boolean woken;
    private long applied;
    private Instant lastFull;
    private Instant computedAt = Instant.EPOCH;
    private boolean modified = true;
    private boolean failing;
    /** Rounds that failed and forced a full recompute (tests). */
    volatile long failedRounds;
    private Thread thread;

    private record Due(Instant at, UUID volume) implements Comparable<Due> {
        @Override
        public int compareTo(Due o) {
            return at.compareTo(o.at);
        }
    }

    public VisibleNow(DataSource ds, EpochClock clock, Duration fullEvery, Duration poll) {
        this.ds = ds;
        this.clock = clock;
        this.fullEvery = fullEvery;
        this.poll = poll;
        if (clock instanceof PgEpochClock pg) {
            pg.onVisibility(this::wake);
        }
    }

    /** With the contract's figures: a full recompute every 10 minutes, a poll every second. */
    public VisibleNow(DataSource ds, EpochClock clock) {
        this(ds, clock, Duration.ofMinutes(10), Duration.ofSeconds(1));
    }

    public synchronized VisibleNow start() {
        if (thread == null) {
            running = true;
            thread = Thread.ofPlatform().daemon().name("suci-visible-now").start(this::run);
        }
        return this;
    }

    /** The current state (immutable). */
    public View view() {
        return view;
    }

    /** True when {@code v} is exactly what the database shows readers at a statement that read {@code head} and {@code dbNow}. */
    public boolean usable(View v, long head, Instant dbNow) {
        return v.ready() && clock.listening() && v.applied() == head && (v.validUntil() == null || dbNow.isBefore(v.validUntil()));
    }

    /** The current bitmap if it is exact at a statement run now on {@code c}; empty when the caller must ask SQL. */
    public Optional<ImmutableRoaringBitmap> current(Connection c) throws SQLException {
        View v = view;
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(HEAD_AND_NOW)) {
            rs.next();
            return usable(v, rs.getLong(1), rs.getObject(2, OffsetDateTime.class).toInstant()) ? Optional.of(v.cards()) : Optional.empty();
        }
    }

    /** Wakes the worker (a notification arrived). */
    public void wake() {
        synchronized (wake) {
            woken = true;
            wake.notifyAll();
        }
    }

    @Override
    public void close() {
        Thread t;
        synchronized (this) {
            running = false;
            t = thread;
            thread = null;
        }
        wake();
        if (t != null) {
            // at shutdown the database may already be gone and the worker waiting for a connection: interrupt it rather than wait
            t.interrupt();
            try {
                t.join(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void run() {
        while (running) {
            long waitMs = poll.toMillis();
            try {
                waitMs = Math.min(waitMs, step());
                failing = false;
            } catch (SQLException | RuntimeException e) {
                if (!failing && running) {                             // once per outage, not once per poll
                    LOG.log(System.Logger.Level.WARNING, "VisibleNow could not catch up; readers use SQL meanwhile: " + e.getMessage());
                }
                failing = true;
            }
            synchronized (wake) {
                if (!woken && running && waitMs > 0) {
                    try {
                        wake.wait(waitMs);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                woken = false;
            }
        }
    }

    /**
     * One round: catch up with the log, then with the clock, then publish. Returns how long the worker may sleep. A round that fails has
     * already taken due boundaries off the queue and may have changed some documents' bits, so the next round starts from a full recompute,
     * which rebuilds the bits, the documents and the queue together; until then the view published last stays, and it is unusable past its
     * own boundary.
     */
    long step() throws SQLException {
        try {
            return round();
        } catch (SQLException | RuntimeException e) {
            lastFull = null;
            failedRounds++;
            throw e;
        }
    }

    private long round() throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            if (lastFull == null) {
                // first move the cursor past everything already committed, then compute everything: the compute comes after the rows
                for (List<OutboxCursor.Entry<UUID>> rows = cursor.next(c, applied, 10_000); !rows.isEmpty(); rows = cursor.next(c, applied, 10_000)) {
                    applied = rows.getLast().position();
                }
                full(c);
            } else {
                Set<UUID> changed = new HashSet<>();
                long upTo = applied;
                for (List<OutboxCursor.Entry<UUID>> rows = cursor.next(c, upTo, BATCH); !rows.isEmpty(); rows = cursor.next(c, upTo, BATCH)) {
                    for (OutboxCursor.Entry<UUID> r : rows) {
                        if (r.row() != null) {                  // a later kind that names no document (S12)
                            changed.add(r.row());
                        }
                    }
                    upTo = rows.getLast().position();
                }
                Instant now = dbNow(c);
                if (now.isAfter(lastFull.plus(fullEvery))) {
                    applied = upTo;
                    full(c);
                } else {
                    while (!due.isEmpty() && !due.peek().at().isAfter(now)) {
                        changed.add(due.poll().volume());
                    }
                    if (!changed.isEmpty()) {
                        some(c, changed);
                    }
                    applied = upTo;
                }
            }
            Instant next = due.isEmpty() ? null : due.peek().at();
            // a copy only when the bits moved: at 10M Editions the bitmap is megabytes
            view = new View(modified ? bits.toMutableRoaringBitmap() : view.cards(), applied, next, computedAt, true);
            modified = false;
            return next == null ? poll.toMillis() : Math.max(1, Duration.between(computedAt, next).toMillis() + 1);
        }
    }

    private void full(Connection c) throws SQLException {
        boolean auto = c.getAutoCommit();
        c.setAutoCommit(false);
        try {
            try (Statement st = c.createStatement()) {
                st.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
            }
            Instant now = dbNow(c);
            Map<UUID, Integer> next = new HashMap<>();
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(FULL)) {
                while (rs.next()) {
                    next.put((UUID) rs.getObject(1), cardNo(rs.getLong(2)));
                }
            }
            PriorityQueue<Due> q = new PriorityQueue<>();
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(BOUNDARIES)) {
                while (rs.next()) {
                    q.add(new Due(rs.getObject(2, OffsetDateTime.class).toInstant(), (UUID) rs.getObject(1)));
                }
            }
            c.commit();
            shown.clear();
            shown.putAll(next);
            bits.clear();
            next.values().forEach(bits::add);
            due.clear();
            due.addAll(q);
            lastFull = now;
            computedAt = now;
            modified = true;
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(auto);
        }
    }

    private void some(Connection c, Set<UUID> volumes) throws SQLException {
        List<UUID> all = new ArrayList<>(volumes);
        Instant at = null;
        for (int from = 0; from < all.size(); from += BATCH) {
            List<UUID> part = all.subList(from, Math.min(all.size(), from + BATCH));
            try (PreparedStatement ps = c.prepareStatement(ONE)) {
                ps.setArray(1, c.createArrayOf("uuid", part.toArray()));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        UUID vol = (UUID) rs.getObject(1);
                        long no = rs.getLong(2);
                        Integer old = no == 0 && rs.wasNull() ? shown.remove(vol) : shown.put(vol, cardNo(no));
                        if (old != null) {
                            bits.remove(old);
                        }
                        Integer now = shown.get(vol);
                        if (now != null) {
                            bits.add(now);
                        }
                        OffsetDateTime b = rs.getObject(3, OffsetDateTime.class);
                        if (b != null) {
                            due.add(new Due(b.toInstant(), vol));
                        }
                        at = rs.getObject(4, OffsetDateTime.class).toInstant();
                    }
                }
            }
        }
        if (at != null) {
            computedAt = at;
        }
        modified = true;
    }

    private static String boundaryOf(String vol) {
        return "(SELECT min(t) FROM ("
                + "SELECT t FROM catalog_cards cc, LATERAL (VALUES (cc.effective_at), (cc.expires_at), (cc.committed_at)) x(t) WHERE cc.volume_node_id = " + vol + " AND t > now() "
                + "UNION ALL SELECT t FROM volume_windows w, LATERAL (VALUES (w.effective_at), (w.expires_at), (w.tx_from), (w.tx_to)) x(t) "
                + "WHERE w.volume_node_id = " + vol + " AND (w.tx_to IS NULL OR w.tx_to > now()) AND t > now() "
                + "UNION ALL SELECT e.at FROM edition_events e JOIN catalog_cards cc ON cc.card_id = e.card_id WHERE cc.volume_node_id = " + vol + " AND e.at > now()"
                + ") b)";
    }

    private static int cardNo(long no) {
        if (no <= 0 || no > Integer.MAX_VALUE) {
            throw new IllegalStateException("card number " + no + " is outside what VisibleNow holds");
        }
        return (int) no;
    }

    private static Instant dbNow(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT now()")) {
            rs.next();
            return rs.getObject(1, OffsetDateTime.class).toInstant();
        }
    }
}
