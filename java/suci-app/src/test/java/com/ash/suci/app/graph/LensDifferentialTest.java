// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.lens.GraphLens;
import com.ash.suci.graph.lens.LensOptions;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.model.TermIds;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.LensRouter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The Graph Lens against SQL (Sprint 10, §4, evidence for done): random graphs, random scopes (agents and denied subtrees among them),
 * random neighbourhoods of two and three hops. Whenever the Lens answers (its confirm step passed), the answer must be byte-equal to SQL's
 * as JSON: the same nodes, edges, groups and degrees, in the same order, with the same {@code truncated}. While ingest, holds, quarantines,
 * shreds, window changes and graph rewrites run, a probe takes the world as it stands between two changes (a lock keeps a change from
 * landing between the two answers), while the Lens is still catching up, so the confirm step decides. A probe across a time boundary of
 * a window is not compared (either answer may be right for its own instant). A second run takes no lock at all: every edge the Lens
 * answered must then be in SQL's answer from just before or just after. The controls each turn one part of the confirm step off (the
 * graph check, the head check, the time-boundary check) against a Lens that is wrong in the way only that part catches: each must be
 * caught, and with the whole confirm step on the same probes must never differ.
 */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LensDifferentialTest {

    static final long SEED = 0x1e45L;
    static final ObjectMapper JSON = new ObjectMapper();
    static final int[] LIMITS = {10, 50, 150, 500, 2000};

    record Outcome(boolean answered, boolean same, boolean inconclusive, String detail, int nodes, boolean truncated, boolean grouped) {
        Outcome(boolean answered, boolean same, boolean inconclusive, String detail) {
            this(answered, same, inconclusive, detail, 0, false, false);
        }
    }

    /** What the answers looked like (so a run of empty answers cannot pass for a test). */
    static final AtomicLong NONEMPTY = new AtomicLong(), TRUNCATED = new AtomicLong(), GROUPED = new AtomicLong(), NODES = new AtomicLong();

    /** One probe: the Lens's way (as {@code GraphQueries} routes it) and SQL's, for the same request. */
    static Outcome probe(LensWorld w, Random r) throws Exception {
        GraphScope scope = w.scope(r);
        String root = r.nextInt(25) == 0 ? "urn:e:absent" : w.entities.get(r.nextInt(w.entities.size()));
        int hops = 2 + r.nextInt(2);
        int limit = LIMITS[r.nextInt(LIMITS.length)];
        Instant from = scope.asOf();
        Explorer.Source sql = GraphQueries.explorerSource(w.reader, scope);
        Instant far = Instant.now().plus(Duration.ofMinutes(10));      // no answer here may be cut by time: the two must be compared whole
        Optional<Explorer.Neighbourhood> viaLens = LensReads.run(w.lens, sql, w.ds, scope, far,
                src -> new Explorer(src, far, Instant::now).neighbourhood(root, hops, limit));
        Explorer.Neighbourhood bySql = new Explorer(sql, far, Instant::now).neighbourhood(root, hops, limit);
        NODES.addAndGet(bySql.nodes().size());
        if (bySql.nodes().size() > 1) {
            NONEMPTY.incrementAndGet();
        }
        if (bySql.truncated()) {
            TRUNCATED.incrementAndGet();
        }
        if (!bySql.groups().isEmpty()) {
            GROUPED.incrementAndGet();
        }
        if (viaLens.isEmpty()) {
            return new Outcome(false, true, false, null);
        }
        String a = JSON.writeValueAsString(viaLens.get()), b = JSON.writeValueAsString(bySql);
        if (a.equals(b)) {
            return new Outcome(true, true, false, null);
        }
        if (w.boundaryBetween(from, Instant.now())) {
            return new Outcome(true, false, true, null);
        }
        return new Outcome(true, false, false, "root " + root + ", " + hops + " hops, limit " + limit + ", scope " + scope.rule() + "\n lens " + a + "\n sql  " + b);
    }

    @Test
    void aQuietWorldIsAnsweredByTheLensAndEqualsSqlEveryTime() throws Exception {
        try (LensWorld w = new LensWorld(SEED, 4, 3, 500)) {
            w.seed(3, 120);
            w.startLens(LensOptions.DEFAULTS.withPoll(Duration.ofMillis(50)));
            assertTrue(w.awaitCurrent(60_000), "the Lens caught up");
            Random r = new Random(SEED + 1);
            int cases = 600, answered = 0;
            List<String> wrong = new ArrayList<>();
            for (int k = 0; k < cases; k++) {
                Outcome o = probe(w, r);
                answered += o.answered() ? 1 : 0;
                if (!o.same() && !o.inconclusive()) {
                    wrong.add(o.detail());
                }
            }
            GraphLens lens = w.lens;
            System.out.println("lens quiet: " + cases + " cases, " + answered + " answered by the Lens, " + (cases - answered) + " by SQL, " + wrong.size()
                    + " different; answers with neighbours " + NONEMPTY + ", cut " + TRUNCATED + ", grouped " + GROUPED + ", nodes " + NODES + "; " + lens.health());
            assertEquals(List.of(), wrong.size() > 2 ? wrong.subList(0, 2) : wrong);
            // in a world nobody changes, the Lens answers (allowing a few for a worker the loaded build machine held back past the lag bound)
            assertTrue(answered >= cases * 9 / 10, "the Lens answered " + answered + " of " + cases);
        }
    }

    @Test
    void duringIngestHoldsShredsAndWindowsTheLensNeverDiffersFromSql() throws Exception {
        Result res = concurrent(false, Duration.ofSeconds(75), 0);
        System.out.println("lens concurrent: " + res);
        assertEquals(List.of(), res.wrong.size() > 2 ? res.wrong.subList(0, 2) : res.wrong);
        assertTrue(res.answered.get() > 50, "the Lens answered while the world changed: " + res);
        assertTrue(res.fellBack.get() > 0, "the confirm step or the routing sent some to SQL: " + res);
        assertTrue(res.compactions > 0, "the overlay was compacted: " + res);
    }

    /**
     * One probe with no lock: every edge the Lens answered is in SQL's answer from just before or just after it (each read as of its own
     * start: SQL answers as of its scope's instants, the Lens as of its confirm). That holds whenever at
     * most one change (a commit, or a time boundary) lands inside the probe: the confirmed Lens answer is the state at its confirm, which
     * is then the state before or the state after. With two or more inside it, an edge can be there only in between (added, then removed,
     * or pushed past the cap by one and back by the other), so such a probe is counted as inconclusive, not compared.
     */
    static Outcome bracketed(LensWorld w, Random r, Result res) throws Exception {
        long begunAt = res.finished.get();
        Instant from = Instant.now();
        GraphScope scope = w.scope(r);
        String root = w.entities.get(r.nextInt(w.entities.size()));
        int hops = 2 + r.nextInt(2);
        int limit = LIMITS[r.nextInt(LIMITS.length)];
        Explorer.Source sql = GraphQueries.explorerSource(w.reader, scope);
        Instant far = Instant.now().plus(Duration.ofMinutes(10));
        Explorer.Neighbourhood before = new Explorer(sql, far, Instant::now).neighbourhood(root, hops, limit);
        Optional<Explorer.Neighbourhood> viaLens = LensReads.run(w.lens, sql, w.ds, scope, far,
                src -> new Explorer(src, far, Instant::now).neighbourhood(root, hops, limit));
        // SQL reads as of the scope's instants, the Lens as of its confirm: "after" is SQL as of now, with the same subtrees and selectors
        Instant now = Instant.now();
        GraphScope.Rule.Subtrees rule = (GraphScope.Rule.Subtrees) scope.rule();
        GraphScope later = new GraphScope(new GraphScope.Rule.Subtrees(rule.allowed(), rule.denied(), now, now, rule.tiers(), rule.kgs()), now,
                scope.principal(), scope.token());
        Explorer.Neighbourhood after = new Explorer(GraphQueries.explorerSource(w.reader, later), far, Instant::now).neighbourhood(root, hops, limit);
        if (viaLens.isEmpty()) {
            return new Outcome(false, true, false, null);
        }
        java.util.Set<Explorer.Edge> seen = new java.util.HashSet<>(before.edges());
        seen.addAll(after.edges());
        for (Explorer.Edge e : viaLens.get().edges()) {
            if (!seen.contains(e)) {
                long inside = res.started.get() - begunAt + (w.boundaryBetween(from, Instant.now()) ? 1 : 0);
                if (inside >= 2) {
                    return new Outcome(true, false, true, null);
                }
                return new Outcome(true, false, false, "root " + root + ", " + hops + " hops, limit " + limit + ", scope " + scope.rule() + ": the Lens answered "
                        + e + ", in neither SQL answer (changes inside " + inside + ", before " + (JSON.writeValueAsString(before).equals(JSON.writeValueAsString(after))
                        ? "equal to" : "different from") + " after)\n lens   " + JSON.writeValueAsString(viaLens.get()) + "\n before " + JSON.writeValueAsString(before)
                        + "\n after  " + JSON.writeValueAsString(after) + "\n probe " + from + " .. " + Instant.now() + "\n changes " + res.recent(from)
                        + "\n graphs " + where(w, viaLens.get(), before));
            }
        }
        return new Outcome(true, true, false, null);
    }

    /** For a failure's report: the graphs holding the edges the two answers do not share, with their place and Edition events. */
    static String where(LensWorld w, Explorer.Neighbourhood lens, Explorer.Neighbourhood sql) throws Exception {
        java.util.Set<Explorer.Edge> diff = new java.util.HashSet<>(lens.edges());
        diff.removeAll(sql.edges());
        java.util.Set<Explorer.Edge> other = new java.util.HashSet<>(sql.edges());
        other.removeAll(lens.edges());
        diff.addAll(other);
        StringBuilder out = new StringBuilder();
        try (Connection c = w.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT g.iri, g.ltree_path::text, g.tier, g.dropped_at, cc.card_no, "
                + "(SELECT string_agg(e.kind || '@' || e.at, ',' ORDER BY e.at) FROM edition_events e WHERE e.card_id = cc.card_id), "
                + "(SELECT string_agg(coalesce(vw.effective_at::text, '-') || '/' || coalesce(vw.expires_at::text, '-') || '/' || vw.tx_from || '/' || coalesce(vw.tx_to::text, '-'), ',') "
                + "FROM volume_windows vw WHERE vw.volume_node_id = cc.volume_node_id), q.tx_from, q.tx_to "
                + "FROM rdf_quads q JOIN rdf_graphs g ON g.graph_id = q.g LEFT JOIN catalog_cards cc ON cc.card_id = g.card_id "
                + "WHERE q.s = ? AND q.p = ? AND q.o = ?")) {
            for (Explorer.Edge e : diff) {
                ps.setLong(1, TermIds.id(new Term.Iri(e.source())));
                ps.setLong(2, TermIds.id(new Term.Iri(e.predicate())));
                ps.setLong(3, TermIds.id(new Term.Iri(e.target())));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.append("\n   ").append(e).append(" in ");
                        for (int k = 1; k <= 9; k++) {
                            out.append(rs.getString(k)).append(" | ");
                        }
                    }
                }
            }
        }
        return out.toString();
    }

    @Test
    void withNoLockEveryLensEdgeIsInSqlJustBeforeOrJustAfter() throws Exception {
        Result res = concurrent(false, Duration.ofSeconds(45), 0, false);
        System.out.println("lens unlocked: " + res);
        assertEquals(List.of(), res.wrong.size() > 2 ? res.wrong.subList(0, 2) : res.wrong);
        assertTrue(res.answered.get() > 50, "the Lens answered while the world changed: " + res);
    }

    // ----------------------------------------------------------------------------------------------------------------------- controls

    /** Differences found by {@code probes} probes through {@code lens}, with the confirm step {@code confirm}, in a world nobody changes. */
    static int[] quietDifferences(LensWorld w, LensRouter lens, LensReads.Confirm confirm, int probes, long seed) throws Exception {
        Random r = new Random(seed);
        int wrong = 0, answered = 0;
        for (int k = 0; k < probes; k++) {
            GraphScope scope = w.scope(r);
            String root = w.entities.get(r.nextInt(w.entities.size()));
            Explorer.Source sql = GraphQueries.explorerSource(w.reader, scope);
            Instant far = Instant.now().plus(Duration.ofMinutes(10));
            Optional<Explorer.Neighbourhood> viaLens = LensReads.run(lens, sql, w.ds, scope, far,
                    src -> new Explorer(src, far, Instant::now).neighbourhood(root, 2, 150), confirm);
            if (viaLens.isPresent()) {
                answered++;
                if (!JSON.writeValueAsString(viaLens.get()).equals(JSON.writeValueAsString(new Explorer(sql, far, Instant::now).neighbourhood(root, 2, 150)))) {
                    wrong++;
                }
            }
        }
        return new int[] {wrong, answered};
    }

    /** A Lens that admits too much: it reads with the whole Library in scope. Only the graph check can see it. */
    @Test
    void theGraphCheckAloneCatchesALensThatAdmitsTooMuch() throws Exception {
        try (LensWorld w = new LensWorld(SEED + 21, 4, 3, 200)) {
            w.seed(2, 60);
            w.startLens(LensOptions.DEFAULTS.withPoll(Duration.ofMillis(50)));
            assertTrue(w.awaitCurrent(60_000), "the Lens caught up");
            LensRouter wide = (plan, scope, limits, ryw) -> {
                GraphScope.Rule.Subtrees r = (GraphScope.Rule.Subtrees) scope.rule();
                GraphScope all = new GraphScope(new GraphScope.Rule.Subtrees(List.of(LensWorld.BANK), List.of(), r.validAt(), r.knownAt(), r.tiers(), r.kgs()),
                        scope.asOf(), scope.principal(), scope.token());
                return w.lens.route(plan, all, limits, ryw);
            };
            int[] off = quietDifferences(w, wide, (ds, rule, a) -> LensReads.confirm(ds, rule, a, new LensReads.Checks(false, true, true)), 200, SEED + 22);
            int[] on = quietDifferences(w, wide, LensReads.CONFIRM, 200, SEED + 22);
            System.out.println("lens control, graph check off: " + off[0] + " different of " + off[1] + " answered; on: " + on[0] + " different of " + on[1]
                    + " answered (200 probes each)");
            assertTrue(off[0] > 0, "without the graph check the over-wide Lens must show");
            assertEquals(0, on[0], "with it every over-wide answer went to SQL");
        }
    }

    /** Subjects of drawn edges in {@code graph}: roots whose neighbourhood that graph changes. */
    static List<String> roots(LensWorld w, String graph) throws Exception {
        List<String> out = new ArrayList<>();
        try (Connection c = w.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT DISTINCT ts.lexical FROM rdf_quads q JOIN rdf_graphs g ON g.graph_id = q.g "
                + "JOIN rdf_terms ts ON ts.term_id = q.s JOIN rdf_terms tp ON tp.term_id = q.p JOIN rdf_terms tob ON tob.term_id = q.o "
                + "WHERE g.iri = ? AND q.tx_to IS NULL AND ts.kind = 1 AND tob.kind = 1 AND tp.lexical <> ALL(?) ORDER BY 1 LIMIT 5")) {
            ps.setString(1, graph);
            ps.setArray(2, c.createArrayOf("text", new String[] {LensWorld.TYPE, LensWorld.LABEL, "http://www.w3.org/2004/02/skos/core#prefLabel"}));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    static boolean differs(LensWorld w, LensRouter lens, LensReads.Confirm confirm, String root) throws Exception {
        Instant now = Instant.now();
        GraphScope all = new GraphScope(new GraphScope.Rule.Subtrees(List.of(LensWorld.BANK), List.of(), now, now, null, null), now, "probe", null);
        Explorer.Source sql = GraphQueries.explorerSource(w.reader, all);
        Instant far = now.plus(Duration.ofMinutes(10));
        Optional<Explorer.Neighbourhood> viaLens = LensReads.run(lens, sql, w.ds, all, far, src -> new Explorer(src, far, Instant::now).neighbourhood(root, 2, 500),
                confirm);
        return viaLens.isPresent()
                && !JSON.writeValueAsString(viaLens.get()).equals(JSON.writeValueAsString(new Explorer(sql, far, Instant::now).neighbourhood(root, 2, 500)));
    }

    /** A Lens behind the outbox (it reads it every 3 s, and may answer 60 s behind): only the head check can see it. */
    @Test
    void theHeadCheckAloneCatchesALensBehindTheOutbox() throws Exception {
        try (LensWorld w = new LensWorld(SEED + 31, 3, 2, 150)) {
            w.seed(1, 40);
            w.startLens(LensOptions.DEFAULTS.withPoll(Duration.ofSeconds(3)).withMaxLag(Duration.ofSeconds(60)));
            assertTrue(w.awaitCurrent(60_000), "the Lens caught up");
            int[] wrong = new int[2], probes = new int[2];
            for (int mode = 0; mode < 2; mode++) {
                LensReads.Confirm confirm = mode == 0 ? (ds, rule, a) -> LensReads.confirm(ds, rule, a, new LensReads.Checks(true, false, true)) : LensReads.CONFIRM;
                for (int round = 0; round < 4; round++) {
                    assertTrue(w.awaitCurrent(60_000), "the Lens caught up");
                    UUID card = w.publish(w.volumes.get(round % w.volumes.size()), 40, true);
                    for (String root : roots(w, w.cardGraphs.get(card).getFirst())) {
                        probes[mode]++;
                        wrong[mode] += differs(w, w.lens, confirm, root) ? 1 : 0;
                    }
                }
            }
            System.out.println("lens control, head check off: " + wrong[0] + " different of " + probes[0] + " probes; on: " + wrong[1] + " of " + probes[1]);
            assertTrue(wrong[0] > 0, "without the head check the Lens's missing Edition must show");
            assertEquals(0, wrong[1], "with it every answer from behind the outbox went to SQL");
        }
    }

    /**
     * A read that straddles a window's start: the Lens read before the boundary, the answer is confirmed after it, when SQL already sees the
     * Edition the window let in. No row is written at a boundary, so only the time-boundary check can see it.
     */
    @Test
    void theTimeCheckAloneCatchesAReadAcrossAWindowStart() throws Exception {
        try (LensWorld w = new LensWorld(SEED + 41, 3, 2, 150)) {
            w.seed(1, 40);
            w.startLens(LensOptions.DEFAULTS.withPoll(Duration.ofMillis(50)));
            assertTrue(w.awaitCurrent(60_000), "the Lens caught up");
            int[] wrong = new int[2], probes = new int[2];
            for (int mode = 0; mode < 2; mode++) {
                LensReads.Confirm confirm = mode == 0 ? (ds, rule, a) -> LensReads.confirm(ds, rule, a, new LensReads.Checks(true, true, false)) : LensReads.CONFIRM;
                UUID vol = w.volumes.get(mode);
                UUID card = w.publish(vol, 60, true);
                Instant start = Instant.now().plusSeconds(4);
                try (Connection c = w.ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO volume_windows (volume_node_id, effective_at, expires_at, set_by) VALUES (?, ?, NULL, 'test')")) {
                    ps.setObject(1, vol);
                    ps.setObject(2, LensWorld.ts(start));
                    ps.executeUpdate();
                }
                assertTrue(w.awaitCurrent(60_000), "the Lens caught up");
                List<String> roots = roots(w, w.cardGraphs.get(card).getFirst());
                assertTrue(Instant.now().isBefore(start.minusMillis(500)), "set up before the window starts");
                // the first read is taken before the window starts and handed back after it (a slow request)
                java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean(true);
                LensRouter slow = (plan, scope, limits, ryw) -> {
                    Optional<LensRouter.Answer> a = w.lens.route(plan, scope, limits, ryw);
                    if (first.getAndSet(false)) {
                        try {
                            Thread.sleep(Math.max(0, Duration.between(Instant.now(), start).toMillis()) + 500);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return a;
                };
                probes[mode]++;
                wrong[mode] += differs(w, slow, confirm, roots.getFirst()) ? 1 : 0;
            }
            System.out.println("lens control, time check off: " + wrong[0] + " different of " + probes[0] + " probes; on: " + wrong[1] + " of " + probes[1]);
            assertTrue(wrong[0] > 0, "without the time check the Edition the window let in must be missing");
            assertEquals(0, wrong[1], "with it the read across the boundary went to SQL");
        }
    }

    static final class Result {
        final AtomicLong probes = new AtomicLong(), answered = new AtomicLong(), fellBack = new AtomicLong(), inconclusive = new AtomicLong();
        /** Changes begun and changes ended (committed or refused), for the unlocked run. */
        final AtomicLong started = new AtomicLong(), finished = new AtomicLong();
        final List<String> log = Collections.synchronizedList(new ArrayList<>());

        String recent(Instant from) {
            List<String> out = new ArrayList<>();
            synchronized (log) {
                for (String l : log) {
                    if (Instant.parse(l.substring(0, l.indexOf(' '))).isAfter(from.minusSeconds(3))) {
                        out.add(l);
                    }
                }
            }
            return out.toString();
        }
        final List<String> wrong = Collections.synchronizedList(new ArrayList<>());
        long changes, refused, compactions, builds;

        @Override
        public String toString() {
            return probes + " probes, " + answered + " answered by the Lens, " + fellBack + " fell back to SQL, " + inconclusive
                    + " inconclusive (a window boundary, or for the unlocked run two changes, inside the probe: not compared), " + wrong.size() + " different; " + changes + " changes (" + refused + " refused), "
                    + compactions + " compactions, " + builds + " builds";
        }
    }

    /**
     * Probers and one mutator over one world. A change and a probe never overlap (the lock), but the Lens applies each change on its own
     * time, so probes meet it behind. {@code eager}: probe straight after each change (the control wants the Lens behind).
     */
    static Result concurrent(boolean eager, Duration length, int stopAfterWrong) throws Exception {
        return concurrent(eager, length, stopAfterWrong, true);
    }

    /** {@code locked} false: no lock at all, and each probe is checked against SQL just before and just after it ({@link #bracketed}). */
    static Result concurrent(boolean eager, Duration length, int stopAfterWrong, boolean locked) throws Exception {
        Result res = new Result();
        try (LensWorld w = new LensWorld(SEED + (eager ? 7 : locked ? 3 : 13), 4, 3, 300)) {
            w.seed(2, 50);
            // a small floor, so the overlay is folded several times during the run
            w.startLens(LensOptions.DEFAULTS.withPoll(Duration.ofMillis(50)).withCompaction(0.05, 300));
            assertTrue(w.awaitCurrent(60_000), "the Lens caught up");
            ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
            AtomicBoolean stop = new AtomicBoolean();
            List<Thread> probers = new ArrayList<>();
            List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
            for (int t = 0; t < 3; t++) {
                Random r = new Random(SEED * 31 + t);
                probers.add(Thread.ofPlatform().name("lens-prober-" + t).start(() -> {
                    while (!stop.get()) {
                        if (locked) {
                            lock.readLock().lock();
                        }
                        try {
                            Outcome o = locked ? probe(w, r) : bracketed(w, r, res);
                            res.probes.incrementAndGet();
                            if (!o.answered()) {
                                res.fellBack.incrementAndGet();
                            } else {
                                res.answered.incrementAndGet();
                                if (o.inconclusive()) {
                                    res.inconclusive.incrementAndGet();
                                } else if (!o.same()) {
                                    res.wrong.add(o.detail());
                                }
                            }
                        } catch (Throwable e) {
                            failures.add(e);
                            stop.set(true);
                        } finally {
                            if (locked) {
                                lock.readLock().unlock();
                            }
                        }
                    }
                }));
            }
            Random m = new Random(SEED + 11);
            long until = System.currentTimeMillis() + length.toMillis();
            while (System.currentTimeMillis() < until && !stop.get() && (stopAfterWrong == 0 || res.wrong.size() < stopAfterWrong)) {
                lock.writeLock().lock();
                res.started.incrementAndGet();
                Instant began = Instant.now();
                try {
                    String did = w.mutate(30);
                    res.log.add(Instant.now() + " " + did + " (begun " + began + ")");
                    res.changes++;
                } catch (Exception e) {
                    res.refused++;                                   // the store's own rules (a card already shredded, say)
                } finally {
                    res.finished.incrementAndGet();
                    lock.writeLock().unlock();
                }
                Thread.sleep(eager ? 20 + m.nextInt(80) : 150 + m.nextInt(600));
            }
            stop.set(true);
            for (Thread t : probers) {
                t.join();
            }
            res.compactions = w.lens.compactions();
            res.builds = w.lens.builds();
            if (!failures.isEmpty()) {
                throw new AssertionError("a probe failed", failures.getFirst());
            }
        }
        return res;
    }

    /**
     * A {@code graph-bulk} change (the bulk loader writes statements without outbox rows and bumps it in the same transaction) rebuilds the
     * Lens. Until it has, no Lens answer passes the confirm step; afterwards the Lens answers again, with the new statements.
     */
    @Test
    void aGraphBulkChangeRebuildsTheLens() throws Exception {
        try (LensWorld w = new LensWorld(SEED + 5, 2, 2, 120)) {
            w.seed(1, 40);
            w.startLens(LensOptions.DEFAULTS.withPoll(Duration.ofMillis(50)));
            assertTrue(w.awaitCurrent(60_000), "the Lens caught up");
            long builds = w.lens.builds();
            String a = "urn:bulk:a", b = "urn:bulk:b", c = "urn:bulk:c";
            try (Connection conn = w.ds.getConnection()) {
                conn.setAutoCommit(false);
                for (String iri : List.of(a, b, c, "urn:p:bulk")) {
                    Term.Iri t = new Term.Iri(iri);
                    try (PreparedStatement ps = conn.prepareStatement("INSERT INTO rdf_terms (term_id, kind, lexical, term_hash) VALUES (?, 1, ?, ?)")) {
                        ps.setLong(1, TermIds.id(t));
                        ps.setString(2, iri);
                        ps.setBytes(3, TermIds.hash(t));
                        ps.executeUpdate();
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement("INSERT INTO rdf_quads (g, s, p, o) SELECT g.graph_id, ?, ?, ? FROM rdf_graphs g WHERE g.iri = ?")) {
                    for (String[] e : List.of(new String[] {a, b}, new String[] {b, c})) {
                        ps.setLong(1, TermIds.id(new Term.Iri(e[0])));
                        ps.setLong(2, TermIds.id(new Term.Iri("urn:p:bulk")));
                        ps.setLong(3, TermIds.id(new Term.Iri(e[1])));
                        ps.setString(4, "urn:kg:risk/reference");
                        ps.executeUpdate();
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement("SELECT bump_epoch('graph-bulk')"); ResultSet rs = ps.executeQuery()) {
                    rs.next();
                }
                conn.commit();
            }
            GraphScope all = new GraphScope(new GraphScope.Rule.Subtrees(List.of(LensWorld.BANK), List.of(), Instant.now(), Instant.now(), null, null),
                    Instant.now(), "probe", null);
            long until = System.currentTimeMillis() + 60_000;
            int answeredStale = 0;
            while (w.lens.builds() == builds && System.currentTimeMillis() < until) {
                Explorer.Source sql = GraphQueries.explorerSource(w.reader, all);
                Optional<Explorer.Neighbourhood> n = LensReads.run(w.lens, sql, w.ds, all, Instant.now().plusSeconds(10),
                        src -> new Explorer(src, Instant.now().plusSeconds(60), Instant::now).neighbourhood(a, 2, 100));
                if (n.isPresent() && n.get().nodes().size() < 3) {
                    answeredStale++;
                }
                Thread.sleep(20);
            }
            assertEquals(0, answeredStale, "no answer without the bulk statements passed the confirm step");
            assertTrue(w.lens.builds() > builds, "the Lens rebuilt");
            assertTrue(w.awaitCurrent(60_000), "and caught up");
            GraphScope now = new GraphScope(new GraphScope.Rule.Subtrees(List.of(LensWorld.BANK), List.of(), Instant.now(), Instant.now(), null, null),
                    Instant.now(), "probe", null);
            Explorer.Source sql = GraphQueries.explorerSource(w.reader, now);
            Optional<Explorer.Neighbourhood> n = LensReads.run(w.lens, sql, w.ds, now, Instant.now().plusSeconds(10),
                    src -> new Explorer(src, Instant.now().plusSeconds(60), Instant::now).neighbourhood(a, 2, 100));
            assertTrue(n.isPresent(), "the rebuilt Lens answers");
            assertEquals(3, n.get().nodes().size(), "with the bulk-loaded statements: " + n.get());
            assertEquals(JSON.writeValueAsString(new Explorer(sql, Instant.now().plusSeconds(60), Instant::now).neighbourhood(a, 2, 100)),
                    JSON.writeValueAsString(n.get()));
            System.out.println("lens graph-bulk: rebuilt " + (w.lens.builds() - builds) + " time(s); " + w.lens.health());
        }
    }
}
