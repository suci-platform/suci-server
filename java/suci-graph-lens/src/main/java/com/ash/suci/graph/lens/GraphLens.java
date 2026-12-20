// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.lens;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.epoch.EpochClock;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.LensRouter;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.persistence.Epochs;
import com.ash.suci.persistence.OutboxCursor;
import com.ash.suci.persistence.epoch.EpochCache;
import com.ash.suci.persistence.epoch.PgEpochClock;
import com.ash.suci.persistence.epoch.VisibleNow;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import javax.sql.DataSource;
import org.roaringbitmap.RoaringBitmap;
import org.roaringbitmap.buffer.ImmutableRoaringBitmap;

/**
 * The Graph Lens (Sprint 10, §4; off by default): an in-memory copy of the object edges that answers the explorer's edge reads.
 *
 * <ul>
 *   <li><b>Build.</b> In the background at start: the outbox cursor is moved past every committed row, then the edges are copied in one
 *       exported snapshot ({@link SnapshotLoader}) and laid out ({@link Snapshot}). A change of the {@code graph-bulk} epoch (the bulk
 *       loader, a node move) rebuilds it whole; until then the Lens does not answer.</li>
 *   <li><b>Updates.</b> The {@link OutboxCursor} names the graphs that changed; each is reloaded whole into an overlay, and the graph's
 *       older copy is only masked (a DROP clears a bit). Once the overlay passes {@code compactRatio} of the snapshot it is folded into a
 *       new one. What readers see now comes from {@link VisibleNow}.</li>
 *   <li><b>Scope.</b> The path cover (each allowed or denied subtree is one run of graph numbers) with the tier and KG selectors, cached
 *       per epoch in an {@link EpochCache}; then the card of each graph against {@code VisibleNow}.</li>
 *   <li><b>Memory.</b> Above {@code maxMemoryMb} the Lens drops what it holds, disables itself and says so in {@link #health()}.</li>
 * </ul>
 *
 * <p>Nothing here is the leak boundary: every answer names the graphs it used and the positions it had applied, and the caller confirms
 * them in one SQL statement, running the query in SQL if anything does not hold. Whether the Lens answers depends on the plan's shape and
 * on the Lens's own state, never on the data.
 */
public final class GraphLens implements LensRouter, AutoCloseable {

    public enum State { BUILDING, READY, REBUILDING, DISABLED_MEMORY, FAILED, CLOSED }

    private static final System.Logger LOG = System.getLogger(GraphLens.class.getName());
    private static final int BATCH = 1_000;

    private final DataSource ds;
    private final EpochClock clock;
    private final VisibleNow visible;
    private final LensOptions opt;
    private final SnapshotLoader loader;
    private final EpochCache<CoverKey, ImmutableRoaringBitmap> covers;
    private final OutboxCursor<String> cursor = new OutboxCursor<>("graph_outbox", "graph_iri", rs -> rs.getString(2));
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Object wake = new Object();

    // the state readers see, changed under the write lock (base is also read without it, then checked again under it)
    private volatile Snapshot base;
    private Overlay ov;
    private long applied;

    private volatile State state = State.BUILDING;
    private volatile String reason;
    private volatile long caughtUpNanos;
    private volatile boolean rebuild = true;
    private volatile boolean running;
    private volatile long lastBuildMs, lastBuildEdges, lastBuildBytes;
    private boolean woken;
    private Thread worker;
    private final AtomicLong builds = new AtomicLong(), compactions = new AtomicLong(), answered = new AtomicLong(), declined = new AtomicLong();

    public GraphLens(DataSource ds, EpochClock clock, VisibleNow visible, LensOptions options) {
        this.ds = ds;
        this.clock = clock;
        this.visible = visible;
        this.opt = options;
        this.loader = new SnapshotLoader(ds, options.buildThreads());
        this.covers = new EpochCache<>("lens-path-cover", clock, Set.of(Epochs.GRAPH_BULK, Epochs.LIBRARY_CARD_SCOPE), 1024);
        clock.onBump(epoch -> {
            if (Epochs.GRAPH_BULK.equals(epoch) || PgEpochClock.ALL.equals(epoch)) {
                rebuild = true;
                wake();
            }
        });
    }

