// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import static com.ash.suci.shelves.ShelfWorld.BANK;
import static com.ash.suci.shelves.ShelfWorld.CREDIT;
import static com.ash.suci.shelves.ShelfWorld.OPS;
import static com.ash.suci.shelves.ShelfWorld.PAY;
import static com.ash.suci.shelves.ShelfWorld.RISK;
import static com.ash.suci.shelves.ShelfWorld.cara;
import static com.ash.suci.shelves.ShelfWorld.rita;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgCluster;
import com.ash.suci.persistence.PgDirectory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The Shelves proof (S13 §8 and §9 item 4; the correctness halves the 2026-12-29 ruling keeps blocking), each test on its own fresh database
 * built from the one schema file and dropped after:
 * <ol>
 * <li><b>Differential.</b> Random publishes, holds and releases, quarantines, shreds, Volume and Stack moves and rule changes; at every settle
 * point each Shelf's members for each reader are byte-equal to {@link ShelfProofModel} (the one 404 included); between settle points with no
 * move and no rule change, what PostgreSQL shows is inside what the model shows (a lag, never a leak); across a rule change readers get the old
 * rule until the switch, half a backfill included, then the new one: never a mix.</li>
 * <li><b>50 kills.</b> A backfill run by child JVMs ({@link ShelfBackfillChild}) killed 50 times mid-batch (kill -9 on Linux, TerminateProcess
 * on Windows) resumes from its cursor each time, is never given up, never runs a batch twice, and ends with exactly the matches, index rows and
 * members of a clean run, which are those of a direct SQL oracle.</li>
 * <li><b>The matcher never skips.</b> Editions published from four threads whose transactions commit out of order, with the matcher running
 * beside them and its node killed halfway (a second node takes the lease over): every matching Edition is matched, no other, and the matcher's
 * position ends at the log's last row.</li>
 * </ol>
 * Figures (backfill time, matcher lag) are recorded with {@link ShelfProofWorld#figure} and never gate. Knobs: {@code SUCI_PROOF_SEED},
 * {@code SUCI_PROOF_OPS} (600), {@code SUCI_PROOF_KILLS} (50), {@code SUCI_PROOF_MATCHER_EDITIONS} (1,200), {@code SUCI_PROOF_FIGURE_CARDS}
 * (20,000). A failure names its seed, so it can be run again exactly.
 */
class ShelfProofTest {

    static final String POLICY = "{\"and\":[{\"under\":[\"ou=Risk,o=Bank\"]},{\"meta\":{\"source\":\"collected\",\"key\":\"t\",\"op\":\"eq\",\"value\":\"policy\"}}]}";

    // ---- 1. the differential ---------------------------------------------------------------------------------------------------------

    @Test
    void membershipEqualsTheModelOverRandomOperations() throws SQLException {
        long seed = ShelfProofWorld.seed();
        int ops = ShelfProofWorld.intEnv("SUCI_PROOF_OPS", 600);
        System.out.println("shelf proof differential: seed " + seed + ", " + ops + " operations");
        try (ShelfTestDatabase db = ShelfTestDatabase.create()) {
            ShelfProofWorld p = new ShelfProofWorld(db, seed);
            Random rnd = p.rnd;
            for (int k = 0; k < 40; k++) {
                p.publish(p.randomVolume(), rnd.nextInt(8) == 0);
            }
            List<CallNumber> homes = List.of(BANK, RISK, OPS, ShelfProofWorld.AUDIT);
            for (int k = 0; k < 8; k++) {
                p.createShelf(homes.get(rnd.nextInt(homes.size())), p.randomRule());
            }
            int cases = p.compareAll("seed " + seed + ", before any backfill");   // no rule is ACTIVE yet: no members, and the 404s
            p.settle();
            cases += p.compareAll("seed " + seed + ", after the first backfills");
            int leakChecks = 0, crossings = 0, moves = 0;
            boolean quiet = true;   // since the last settle: only publishes, releases, quarantines and shreds
            for (int i = 0; i < ops; i++) {
                String when = "seed " + seed + ", operation " + i;
                int dice = rnd.nextInt(100);
                if (dice < 40) {
                    p.publish(p.randomVolume(), rnd.nextInt(10) == 0);
                } else if (dice < 50) {
                    ShelfProofModel.Card c = p.randomCard(ShelfProofModel.State.COMMITTED, ShelfProofModel.State.QUARANTINED);
                    if (c != null) {
                        p.release(c);
                    }
                } else if (dice < 58) {
                    ShelfProofModel.Card c = p.randomCard(ShelfProofModel.State.READABLE);
                    if (c != null) {
                        p.quarantine(c);
                    }
                } else if (dice < 64) {
                    ShelfProofModel.Card c = p.randomCard(ShelfProofModel.State.COMMITTED, ShelfProofModel.State.READABLE, ShelfProofModel.State.QUARANTINED);
                    if (c != null) {
                        p.shred(c);
                    }
                } else if (dice < 73) {
                    p.moveVolume(p.randomVolume(), p.stackIds.get(rnd.nextInt(p.stackIds.size())));
                    quiet = false;
                    moves++;
                } else if (dice < 74) {
                    p.moveStack(p.stackIds.get(rnd.nextInt(p.stackIds.size())), p.wingIds.get(rnd.nextInt(p.wingIds.size())));
                    quiet = false;
                    moves++;
                } else if (dice < 77) {
                    p.settle();
                    cases += p.compareAll(when + ", before a rule change");
                    cases += crossRuleChange(p, when);
                    crossings++;
                    quiet = true;
                } else {
                    p.publish(p.randomVolume(), false);
                }
                if (quiet && i % 5 == 0) {
                    leakChecks += neverALeak(p, when);
                }
                if (i % 25 == 24) {
                    p.settle();
                    cases += p.compareAll(when + ", settled");
                    quiet = true;
                }
            }
            p.settle();
            cases += p.compareAll("seed " + seed + ", at the end");
            assertTrue(crossings > 0 && moves > 0, "seed " + seed + ": the run crossed a rule change and moved a node");
            ShelfProofWorld.figure("shelf.proof.differential seed=" + seed + " operations=" + ops + " cases=" + cases + " leakChecks=" + leakChecks
                    + " ruleChanges=" + crossings + " moves=" + moves + " editions=" + p.model.cards.size());
        }
    }

    /**
     * Between settle points with no move and no rule change, every member PostgreSQL shows is one the model shows: what has not been matched yet
     * is missing, never shown where it should not be.
     */
    static int neverALeak(ShelfProofWorld p, String when) {
        int n = 0;
        for (ShelfProofModel.Shelf s : p.model.shelves.values()) {
            for (ShelfProofWorld.Reader r : p.readers) {
                List<String> want = p.model.members(s.id, r.read()), got = p.pgMembers(s.id, r);
                if (want.equals(ShelfProofModel.NOT_FOUND) || got.equals(ShelfProofModel.NOT_FOUND)) {
                    assertEquals(want, got, () -> when + ": shelf " + s.name + " for reader " + r.name() + ": the 404 is decided by the home alone");
                } else {
                    Set<String> extra = new LinkedHashSet<>(got);
                    extra.removeAll(want);
                    assertTrue(extra.isEmpty(), () -> when + ": shelf " + s.name + " shows reader " + r.name() + " " + extra + ", which the model does not (rule "
                            + p.rule(s.active) + ")");
                }
                n++;
            }
        }
        return n;
    }

    /**
     * A rule change on a settled world: readers get the old rule while the new version is PENDING and after one batch of its backfill, and the
     * new rule once it switches.
     */
    static int crossRuleChange(ShelfProofWorld p, String when) {
        List<ShelfProofModel.Shelf> all = new ArrayList<>(p.model.shelves.values());
        ShelfProofModel.Shelf s = all.get(p.rnd.nextInt(all.size()));
        ShelfProofModel.Rule old = s.active, next = p.randomRule();
        p.changeRule(s.id, next);
        int n = 0;
        n += sameAs(p, s, old, when + ", rule changed, nothing built yet");
        ShelfBackfill b = new ShelfBackfill(p.w.ds, TypeExpander.NONE, "proof-cross", 3);
        ShelfBackfill.Claim k = b.claim(ShelfProofWorld.TTL).orElseThrow(() -> new AssertionError(when + ": the new version's backfill was not queued"));
        assertEquals(s.id, k.shelf(), when + ": the only backfill waiting is the new rule's");
        RuleSql.Compiled rule = b.compile(k);
        ShelfBackfill.Outcome first = b.batch(k, rule, ShelfProofWorld.TTL);
        n += sameAs(p, s, old, when + ", rule changed, one batch built (" + first + ")");
        if (first == ShelfBackfill.Outcome.MORE) {
            ShelfBackfill.Outcome o;
            do {
                o = b.batch(k, rule, ShelfProofWorld.TTL);
            } while (o == ShelfBackfill.Outcome.MORE);
            assertEquals(ShelfBackfill.Outcome.ACTIVE, o, when);
        } else {
            assertEquals(ShelfBackfill.Outcome.ACTIVE, first, when);
        }
        p.model.switched();
        n += sameAs(p, s, next, when + ", new rule switched in");
        return n;
    }

    private static int sameAs(ShelfProofWorld p, ShelfProofModel.Shelf s, ShelfProofModel.Rule rule, String when) {
        for (ShelfProofWorld.Reader r : p.readers) {
            assertEquals(p.model.members(s, r.read(), rule), p.pgMembers(s.id, r), () -> when + ": shelf " + s.name + " for reader " + r.name() + " (rule "
                    + p.rule(rule) + ")");
        }
        return p.readers.size();
    }

    // ---- 2. fifty kills of the backfill ----------------------------------------------------------------------------------------------

    @Test
    void aBackfillKilledFiftyTimesEndsAsACleanRun() throws Exception {
        long seed = ShelfProofWorld.seed();
        int kills = ShelfProofWorld.intEnv("SUCI_PROOF_KILLS", 50);
        int batch = 10, perVolume = 700;   // 3,500 cards: 350 batches, more than 50 lives of at most four batches can finish
        System.out.println("shelf proof kills: seed " + seed + ", " + kills + " kills");
        Random rnd = new Random(seed);
        Path logs = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), "s13-proof-children-" + UUID.randomUUID()));
        try (ShelfTestDatabase db = ShelfTestDatabase.create()) {
            ShelfWorld w = new ShelfWorld(db.ds);
            List<UUID> vols = new ArrayList<>();
            for (CallNumber v : List.of(ShelfWorld.A, ShelfWorld.B, ShelfWorld.C, ShelfWorld.S1, ShelfWorld.P1)) {
                vols.add(w.nodeId(v));
            }
            ShelfProofWorld.bulkCards(db.ds, vols, perVolume);
            // three in four published, one in fifty of those shredded after; the rest stay committed only (a backfill matches them all the same)
            w.exec("INSERT INTO edition_events (card_id, kind, actor) SELECT card_id, 'PUBLISHED', 'test' FROM catalog_cards WHERE card_no % 4 <> 0");
            w.exec("INSERT INTO edition_events (card_id, kind, actor) SELECT card_id, 'SHREDDED', 'test' FROM catalog_cards WHERE card_no % 4 <> 0 AND card_no % 50 = 1");
            PgShelves shelves = new PgShelves(db.ds, "test", TypeExpander.NONE);

            // the clean run, in this JVM
            UUID clean = shelves.create(cara(), new PgShelves.Draft("SHELF", RISK, "Clean", null, "DYNAMIC", POLICY, null)).id();
            ShelfBackfill here = new ShelfBackfill(db.ds, TypeExpander.NONE, "clean", batch);
            ShelfBackfill.Claim ck = here.claim(ShelfProofWorld.TTL).orElseThrow();
            assertEquals(ShelfBackfill.Outcome.ACTIVE, ShelfProofWorld.toEnd(here, ck));
            int cleanVersion = ck.version();

            // the same rule on a second Shelf, built by child nodes killed mid-batch
            UUID killed = shelves.create(cara(), new PgShelves.Draft("SHELF", RISK, "Killed", null, "DYNAMIC", POLICY, null)).id();
            int version = (int) w.count("SELECT version FROM shelf_backfills WHERE shelf_id = '" + killed + "'");
            String work = "SELECT %s FROM work_queue WHERE kind = 'shelf.backfill' AND payload->>'shelfId' = '" + killed + "'";
            long cursor = 0;
            int committed = 0, killedNow = 0;
            for (int life = 0; killedNow < kills; life++) {
                try (Child ch = Child.start(db, "child-" + life, batch, logs)) {
                    ch.expect("claimed");
                    int want = 1 + rnd.nextInt(4);
                    for (int k = 0; k < want; k++) {
                        String line = ch.next();
                        assertEquals("batch MORE", line, "life " + life + " (seed " + seed + "): the backfill finished before " + kills + " kills");
                        committed++;
                    }
                    Thread.sleep(rnd.nextInt(15));   // into the next batch's transaction
                    ch.kill();
                    for (String line : ch.rest()) {
                        assertFalse(line.startsWith("done"), "life " + life + " (seed " + seed + "): the backfill finished before " + kills + " kills");
                        if (line.equals("batch MORE")) {
                            committed++;
                        } else if (line.startsWith("batch")) {
                            fail("life " + life + ": a killed node's batch said " + line);
                        }
                    }
                    killedNow++;
                }
                long now = w.count(work.formatted("count(*)") + " AND state = 'FAILED'");
                assertEquals(0, now, "life " + life + ": a backfill that makes progress is never given up");
                long at = w.count("SELECT cursor_card_no FROM shelf_backfills WHERE shelf_id = '" + killed + "' AND version = " + version);
                assertTrue(at > cursor, "life " + life + " (seed " + seed + "): the node resumed from the cursor (" + cursor + ") and moved it on, to " + at);
                cursor = at;
                assertEquals("RUNNING", text(db, "SELECT state FROM shelf_backfills WHERE shelf_id = '" + killed + "' AND version = " + version));
                assertEquals("PENDING", shelves.get(cara(), killed).state(), "readers keep the old rule (here: none) until the switch");
            }
            // a last node runs it to the end
            try (Child ch = Child.start(db, "child-last", batch, logs)) {
                ch.expect("claimed");
                for (String line = ch.next(); !line.startsWith("done"); line = ch.next()) {
                    assertTrue(line.equals("batch MORE") || line.equals("batch ACTIVE"), "the last node said " + line);
                    committed++;
                }
                assertTrue(ch.said("done ACTIVE"), "the last node switched the version in");
            }
            long upper = w.count("SELECT upper_card_no FROM shelf_backfills WHERE shelf_id = '" + killed + "' AND version = " + version);
            long most = (upper + batch - 1) / batch;
            assertTrue(committed <= most, "no batch ran twice: " + committed + " batches said, " + most + " in all from 0 to " + upper);
            assertEquals("ACTIVE", shelves.get(cara(), killed).state());
            assertEquals(1, w.count(work.formatted("count(*)") + " AND state = 'DONE'"));
            assertEquals(1, w.count("SELECT count(*) FROM audit_log WHERE action = 'shelf.backfill' AND target = '" + killed + "' AND outcome = 'ALLOWED'"));

            // the same result as the clean run, and as a direct SQL oracle
            List<UUID> oracle = new ArrayList<>();
            try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT cc.card_id FROM catalog_cards cc JOIN library_nodes n "
                    + "ON n.node_id = cc.volume_node_id WHERE n.ltree_path <@ ?::ltree AND cc.collected_meta ->> 't' = 'policy' AND NOT EXISTS (SELECT 1 "
                    + "FROM edition_events e WHERE e.card_id = cc.card_id AND e.kind = 'SHREDDED') ORDER BY cc.card_id")) {
                ps.setString(1, RISK.ltree());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        oracle.add(rs.getObject(1, UUID.class));
                    }
                }
            }
            assertFalse(oracle.isEmpty());
            assertEquals(oracle, ShelfProofWorld.matches(db.ds, clean, cleanVersion), "the clean run matches the oracle");
            assertEquals(oracle, ShelfProofWorld.matches(db.ds, killed, version), "the killed run matches what the clean run matched");
            assertEquals(volumeIndex(db, clean, cleanVersion), volumeIndex(db, killed, version), "and indexes the same Volumes");
            for (Viewer v : List.of(cara(), rita())) {
                assertEquals(memberList(shelves, v, clean), memberList(shelves, v, killed), "and readers see the same members");
            }
            assertFalse(memberList(shelves, cara(), killed).isEmpty());
            ShelfProofWorld.figure("shelf.backfill.kills seed=" + seed + " kills=" + killedNow + " batches=" + committed + " of " + most + " cards=" + upper);
        } finally {
            deleteTree(logs);
        }
    }

    /** A {@link ShelfBackfillChild} JVM: its lines as they come, killed without warning. */
    static final class Child implements AutoCloseable {
        private static final String EOF = "\u0000eof";
        private final Process process;
        private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        private final List<String> seen = Collections.synchronizedList(new ArrayList<>());

        private Child(Process process) {
            this.process = process;
            Thread reader = new Thread(() -> {
                try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String line = in.readLine(); line != null; line = in.readLine()) {
                        // only the child's own words: a logger writing to standard output is not part of what it says
                        if (line.equals("claimed") || line.equals("nothing") || line.startsWith("batch ") || line.startsWith("done ")) {
                            seen.add(line);
                            lines.add(line);
                        }
                    }
                } catch (IOException ignored) {
                    // killed: the pipe broke
                } finally {
                    lines.add(EOF);
                }
            }, "s13-proof-child-reader");
            reader.setDaemon(true);
            reader.start();
        }

        static Child start(ShelfTestDatabase db, String node, int batch, Path logs) throws IOException {
            boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
            String java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
            ProcessBuilder pb = new ProcessBuilder(java, "-Xmx128m", "-Djava.io.tmpdir=" + logs, "-cp", System.getProperty("java.class.path"),
                    ShelfBackfillChild.class.getName(), db.url, db.user, db.password, node, String.valueOf(batch));
            pb.redirectError(logs.resolve(node + ".err").toFile());
            return new Child(pb.start());
        }

        /** The next line (60 s at most: a child waits for the killed node's claim to run out first). */
        String next() throws InterruptedException {
            String line = lines.poll(60, TimeUnit.SECONDS);
            if (line == null) {
                throw new AssertionError("the child said nothing for 60 s; it had said " + seen);
            }
            if (line.equals(EOF)) {
                throw new AssertionError("the child ended; it had said " + seen);
            }
            return line;
        }

        void expect(String line) throws InterruptedException {
            assertEquals(line, next(), "the child's first line");
        }

        boolean said(String line) {
            return seen.contains(line);
        }

        /** Kill -9 (TerminateProcess on Windows), and wait until it is gone. */
        void kill() throws InterruptedException {
            process.destroyForcibly();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                throw new AssertionError("the child did not die");
            }
        }

        /** What it said after the lines already read, up to its end. */
        List<String> rest() throws InterruptedException {
            List<String> out = new ArrayList<>();
            for (String line = lines.poll(10, TimeUnit.SECONDS); line != null && !line.equals(EOF); line = lines.poll(10, TimeUnit.SECONDS)) {
                out.add(line);
            }
            return out;
        }

        @Override
        public void close() throws InterruptedException {
            if (process.isAlive()) {
                kill();
            }
        }
    }

    // ---- 3. the matcher never skips ---------------------------------------------------------------------------------------------------

    @Test
    void theMatcherLagsButNeverSkipsAndAnotherNodeResumesIt() throws Exception {
        long seed = ShelfProofWorld.seed();
        int editions = ShelfProofWorld.intEnv("SUCI_PROOF_MATCHER_EDITIONS", 1_200);
        System.out.println("shelf proof matcher: seed " + seed + ", " + editions + " Editions");
        Duration ttl = Duration.ofSeconds(1);
        try (ShelfTestDatabase db = ShelfTestDatabase.create()) {
            ShelfWorld w = new ShelfWorld(db.ds);
            PgShelves shelves = new PgShelves(db.ds, "test", TypeExpander.NONE);
            UUID id = shelves.create(cara(), new PgShelves.Draft("SHELF", RISK, "Matched", null, "DYNAMIC", POLICY, null)).id();
            ShelfBackfill b = new ShelfBackfill(db.ds, TypeExpander.NONE, "m0");
            ShelfBackfill.Claim k = b.claim(ShelfProofWorld.TTL).orElseThrow();
            assertEquals(ShelfBackfill.Outcome.ACTIVE, ShelfProofWorld.toEnd(b, k));
            int version = k.version();

            // cards committed after the backfill ended: only the matcher can match them, once they are published. Ten Volumes in Risk, two in Ops.
            PgDirectory dir = new PgDirectory(db.ds);
            List<UUID> vols = new ArrayList<>();
            for (int v = 0; v < 12; v++) {
                CallNumber cn = (v < 10 ? CREDIT : PAY).child("cn", "N" + v);
                dir.add(cn, NodeType.VOLUME, "Doc N" + v);
                vols.add(w.nodeId(cn));
            }
            ShelfProofWorld.bulkCards(db.ds, vols, Math.max(1, editions / vols.size()));
            List<UUID> cards = new ArrayList<>();
            Set<UUID> expected = new HashSet<>();
            try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT cc.card_id, cc.collected_meta ->> 't' = 'policy' "
                    + "AND n.ltree_path <@ ?::ltree FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE cc.volume_node_id = ANY (?::uuid[])")) {
                ps.setString(1, RISK.ltree());
                ps.setArray(2, c.createArrayOf("uuid", vols.toArray()));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        cards.add(rs.getObject(1, UUID.class));
                        if (rs.getBoolean(2)) {
                            expected.add(rs.getObject(1, UUID.class));
                        }
                    }
                }
            }
            Collections.shuffle(cards, new Random(seed));

            PgCluster cluster = new PgCluster(db.ds);
            cluster.join("m1", "a1", "t");
            cluster.join("m2", "a2", "t");
            AtomicBoolean stop = new AtomicBoolean(), secondHeld = new AtomicBoolean();
            AtomicReference<Throwable> trouble = new AtomicReference<>();
            AtomicInteger published = new AtomicInteger();
            Map<UUID, Instant> committedAt = new ConcurrentHashMap<>();

            Thread matcherThread = new Thread(() -> {
                try {
                    ShelfMatcher m = new ShelfMatcher(db.ds, cluster, TypeExpander.NONE, "m1", ttl);
                    boolean restarted = false;
                    while (!stop.get()) {
                        // halfway, the first node dies without a word (its lease is never given back); the second takes it once it runs out
                        if (!restarted && published.get() >= cards.size() / 2) {
                            m = new ShelfMatcher(db.ds, cluster, TypeExpander.NONE, "m2", ttl);
                            restarted = true;
                        }
                        ShelfMatcher.Run r = m.runOnce();
                        if (restarted && r.holder()) {
                            secondHeld.set(true);
                        }
                        Thread.sleep(10);
                    }
                } catch (Throwable t) {
                    trouble.compareAndSet(null, t);
                }
            }, "s13-proof-matcher");
            matcherThread.start();

            // four publishers; one transaction in twenty stays open 100 to 300 ms, so positions commit out of order
            int threads = 4;
            List<Thread> publishers = new ArrayList<>();
            long t0 = System.nanoTime();
            for (int t = 0; t < threads; t++) {
                List<UUID> mine = new ArrayList<>();
                for (int i = t; i < cards.size(); i += threads) {
                    mine.add(cards.get(i));
                }
                Random r = new Random(seed + t);
                Thread pub = new Thread(() -> {
                    // its own connection, not the pool's: four held-open publishers must not starve the matcher of connections
                    try (Connection c = DriverManager.getConnection(db.url, db.user, db.password);
                         PreparedStatement ps = c.prepareStatement("INSERT INTO " + SuciConfig.SCHEMA + ".edition_events (card_id, kind, actor) VALUES (?, 'PUBLISHED', 'test')")) {
                        c.setAutoCommit(false);
                        for (UUID card : mine) {
                            ps.setObject(1, card);
                            ps.executeUpdate();
                            int d = r.nextInt(20);
                            Thread.sleep(d == 0 ? 100 + r.nextInt(200) : d < 6 ? r.nextInt(20) : 0);
                            c.commit();
                            committedAt.put(card, Instant.now());
                            published.incrementAndGet();
                        }
                    } catch (Throwable e) {
                        trouble.compareAndSet(null, e);
                    }
                }, "s13-proof-publisher-" + t);
                publishers.add(pub);
                pub.start();
            }
            for (Thread pub : publishers) {
                pub.join(TimeUnit.MINUTES.toMillis(10));
            }
            double seconds = (System.nanoTime() - t0) / 1e9;
            // the matcher keeps running until it has caught up
            long last = w.count("SELECT COALESCE(max(position), 0) FROM publication_log");
            for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60); position(w) < last && System.nanoTime() < end;) {
                Thread.sleep(50);
            }
            stop.set(true);
            matcherThread.join(TimeUnit.SECONDS.toMillis(30));
            assertNull(trouble.get(), () -> "a publisher or the matcher failed: " + trouble.get());
            assertEquals(cards.size(), published.get());
            assertTrue(secondHeld.get(), "the second node took the lease over");
            assertEquals(last, position(w), "the matcher's position reached the log's last row");

            Set<UUID> got = new HashSet<>(ShelfProofWorld.matches(db.ds, id, version));
            Set<UUID> skipped = new HashSet<>(expected);
            skipped.removeAll(got);
            Set<UUID> wrong = new HashSet<>(got);
            wrong.removeAll(expected);
            assertTrue(skipped.isEmpty(), () -> "seed " + seed + ": the matcher skipped " + skipped.size() + " matching Editions");
            assertTrue(wrong.isEmpty(), () -> "seed " + seed + ": the matcher matched " + wrong.size() + " Editions the rule does not hold for");
            assertTrue(expected.size() > editions / 10, "the world had Editions to match");

            // the lag, recorded only: from the publishing commit to the matcher's transaction that recorded the match
            List<Long> lags = new ArrayList<>();
            try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT card_id, matched_at FROM shelf_matches WHERE shelf_id = ? "
                    + "AND version = ?")) {
                ps.setObject(1, id);
                ps.setInt(2, version);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Instant at = committedAt.get(rs.getObject(1, UUID.class));
                        if (at != null) {
                            lags.add(Math.max(0, Duration.between(at, rs.getObject(2, OffsetDateTime.class).toInstant()).toMillis()));
                        }
                    }
                }
            }
            Collections.sort(lags);
            ShelfProofWorld.figure(String.format(Locale.ROOT, "shelf.matcher.lag seed=%d editions=%d rate=%.0f/s matched=%d p50=%dms p95=%dms max=%dms "
                    + "(restart included; target p95 <= 5000 ms at 200/s with 2,000 rules, recorded only)", seed, cards.size(), cards.size() / seconds,
                    lags.size(), pct(lags, 50), pct(lags, 95), lags.isEmpty() ? 0 : lags.getLast()));
        }
    }

    // ---- figures ------------------------------------------------------------------------------------------------------------------

    @Test
    void aBackfillsTimeIsRecorded() throws SQLException {
        int cards = ShelfProofWorld.intEnv("SUCI_PROOF_FIGURE_CARDS", 20_000);
        try (ShelfTestDatabase db = ShelfTestDatabase.create()) {
            ShelfWorld w = new ShelfWorld(db.ds);
            List<UUID> vols = new ArrayList<>();
            for (CallNumber v : List.of(ShelfWorld.A, ShelfWorld.B, ShelfWorld.C, ShelfWorld.S1, ShelfWorld.P1)) {
                vols.add(w.nodeId(v));
            }
            ShelfProofWorld.bulkCards(db.ds, vols, Math.max(1, cards / vols.size()));
            w.exec("INSERT INTO edition_events (card_id, kind, actor) SELECT card_id, 'PUBLISHED', 'test' FROM catalog_cards");
            w.exec("ANALYZE");
            PgShelves shelves = new PgShelves(db.ds, "test", TypeExpander.NONE);
            UUID id = shelves.create(cara(), new PgShelves.Draft("SHELF", RISK, "Timed", null, "DYNAMIC", POLICY, null)).id();
            ShelfBackfill b = new ShelfBackfill(db.ds, TypeExpander.NONE, "timed");
            long t0 = System.nanoTime();
            ShelfBackfill.Claim k = b.claim(ShelfProofWorld.TTL).orElseThrow();
            assertEquals(ShelfBackfill.Outcome.ACTIVE, ShelfProofWorld.toEnd(b, k));
            long ms = Math.max(1, (System.nanoTime() - t0) / 1_000_000);
            long total = w.count("SELECT count(*) FROM catalog_cards");
            assertEquals("ACTIVE", shelves.get(cara(), id).state());
            ShelfProofWorld.figure(String.format(Locale.ROOT, "shelf.backfill.time cards=%d batch=%d ms=%d cardsPerSecond=%.0f projected1M=%.1fmin "
                    + "(target 10 min, recorded only)", total, ShelfBackfill.BATCH, ms, total * 1000.0 / ms, 1_000_000.0 / (total * 1000.0 / ms) / 60));
        }
    }

    // ---- small helpers ------------------------------------------------------------------------------------------------------------

    private static long position(ShelfWorld w) throws SQLException {
        return ShelfProofWorld.matcherPosition(w);
    }

    private static long pct(List<Long> sorted, int p) {
        if (sorted.isEmpty()) {
            return 0;
        }
        return sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(p / 100.0 * sorted.size()) - 1));
    }

    private static String text(ShelfTestDatabase db, String sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static Set<String> volumeIndex(ShelfTestDatabase db, UUID shelf, int version) throws SQLException {
        Set<String> out = new HashSet<>();
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT path_ord::text || ' ' || volume_node_id FROM shelf_volume_index "
                + "WHERE shelf_id = ? AND version = ?")) {
            ps.setObject(1, shelf);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    private static List<String> memberList(PgShelves shelves, Viewer v, UUID id) {
        return shelves.members(v, id, null, null, null, PgShelves.MAX_PAGE).members().stream().map(m -> m.callNumber() + "@" + m.editionNo()).toList();
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> all = Files.walk(root)) {
            for (Path p : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
