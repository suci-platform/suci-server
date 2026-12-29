// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.eval.gate.GateParts;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * R2 gate, S12 §6 item 4, through the feed's own door: {@code SUCI_R2_FEED_POSITIONS} positions (the gate runs 1,000,000; a build runs 3,000)
 * written by 8 writers whose transactions take positions in one order and commit in another, some rolled back (gaps); a long transaction
 * holding one position for {@code SUCI_R2_FEED_HOLD_MS} (default 2,000) while the others go on; and two readers following one feed each while it
 * is written:
 * <ul>
 * <li>a straight reader, which must be told every committed event once and nothing else, and whose cursor must not pass the long
 * transaction's position while it runs;</li>
 * <li>a reader that is killed now and then: it keeps its cursor only every few pages, and on a kill goes back to the last cursor it kept, as a
 * client that crashed would; what it is told again must be exact duplicates (same event id), and nothing may be lost.</li>
 * </ul>
 * Writes {@code feed.json} for the gate ({@link GateParts}). The positions, holds and figures are the gate's; this test fails on any loss.
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class R2GateFeedServerTest extends FeedTestBase {

    static final long MARK = 0x5232_4741_5445L;            // "R2GATE": the high bits of every subject this test writes
    static final int WRITERS = 8, PAGE = 500;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        world(registry, "suci_r2feed_");
        registry.add("suci.feed.window", () -> "5000");
    }

    static long env(String name, long dflt) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? dflt : Long.parseLong(v.strip());
    }

    static String subject(long seq) {
        return new UUID(MARK, seq).toString();
    }

    static long seq(String subject) {
        UUID u = UUID.fromString(subject);
        return u.getMostSignificantBits() == MARK ? u.getLeastSignificantBits() : -1;
    }

    // shared between the writers and the readers
    final AtomicLong taken = new AtomicLong(), nextSeq = new AtomicLong(1), rolledBack = new AtomicLong(), outOfOrder = new AtomicLong(),
            maxCommitted = new AtomicLong(), committedCount = new AtomicLong();
    final BitSet committed = new BitSet();
    final AtomicBoolean writing = new AtomicBoolean(true), holding = new AtomicBoolean(false);
    final AtomicLong longPosition = new AtomicLong(Long.MAX_VALUE), maxWhileHeld = new AtomicLong(-1), seenWhileHeld = new AtomicLong();
    volatile long longSeq = -1;

    void commitSeqs(List<Long> seqs) {
        synchronized (committed) {
            seqs.forEach(s -> committed.set(Math.toIntExact(s)));
        }
        committedCount.addAndGet(seqs.size());
    }

    long insert(Connection c, long seq) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO publication_log (kind, subject) VALUES ('EXAM_COMPLETED', ?) RETURNING position")) {
            ps.setString(1, subject(seq));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /** The rows of one batch in one statement; the lowest and highest position they took. */
    long[] insert(Connection c, List<Long> seqs) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("WITH w AS (INSERT INTO publication_log (kind, subject) SELECT 'EXAM_COMPLETED', s "
                + "FROM unnest(?::text[]) AS s RETURNING position) SELECT min(position), max(position) FROM w")) {
            ps.setArray(1, c.createArrayOf("text", seqs.stream().map(R2GateFeedServerTest::subject).toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new long[] {rs.getLong(1), rs.getLong(2)};
            }
        }
    }

    /** One writer: transactions of {@code batch} positions, committed after a short random pause (so commits leave position order), 2% rolled back. */
    void writer(long target, int batch, long seed) throws Exception {
        SplittableRandom r = new SplittableRandom(seed);
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            while (taken.getAndAdd(batch) < target) {
                List<Long> seqs = new ArrayList<>(batch);
                for (int i = 0; i < batch; i++) {
                    seqs.add(nextSeq.getAndIncrement());
                }
                long[] range = insert(c, seqs);              // one statement: the writers' positions still interleave
                long lo = range[0], hi = range[1];
                if (r.nextInt(10) < 3) {
                    Thread.sleep(r.nextInt(3));
                }
                if (r.nextInt(100) < 2) {
                    c.rollback();
                    rolledBack.addAndGet(batch);
                    continue;
                }
                long before = maxCommitted.get();          // a higher position already committed: this commit comes out of position order
                c.commit();
                if (lo < before) {
                    outOfOrder.incrementAndGet();
                }
                final long top = hi;
                maxCommitted.accumulateAndGet(top, Math::max);
                commitSeqs(seqs);
            }
        }
    }

    /** The long transaction: one position held while the writers go on, once a third of the positions are taken. */
    void longTransaction(long target, long holdMs) throws Exception {
        while (taken.get() < target / 3 && writing.get()) {
            Thread.sleep(5);
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            long s = nextSeq.getAndIncrement();
            longPosition.set(insert(c, s));
            longSeq = s;
            holding.set(true);
            Thread.sleep(holdMs);
            holding.set(false);
            c.commit();
            commitSeqs(List.of(s));
        }
    }

    record Page(List<JsonNode> events, String cursor) {
    }

    Page pull(String cursor) throws Exception {
        Answer a = ask("vic", "/api/v1/feed", "cursor", cursor, "limit", String.valueOf(PAGE));
        if (a.status() != 200) {
            throw new IllegalStateException("the feed answered " + a.status() + ": " + a.text());
        }
        List<JsonNode> events = new ArrayList<>();
        a.body().path("events").forEach(events::add);
        return new Page(events, a.body().path("cursor").asText());
    }

    /** Whether a reader is done: writing has ended and it has every committed event, or it made no progress for a minute after writing ended. */
    static boolean done(boolean writingEnded, long have, long committed, long idleSince) {
        return writingEnded && (have >= committed || System.nanoTime() - idleSince > 60_000_000_000L);
    }

    /** The straight reader: every event once; the cursor never past the long transaction's position while it runs. */
    Map<String, Object> straight(String cursor) throws Exception {
        BitSet seen = new BitSet();
        long told = 0, duplicates = 0, unknown = 0, idle = System.nanoTime();
        String at = cursor;
        while (true) {
            boolean heldBefore = holding.get();
            Page p = pull(at);
            if (heldBefore && holding.get()) {
                seenWhileHeld.incrementAndGet();
                maxWhileHeld.accumulateAndGet(position(p.cursor()), Math::max);
            }
            for (JsonNode e : p.events()) {
                told++;
                long s = seq(e.path("subject").asText());
                if (s < 0 || !isCommitted(s)) {
                    unknown++;
                } else if (seen.get(Math.toIntExact(s))) {
                    duplicates++;
                } else {
                    seen.set(Math.toIntExact(s));
                }
            }
            if (!p.events().isEmpty()) {
                idle = System.nanoTime();
            }
            at = p.cursor();
            if (p.events().isEmpty() && done(!writing.get(), seen.cardinality(), committedCount.get(), idle)) {
                break;
            }
            if (p.events().isEmpty()) {
                Thread.sleep(20);
            }
        }
        long lost = lost(seen);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("told", told);
        m.put("lost", lost);
        m.put("duplicates", duplicates);
        m.put("unknown", unknown);
        m.put("longEventTold", longSeq > 0 && seen.get(Math.toIntExact(longSeq)) ? 1 : 0);
        return m;
    }

    boolean isCommitted(long s) {
        synchronized (committed) {
            return committed.get(Math.toIntExact(s));
        }
    }

    long lost(BitSet seen) {
        synchronized (committed) {
            BitSet missing = (BitSet) committed.clone();
            missing.andNot(seen);
            return missing.cardinality();
        }
    }

    /** The reader that is killed: keeps its cursor every 3 pages, and on a kill (1 page in 8) goes back to the cursor it kept. */
    Map<String, Object> killed(String cursor, long seed) throws Exception {
        SplittableRandom r = new SplittableRandom(seed);
        BitSet seen = new BitSet();
        Map<Long, Integer> idHash = new java.util.HashMap<>();
        long received = 0, repeats = 0, notDuplicates = 0, unknown = 0, kills = 0, idle = System.nanoTime();
        String kept = cursor, at = cursor;
        int sinceKept = 0;
        while (true) {
            Page p = pull(at);
            for (JsonNode e : p.events()) {
                received++;
                long s = seq(e.path("subject").asText());
                if (s < 0 || !isCommitted(s)) {
                    unknown++;
                    continue;
                }
                int id = e.path("eventId").asText().hashCode() * 31 + e.path("kind").asText().hashCode();
                Integer before = idHash.putIfAbsent(s, id);
                if (before != null) {
                    repeats++;
                    if (before != id) {
                        notDuplicates++;
                    }
                }
                seen.set(Math.toIntExact(s));
            }
            if (!p.events().isEmpty()) {
                idle = System.nanoTime();
            }
            at = p.cursor();
            if (p.events().isEmpty() && done(!writing.get(), seen.cardinality(), committedCount.get(), idle)) {
                break;
            }
            if (!p.events().isEmpty() && r.nextInt(8) == 0) {
                kills++;                                       // crashed before keeping what it was told since the last cursor it kept
                at = kept;
                sinceKept = 0;
            } else if (++sinceKept >= 3) {
                kept = at;
                sinceKept = 0;
            }
            if (p.events().isEmpty()) {
                Thread.sleep(20);
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kills", kills);
        m.put("received", received);
        m.put("replayed", repeats);
        m.put("lost", lost(seen));
        m.put("notDuplicates", notDuplicates);
        m.put("unknown", unknown);
        return m;
    }

    @Test
    void noEventIsLostAReplayRepeatsOnlyAndALongTransactionIsWaitedFor() throws Exception {
        long target = env("SUCI_R2_FEED_POSITIONS", 3_000), holdMs = env("SUCI_R2_FEED_HOLD_MS", 2_000);
        int batch = (int) Math.max(2, Math.min(50, target / 200));
        String a = start("vic", "kinds", "exam.completed"), b = start("vic", "kinds", "exam.completed");
        long t0 = System.nanoTime();
        ExecutorService pool = Executors.newFixedThreadPool(WRITERS + 3, Thread.ofPlatform().name("r2-feed-", 0).factory());
        try {
            List<Future<?>> writers = new ArrayList<>();
            for (int w = 0; w < WRITERS; w++) {
                long seed = 1000 + w;
                writers.add(pool.submit(() -> {
                    writer(target, batch, seed);
                    return null;
                }));
            }
            Future<?> hold = pool.submit(() -> {
                longTransaction(target, holdMs);
                return null;
            });
            Future<Map<String, Object>> straight = pool.submit(() -> straight(a));
            Future<Map<String, Object>> killed = pool.submit(() -> killed(b, 7));
            for (Future<?> w : writers) {
                w.get();
            }
            hold.get();
            writing.set(false);
            Map<String, Object> s = straight.get(), k = killed.get();
            double seconds = (System.nanoTime() - t0) / 1e9;

            Map<String, Object> longTx = new LinkedHashMap<>();
            longTx.put("position", longPosition.get());
            longTx.put("heldMs", holdMs);
            longTx.put("pagesReadWhileHeld", seenWhileHeld.get());
            longTx.put("maxCursorPositionWhileHeld", maxWhileHeld.get());
            longTx.put("waited", seenWhileHeld.get() > 0 && maxWhileHeld.get() < longPosition.get());
            longTx.put("told", s.get("longEventTold"));
            Map<String, Object> part = new LinkedHashMap<>();
            part.put("positions", nextSeq.get() - 1);
            part.put("writers", WRITERS);
            part.put("batch", batch);
            part.put("committedEvents", committedCount.get());
            part.put("rolledBackPositions", rolledBack.get());
            part.put("outOfOrderCommits", outOfOrder.get());
            part.put("seconds", Math.round(seconds * 10) / 10.0);
            part.put("straight", s);
            part.put("resume", k);
            part.put("longTransaction", longTx);
            part.put("path", "GET /api/v1/feed through the server (MockMvc), limit " + PAGE + ", window 5000");
            GateParts.write(GateParts.dir(), "feed", part);

            assertEquals(0L, s.get("lost"), "the straight reader lost events: " + part);
            assertEquals(0L, s.get("duplicates"), String.valueOf(part));
            assertEquals(0L, s.get("unknown"), String.valueOf(part));
            assertEquals(0L, k.get("lost"), "the killed reader lost events: " + part);
            assertEquals(0L, k.get("notDuplicates"), String.valueOf(part));
            assertTrue((Long) k.get("kills") > 0, String.valueOf(part));
            assertTrue((Boolean) longTx.get("waited"), "the feed passed the long transaction's position while it ran: " + part);
            assertEquals(1, longTx.get("told"), String.valueOf(part));
        } finally {
            writing.set(false);
            holding.set(false);
            pool.shutdownNow();
            pool.awaitTermination(30, TimeUnit.SECONDS);
        }
    }
}