    public synchronized GraphLens start() {
        if (worker == null) {
            running = true;
            worker = Thread.ofPlatform().daemon().name("suci-graph-lens").start(this::run);
        }
        return this;
    }

    public State state() {
        return state;
    }

    // ------------------------------------------------------------------------------------------------------------------------- route

    @Override
    public Optional<Answer> route(QueryPlan plan, GraphScope scope, QueryLimits limits, long readYourWrites) {
        Optional<LensPlans.Edges> shape = LensPlans.match(plan);
        if (shape.isEmpty() || scope == null || !(scope.rule() instanceof GraphScope.Rule.Subtrees rule) || state != State.READY || !clock.listening()) {
            declined.incrementAndGet();
            return Optional.empty();
        }
        VisibleNow.View view = visible.view();
        Snapshot b = base;
        if (!view.ready() || b == null) {
            declined.incrementAndGet();
            return Optional.empty();
        }
        // the path cover is computed outside the lock (it reads the epochs once); it is for this snapshot only
        ImmutableRoaringBitmap cover;
        try {
            cover = covers.get(CoverKey.of(b.generation, rule), r -> new EpochCache.Computed<>(cover(b, rule), null));
        } catch (RuntimeException e) {
            declined.incrementAndGet();               // the epochs could not be read: SQL answers, as it does whenever the Lens cannot
            return Optional.empty();
        }
        lock.readLock().lock();
        try {
            if (base != b || state != State.READY || applied < readYourWrites || System.nanoTime() - caughtUpNanos > opt.maxLag().toNanos()
                    || caughtUpNanos == 0) {
                declined.incrementAndGet();
                return Optional.empty();
            }
            Answer a = new Query(b, ov, rule, cover, view.cards()).edges(shape.get(), limits, applied, view);
            answered.incrementAndGet();
            return Optional.of(a);
        } finally {
            lock.readLock().unlock();
        }
    }

    /** The subtrees of the rule as runs of graph numbers, minus the denied runs, then the tier and KG selectors. */
    static ImmutableRoaringBitmap cover(Snapshot b, GraphScope.Rule.Subtrees rule) {
        RoaringBitmap c = new RoaringBitmap();
        for (CallNumber a : rule.allowed()) {
            int[] r = range(b.graphs, GraphInfo.labels(a));
            c.add((long) r[0], (long) r[1]);
        }
        for (CallNumber d : rule.denied()) {
            int[] r = range(b.graphs, GraphInfo.labels(d));
            c.remove((long) r[0], (long) r[1]);
        }
        Set<String> kgs = kgs(rule);
        RoaringBitmap out = new RoaringBitmap();
        c.forEach((int g) -> {
            if (b.graphs[g].selected(rule.tiers(), kgs)) {
                out.add(g);
            }
        });
        out.runOptimize();
        return out.toMutableRoaringBitmap();
    }

    /** [first, end) of the graphs placed at {@code node} or below: one run, by the snapshot's order. */
    static int[] range(GraphInfo[] graphs, String[] node) {
        int lo = 0, hi = graphs.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (GraphInfo.comparePaths(graphs[mid].path(), node) < 0) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        int first = lo;
        hi = graphs.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (graphs[mid].under(node)) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return new int[] {first, lo};
    }

    private static Set<String> kgs(GraphScope.Rule.Subtrees rule) {
        if (rule.kgs() == null) {
            return null;
        }
        Set<String> out = new java.util.HashSet<>();
        rule.kgs().forEach(k -> out.add(k.value()));
        return out;
    }

    record CoverKey(long generation, List<String> allowed, List<String> denied, List<GraphTier> tiers, List<String> kgs) {
        static CoverKey of(long generation, GraphScope.Rule.Subtrees r) {
            return new CoverKey(generation, r.allowed().stream().map(CallNumber::ltree).sorted().toList(), r.denied().stream().map(CallNumber::ltree).sorted().toList(),
                    r.tiers().stream().sorted().toList(), r.kgs() == null ? null : r.kgs().stream().map(Term.Iri::value).sorted().toList());
        }
    }

