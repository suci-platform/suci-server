// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.graph.lens.GraphLens;
import com.ash.suci.graph.lens.LensOptions;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.model.TermIds;
import com.ash.suci.graph.spi.GraphScope;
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
 * a window is not compared (either answer may be right for its own instant). The control turns the confirm step off: the test must then
 * find answers that differ.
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
        Optional<Explorer.Neighbourhood> viaLens = LensReads.run(w.lens, sql, w.ds, scope, GraphQueries.DEFAULT_TIMEOUT_MS,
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

    /** The control: with the confirm step broken on purpose, answers the database would not give must be found. */
    @Test
    void withTheConfirmStepBrokenTheTestFindsTheLeak() throws Exception {
        LensReads.controlSkipConfirm = true;
        Result res;
        try {
            res = concurrent(true, Duration.ofSeconds(60), 3);
        } finally {
            LensReads.controlSkipConfirm = false;
        }
        System.out.println("lens control (confirm step off): " + res);
        assertTrue(!res.wrong.isEmpty(), "with the confirm step off the differences must show: " + res);
    }

    static final class Result {
        final AtomicLong probes = new AtomicLong(), answered = new AtomicLong(), fellBack = new AtomicLong(), inconclusive = new AtomicLong();
        final List<String> wrong = Collections.synchronizedList(new ArrayList<>());
        long changes, refused, compactions, builds;

        @Override
        public String toString() {
            return probes + " probes, " + answered + " answered by the Lens, " + fellBack + " fell back to SQL, " + inconclusive
                    + " across a window boundary (not compared), " + wrong.size() + " different; " + changes + " changes (" + refused + " refused), "
                    + compactions + " compactions, " + builds + " builds";
        }
    }

    /**
     * Probers and one mutator over one world. A change and a probe never overlap (the lock), but the Lens applies each change on its own
     * time, so probes meet it behind. {@code eager}: probe straight after each change (the control wants the Lens behind).
     */
    static Result concurrent(boolean eager, Duration length, int stopAfterWrong) throws Exception {
        Result res = new Result();
        try (LensWorld w = new LensWorld(SEED + (eager ? 7 : 3), 4, 3, 300)) {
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
                        lock.readLock().lock();
                        try {
                            Outcome o = probe(w, r);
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
                            lock.readLock().unlock();
                        }
                    }
                }));
            }
            Random m = new Random(SEED + 11);
            long until = System.currentTimeMillis() + length.toMillis();
            while (System.currentTimeMillis() < until && !stop.get() && (stopAfterWrong == 0 || res.wrong.size() < stopAfterWrong)) {
                lock.writeLock().lock();
                try {
                    w.mutate(30);
                    res.changes++;
                } catch (Exception e) {
                    res.refused++;                                   // the store's own rules (a card already shredded, say)
                } finally {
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
                Optional<Explorer.Neighbourhood> n = LensReads.run(w.lens, sql, w.ds, all, 10_000,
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
            Optional<Explorer.Neighbourhood> n = LensReads.run(w.lens, sql, w.ds, now, 10_000,
                    src -> new Explorer(src, Instant.now().plusSeconds(60), Instant::now).neighbourhood(a, 2, 100));
            assertTrue(n.isPresent(), "the rebuilt Lens answers");
            assertEquals(3, n.get().nodes().size(), "with the bulk-loaded statements: " + n.get());
            assertEquals(JSON.writeValueAsString(new Explorer(sql, Instant.now().plusSeconds(60), Instant::now).neighbourhood(a, 2, 100)),
                    JSON.writeValueAsString(n.get()));
            System.out.println("lens graph-bulk: rebuilt " + (w.lens.builds() - builds) + " time(s); " + w.lens.health());
        }
    }
}