    /** One evaluation, under the read lock. */
    private static final class Query {
        final Snapshot b;
        final Overlay ov;
        final ImmutableRoaringBitmap cover, cards;
        final List<String[]> allowed = new ArrayList<>(), denied = new ArrayList<>();
        final GraphScope.Rule.Subtrees rule;
        final Set<String> kgs;
        final Map<Integer, Boolean> extra = new HashMap<>();

        Query(Snapshot b, Overlay ov, GraphScope.Rule.Subtrees rule, ImmutableRoaringBitmap cover, ImmutableRoaringBitmap cards) {
            this.b = b;
            this.ov = ov;
            this.rule = rule;
            this.cover = cover;
            this.cards = cards;
            this.kgs = kgs(rule);
            rule.allowed().forEach(a -> allowed.add(GraphInfo.labels(a)));
            rule.denied().forEach(d -> denied.add(GraphInfo.labels(d)));
        }

        boolean admitted(int g) {
            if (ov.masked.contains(g)) {
                return false;
            }
            if (g < b.graphs.length) {
                return cover.contains(g) && b.graphs[g].publishedIn(cards);
            }
            return extra.computeIfAbsent(g, k -> {
                GraphInfo gi = ov.graphs.get(k - b.graphs.length);
                return gi.placed(allowed, denied) && gi.selected(rule.tiers(), kgs) && gi.publishedIn(cards);
            });
        }

        int compare(int x, int y) {
            if (x < b.vertices && y < b.vertices) {
                return Integer.compare(x, y);
            }
            return Mem.compare(ov.bytes(b, x), ov.bytes(b, y));
        }

        Answer edges(LensPlans.Edges e, QueryLimits limits, long outboxApplied, VisibleNow.View view) {
            List<Integer> anchors = new ArrayList<>();
            Set<Integer> seen = new java.util.HashSet<>();
            for (Term.Iri n : e.nodes()) {
                int v = ov.vertex(b, n.value().getBytes(StandardCharsets.UTF_8));
                if (v >= 0 && seen.add(v)) {
                    anchors.add(v);
                }
            }
            anchors.sort(this::compare);
            Set<Integer> skip = new java.util.HashSet<>();
            for (String s : LensPlans.skipped()) {
                int v = ov.vertex(b, s.getBytes(StandardCharsets.UTF_8));
                if (v >= 0) {
                    skip.add(v);
                }
            }
            long want = e.offset() + e.limit();
            List<int[]> rows = new ArrayList<>();
            long skipped = 0;
            for (int a : anchors) {
                if (rows.size() + skipped >= want) {
                    break;
                }
                List<int[]> cand = new ArrayList<>();
                if (a < b.vertices) {
                    var off = e.out() ? b.fOff : b.rOff;
                    var pred = e.out() ? b.fPred : b.rPred;
                    var end = e.out() ? b.fDst : b.rSrc;
                    var graph = e.out() ? b.fGraph : b.rGraph;
                    for (long k = Mem.l(off, a), to = Mem.l(off, a + 1); k < to; k++) {
                        int p = Mem.i(pred, k);
                        if (skip.contains(p)) {
                            continue;
                        }
                        int g = Mem.i(graph, k);
                        if (admitted(g)) {
                            cand.add(new int[] {p, Mem.i(end, k), g});
                        }
                    }
                }
                Overlay.IntList more = (e.out() ? ov.fwd : ov.rev).get(a);
                if (more != null) {
                    for (int k = 0; k < more.n; k += 3) {
                        int p = more.a[k], x = more.a[k + 1], g = more.a[k + 2];
                        if (!skip.contains(p) && admitted(g)) {
                            cand.add(new int[] {p, x, g});
                        }
                    }
                    cand.sort((u, w) -> {
                        int c = compare(u[0], w[0]);
                        if (c != 0) {
                            return c;
                        }
                        c = compare(u[1], w[1]);
                        return c != 0 ? c : Integer.compare(u[2], w[2]);
                    });
                }
                int[] last = null;
                for (int[] c : cand) {
                    if (last != null && last[0] == c[0] && last[1] == c[1]) {
                        continue;                       // DISTINCT: one row per (predicate, other end), from its first admitted graph
                    }
                    last = c;
                    if (rows.size() + skipped >= want) {
                        break;
                    }
                    if (skipped < e.offset()) {
                        skipped++;
                        continue;
                    }
                    rows.add(new int[] {a, c[0], c[1], c[2]});
                }
            }
            // every row read counts, also one past the caller's cap: the truncated flag is said from it
            Set<Term.Iri> used = new LinkedHashSet<>();
            Set<Integer> graphsRead = new java.util.HashSet<>();
            for (int[] r : rows) {
                if (graphsRead.add(r[3])) {
                    used.add(new Term.Iri(r[3] < b.graphs.length ? b.graphs[r[3]].iri() : ov.graphs.get(r[3] - b.graphs.length).iri()));
                }
            }
            boolean truncated = false;
            long max = Math.max(0, limits == null ? QueryLimits.DEFAULT.maxRows() : limits.maxRows());
            if (rows.size() > max) {
                rows = rows.subList(0, (int) max);
                truncated = true;
            }
            List<Map<String, Term>> out = new ArrayList<>(rows.size());
            Map<Integer, Term.Iri> iris = new HashMap<>();
            for (int[] r : rows) {
                Map<String, Term> m = new HashMap<>();
                m.put("n", iris.computeIfAbsent(r[0], v -> new Term.Iri(ov.iri(b, v))));
                m.put("p", iris.computeIfAbsent(r[1], v -> new Term.Iri(ov.iri(b, v))));
                m.put("x", iris.computeIfAbsent(r[2], v -> new Term.Iri(ov.iri(b, v))));
                out.add(m);
            }
            return new Answer(out, truncated, used, outboxApplied, view.applied(), view.validUntil(), b.bulkEpoch);
        }
    }

    // ----------------------------------------------------------------------------------------------------------------------- overlay

    /** The graphs reloaded since the snapshot, on the heap; changed only by the worker, under the write lock. */
    static final class Overlay {
        static final class IntList {
            int[] a = new int[6];
            int n;

            void add(int x, int y, int z) {
                if (n + 3 > a.length) {
                    a = Arrays.copyOf(a, a.length * 2);
                }
                a[n++] = x;
                a[n++] = y;
                a[n++] = z;
            }
        }

        final RoaringBitmap masked = new RoaringBitmap();
        final List<GraphInfo> graphs = new ArrayList<>();
        /** A graph's number now, when it differs from the snapshot's; -1: gone. */
        final Map<String, Integer> graphByIri = new HashMap<>();
        final Map<String, Integer> vertexByIri = new HashMap<>();
        final List<byte[]> vertexBytes = new ArrayList<>();
        final Map<Integer, IntList> fwd = new HashMap<>(), rev = new HashMap<>();
        long edges;
        long vertexBytesTotal;
        int maskedBase;

        int vertex(Snapshot b, byte[] utf8) {
            int v = b.vertex(utf8);
            if (v >= 0) {
                return v;
            }
            Integer o = vertexByIri.get(new String(utf8, StandardCharsets.UTF_8));
            return o == null ? -1 : o;
        }

        int vertexOrAdd(Snapshot b, String iri) {
            byte[] utf8 = iri.getBytes(StandardCharsets.UTF_8);
            int v = vertex(b, utf8);
            if (v >= 0) {
                return v;
            }
            int n = b.vertices + vertexBytes.size();
            vertexBytes.add(utf8);
            vertexBytesTotal += utf8.length;
            vertexByIri.put(iri, n);
            return n;
        }

        byte[] bytes(Snapshot b, int v) {
            return v < b.vertices ? b.bytes(v) : vertexBytes.get(v - b.vertices);
        }

        String iri(Snapshot b, int v) {
            return v < b.vertices ? b.iri(v) : new String(vertexBytes.get(v - b.vertices), StandardCharsets.UTF_8);
        }

        Integer graph(Snapshot b, String iri) {
            Integer o = graphByIri.get(iri);
            return o != null ? o : b.graphByIri.get(iri);
        }

        /** What the overlay holds on the heap, roughly: an edge twice (array slot, map share), an IRI its text and its map entry. */
        long bytes() {
            return edges * 2 * 16 + vertexBytes.size() * 96L + vertexBytesTotal + graphs.size() * 160L;
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------ worker

    private void run() {
        while (running) {
            long waitMs = opt.poll().toMillis();
            try {
                State s = state;
                if (s == State.DISABLED_MEMORY || s == State.CLOSED) {
                    waitMs = 1_000;
                } else if (rebuild) {
                    build();
                    waitMs = 0;
                } else if (round()) {
                    waitMs = 0;
                }
            } catch (Exception e) {
                if (running) {
                    LOG.log(System.Logger.Level.WARNING, "The Graph Lens could not catch up; SQL answers meanwhile: " + e.getMessage());
                    reason = "error: " + e.getClass().getSimpleName();
                    if (base == null) {
                        state = State.FAILED;
                    }
                    rebuild = true;                     // whatever happened, start again from a fresh snapshot
                    waitMs = 2_000;
                }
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

    public void wake() {
        synchronized (wake) {
            woken = true;
            wake.notifyAll();
        }
    }

    /** A full build: the cursor first, then the copy, then the swap. */
    private void build() throws Exception {
        rebuild = false;
        if (base != null) {
            state = State.REBUILDING;
        }
        long start = System.nanoTime();
        long upTo;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            upTo = applied;
            for (var rows = cursor.next(c, upTo, 10_000); !rows.isEmpty(); rows = cursor.next(c, upTo, 10_000)) {
                upTo = rows.getLast().position();
            }
        }
        long max = opt.maxMemoryMb() * 1024 * 1024;
        SnapshotLoader.Loaded loaded;
        try {
            loaded = loader.load(max);
        } catch (SnapshotLoader.TooLarge t) {
            disable("estimated " + t.estimate / (1024 * 1024) + " MB is above the ceiling of " + opt.maxMemoryMb() + " MB");
            return;
        }
        Snapshot nb;
        try (Staging st = loaded.staging()) {
            long generation = base == null ? 1 : base.generation + 1;
            nb = Snapshot.build(generation, loaded.bulkEpoch(), st);
        }
        if (nb.bytes() > max) {
            disable(nb.bytes() / (1024 * 1024) + " MB is above the ceiling of " + opt.maxMemoryMb() + " MB");
            return;
        }
        lock.writeLock().lock();
        try {
            base = nb;
            ov = new Overlay();
            applied = upTo;
            caughtUpNanos = 0;                       // not current until the next round reads an empty outbox
            state = rebuild ? State.REBUILDING : State.READY;
            reason = null;
        } finally {
            lock.writeLock().unlock();
        }
        lastBuildMs = (System.nanoTime() - start) / 1_000_000;
        lastBuildEdges = nb.edges;
        lastBuildBytes = nb.bytes();
        builds.incrementAndGet();
        LOG.log(System.Logger.Level.INFO, "Graph Lens built: " + nb.vertices + " IRIs, " + nb.edges + " edges, " + nb.graphs.length + " graphs, "
                + nb.bytes() / (1024 * 1024) + " MB in " + lastBuildMs + " ms");
    }

    /** Reads the outbox once; true when there may be more to read at once. */
    private boolean round() throws SQLException {
        Snapshot b = base;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT epoch FROM cache_epochs WHERE cache_name = 'graph-bulk'")) {
                rs.next();
                if (rs.getLong(1) != b.bulkEpoch) {
                    rebuild = true;                    // a notification is only a hint: the epoch read here decides
                    state = State.REBUILDING;
                    return true;
                }
            }
            long t0 = System.nanoTime();
            List<OutboxCursor.Entry<String>> rows = cursor.next(c, applied, BATCH);
            if (rows.isEmpty()) {
                if (cursor.waitingAt() == null) {
                    caughtUpNanos = t0;              // nothing settled is left to apply (a gap being waited out is not caught up)
                }
                return false;
            }
            Set<String> iris = new TreeSet<>();
            rows.forEach(r -> iris.add(r.row()));
            Reloaded r = reload(c, iris);
            lock.writeLock().lock();
            try {
                apply(b, ov, iris, r);
                applied = rows.getLast().position();
                if (rows.size() < BATCH && cursor.waitingAt() == null) {
                    caughtUpNanos = t0;              // everything settled when the read began is now applied
                }
            } finally {
                lock.writeLock().unlock();
            }
            long max = opt.maxMemoryMb() * 1024 * 1024;
            if (b.bytes() + ov.bytes() > max) {
                disable((b.bytes() + ov.bytes()) / (1024 * 1024) + " MB with the overlay is above the ceiling of " + opt.maxMemoryMb() + " MB");
                return false;
            }
            if (ov.edges > Math.max(opt.compactFloor(), opt.compactRatio() * b.edges)
                    || (ov.maskedBase > opt.compactRatio() * b.graphs.length && ov.maskedBase > 100)) {
                compact();
            }
            return true;
        }
    }

    private record Reloaded(Map<String, GraphInfo> graphs, List<Object[]> quads) {
    }

    /** The changed graphs as they are now, in one snapshot: their rows and their object edges. */
    private static Reloaded reload(Connection c, Set<String> iris) throws SQLException {
        boolean auto = c.getAutoCommit();
        c.setAutoCommit(false);
        try {
            try (Statement st = c.createStatement()) {
                st.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
            }
            Map<String, GraphInfo> graphs = new HashMap<>();
            Map<Long, String> live = new HashMap<>();
            Array arr = c.createArrayOf("text", iris.toArray());
            try (PreparedStatement ps = c.prepareStatement(SnapshotLoader.GRAPHS + " WHERE g.iri = ANY(?)")) {
                ps.setArray(1, arr);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (!rs.getBoolean(7)) {
                            GraphInfo g = SnapshotLoader.graph(rs);
                            graphs.put(g.iri(), g);
                            live.put(g.graphId(), g.iri());
                        }
                    }
                }
            }
            List<Object[]> quads = new ArrayList<>();
            if (!live.isEmpty()) {
                try (PreparedStatement ps = c.prepareStatement("SELECT q.g, ts.lexical, tp.lexical, tob.lexical FROM rdf_quads q "
                        + "JOIN rdf_terms ts ON ts.term_id = q.s JOIN rdf_terms tp ON tp.term_id = q.p JOIN rdf_terms tob ON tob.term_id = q.o "
                        + "WHERE q.g = ANY(?) AND q.tx_to IS NULL AND ts.kind = 1 AND tob.kind = 1")) {
                    ps.setArray(1, c.createArrayOf("bigint", live.keySet().toArray()));
                    ps.setFetchSize(10_000);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            quads.add(new Object[] {live.get(rs.getLong(1)), rs.getString(2), rs.getString(3), rs.getString(4)});
                        }
                    }
                }
            }
            c.commit();
            return new Reloaded(graphs, quads);
        } finally {
            c.rollback();
            c.setAutoCommit(auto);
        }
    }

    private static void apply(Snapshot b, Overlay ov, Set<String> iris, Reloaded r) {
        Map<String, Integer> now = new HashMap<>();
        for (String iri : iris) {
            Integer old = ov.graph(b, iri);
            if (old != null && old >= 0 && !ov.masked.contains(old)) {
                ov.masked.add(old);
                if (old < b.graphs.length) {
                    ov.maskedBase++;
                }
            }
            GraphInfo g = r.graphs().get(iri);
            if (g == null) {
                ov.graphByIri.put(iri, -1);
            } else {
                int n = b.graphs.length + ov.graphs.size();
                ov.graphs.add(g);
                ov.graphByIri.put(iri, n);
                now.put(iri, n);
            }
        }
        for (Object[] q : r.quads()) {
            int g = now.get((String) q[0]);
            int s = ov.vertexOrAdd(b, (String) q[1]), p = ov.vertexOrAdd(b, (String) q[2]), o = ov.vertexOrAdd(b, (String) q[3]);
            ov.fwd.computeIfAbsent(s, k -> new Overlay.IntList()).add(p, o, g);
            ov.rev.computeIfAbsent(o, k -> new Overlay.IntList()).add(p, s, g);
            ov.edges++;
        }
    }

    /** Folds the overlay into a new snapshot, from memory. Readers use the old one meanwhile; only this thread changes either. */
    private void compact() {
        Snapshot b = base;
        Overlay o = ov;
        Snapshot nb;
        try (Staging st = new Staging()) {
            long lexBytes = Mem.l(b.lexOff, b.vertices) + o.vertexBytesTotal;
            st.vertices((long) b.vertices + o.vertexBytes.size(), lexBytes);
            for (int v = 0; v < b.vertices; v++) {
                st.vertex(b.bytes(v));
            }
            for (byte[] x : o.vertexBytes) {
                st.vertex(x);
            }
            int total = b.graphs.length + o.graphs.size();
            int[] gmap = new int[total];
            for (int g = 0; g < total; g++) {
                if (o.masked.contains(g)) {
                    gmap[g] = -1;
                } else {
                    gmap[g] = st.graphs.size();
                    st.graphs.add(g < b.graphs.length ? b.graphs[g] : o.graphs.get(g - b.graphs.length));
                }
            }
            Staging.Edges e = st.newEdges();
            for (int v = 0; v < b.vertices; v++) {
                for (long k = Mem.l(b.fOff, v), to = Mem.l(b.fOff, v + 1); k < to; k++) {
                    int g = gmap[Mem.i(b.fGraph, k)];
                    if (g >= 0) {
                        e.add(g, v, Mem.i(b.fPred, k), Mem.i(b.fDst, k));
                    }
                }
            }
            o.fwd.forEach((s, l) -> {
                for (int k = 0; k < l.n; k += 3) {
                    int g = gmap[l.a[k + 2]];
                    if (g >= 0) {
                        e.add(g, s, l.a[k], l.a[k + 1]);
                    }
                }
            });
            nb = Snapshot.build(b.generation + 1, b.bulkEpoch, st);
        }
        lock.writeLock().lock();
        try {
            base = nb;
            ov = new Overlay();
        } finally {
            lock.writeLock().unlock();
        }
        compactions.incrementAndGet();
    }

    private void disable(String why) {
        lock.writeLock().lock();
        try {
            base = null;
            ov = null;
            state = State.DISABLED_MEMORY;
            reason = why;
        } finally {
            lock.writeLock().unlock();
        }
        LOG.log(System.Logger.Level.WARNING, "The Graph Lens disabled itself: " + why + "; SQL answers every graph query.");
    }

    // ------------------------------------------------------------------------------------------------------------------------ health

    /** What {@code /health} reports. */
    public Map<String, Object> health() {
        Map<String, Object> h = new LinkedHashMap<>();
        lock.readLock().lock();
        try {
            h.put("state", state.name());
            if (reason != null) {
                h.put("reason", reason);
            }
            Snapshot b = base;
            if (b != null) {
                h.put("generation", b.generation);
                h.put("iris", b.vertices);
                h.put("edges", b.edges);
                h.put("graphs", b.graphs.length);
                h.put("overlayEdges", ov.edges);
                h.put("memoryMb", (b.bytes() + ov.bytes()) / (1024 * 1024));
            }
            h.put("maxMemoryMb", opt.maxMemoryMb());
            h.put("outboxApplied", applied);
            h.put("lagMs", caughtUpNanos == 0 ? null : (System.nanoTime() - caughtUpNanos) / 1_000_000);
        } finally {
            lock.readLock().unlock();
        }
        h.put("builds", builds.get());
        h.put("compactions", compactions.get());
        h.put("lastBuildMs", lastBuildMs);
        h.put("answered", answered.get());
        h.put("declined", declined.get());
        return h;
    }

    /** Off-heap bytes of the snapshot last built, and its edges (the memory figure per million edges). */
    public long[] lastBuild() {
        return new long[] {lastBuildBytes, lastBuildEdges};
    }

    /** Snapshot generation (each build and compaction adds one); 0 before the first. */
    public long generation() {
        Snapshot b = base;
        return b == null ? 0 : b.generation;
    }

    public long builds() {
        return builds.get();
    }

    public long compactions() {
        return compactions.get();
    }

    /** True once the Lens is ready and caught up with the outbox (tests wait for this). */
    public boolean current() {
        return state == State.READY && caughtUpNanos != 0 && System.nanoTime() - caughtUpNanos < opt.maxLag().toNanos();
    }

    public long applied() {
        lock.readLock().lock();
        try {
            return applied;
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public void close() {
        Thread t;
        synchronized (this) {
            running = false;
            state = State.CLOSED;
            t = worker;
            worker = null;
        }
        wake();
        if (t != null) {
            t.interrupt();
            try {
                t.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
