// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.DropDatabaseAfterClose;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestExecutionListeners;

/**
 * The feed's gate items (S12 §6 item 4) at small scale, and its leakage: no event is lost when commits come out of position order; a consumer
 * killed and resumed from an older cursor sees duplicates only; a long transaction makes the feed wait and never skip; and a reader learns nothing
 * of hidden events from what a page holds, how many pages there are, the cursor or how long a call takes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
// its database is dropped after its server has stopped, never beside it (the teardown flake, S13 §0): DropDatabaseAfterClose says why
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestExecutionListeners(listeners = DropDatabaseAfterClose.class, mergeMode = TestExecutionListeners.MergeMode.MERGE_WITH_DEFAULTS)
class FeedGateServerTest extends FeedTestBase {

    static final String ONTOLOGY = "ontology.published";

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        world(registry, "suci_feedgate_");
    }

    void ontology(Connection c, String subject) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO publication_log (kind, subject) VALUES ('ONTOLOGY_PUBLISHED', ?)")) {
            ps.setString(1, subject);
            ps.executeUpdate();
        }
    }

    void ontology(String subject) throws Exception {
        try (Connection c = ds.getConnection()) {
            ontology(c, subject);
        }
    }

    static Set<String> subjects(List<JsonNode> events, String prefix) {
        Set<String> out = new HashSet<>();
        for (JsonNode e : events) {
            if (e.path("subject").asText("").startsWith(prefix)) {
                out.add(e.path("subject").asText());
            }
        }
        return out;
    }

    @Test
    void noEventIsLostWhenCommitsComeOutOfOrder() throws Exception {
        String cursor = start("rita", "kinds", ONTOLOGY);
        int writers = 8, each = 40;
        Set<String> committed = ConcurrentHashMap.newKeySet(), rolledBack = ConcurrentHashMap.newKeySet();
        Map<String, String> idOf = new ConcurrentHashMap<>();
        List<JsonNode> seen = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean writing = new AtomicBoolean(true);
        ExecutorService pool = Executors.newFixedThreadPool(writers + 1);
        try {
            // a consumer reads while the writers commit in an order that is not their positions'
            Future<String> consumer = pool.submit(() -> {
                String at = cursor;
                while (writing.get()) {
                    Answer a = ask("rita", "/api/v1/feed", "cursor", at, "limit", "500");
                    a.body().path("events").forEach(seen::add);
                    at = a.body().path("cursor").asText();
                }
                return at;
            });
            List<Future<?>> done = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                int me = w;
                done.add(pool.submit(() -> {
                    Random r = new Random(me);
                    for (int i = 0; i < each; i++) {
                        String subject = "ooo-" + me + "-" + i;
                        try (Connection c = ds.getConnection()) {
                            c.setAutoCommit(false);
                            ontology(c, subject);
                            Thread.sleep(r.nextInt(30));
                            if (r.nextInt(10) == 0) {
                                c.rollback();
                                rolledBack.add(subject);
                            } else {
                                c.commit();
                                committed.add(subject);
                            }
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> f : done) {
                f.get();
            }
            writing.set(false);
            String at = consumer.get();
            Drained rest = drainUntil("rita", at, e -> {
                Set<String> all = subjects(seen, "ooo-");
                all.addAll(subjects(e, "ooo-"));
                return all.containsAll(committed);
            });
            seen.addAll(rest.events());
        } finally {
            // the consumer stops and every writer has given its connection back before the test ends, whatever failed
            writing.set(false);
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS), "the writers and the consumer stopped");
        }
        Set<String> got = subjects(seen, "ooo-");
        assertTrue(got.containsAll(committed), "lost: " + diff(committed, got));
        assertTrue(Collections.disjoint(got, rolledBack), "a rolled-back row is never told");
        for (JsonNode e : seen) {
            String before = idOf.putIfAbsent(e.path("subject").asText(), e.path("eventId").asText());
            assertTrue(before == null || before.equals(e.path("eventId").asText()), "one event, one id");
        }
        assertFalse(committed.isEmpty());
    }

    @Test
    void aConsumerKilledAndResumedSeesDuplicatesOnly() throws Exception {
        String cursor = start("rita", "kinds", ONTOLOGY);
        Set<String> written = new HashSet<>();
        try (Connection c = ds.getConnection()) {
            for (int i = 0; i < 150; i++) {
                ontology(c, "kr-" + i);
                written.add("kr-" + i);
            }
        }
        List<JsonNode> seen = new ArrayList<>();
        String saved = cursor, at = cursor;
        int pages = 0;
        boolean killed = false;
        while (true) {
            Answer a = ask("rita", "/api/v1/feed", "cursor", at, "limit", "7");
            pages++;
            a.body().path("events").forEach(seen::add);
            at = a.body().path("cursor").asText();
            if (pages % 4 == 0) {
                saved = at;                              // the consumer records its cursor only now and then
            }
            if (!killed && pages == 10) {
                killed = true;
                at = saved;                              // killed: what it read since its last record is read again
                continue;
            }
            if (a.body().path("events").isEmpty() && subjects(seen, "kr-").containsAll(written)) {
                break;
            }
            assertTrue(pages < 500, "the consumer never caught up");
        }
        Map<String, Set<String>> ids = new HashMap<>();
        int duplicates = 0;
        for (JsonNode e : seen) {
            if (e.path("subject").asText().startsWith("kr-") && !ids.computeIfAbsent(e.path("subject").asText(), k -> new HashSet<>()).add(e.path("eventId").asText())) {
                duplicates++;
            }
        }
        assertEquals(written, ids.keySet(), "nothing lost");
        assertTrue(ids.values().stream().allMatch(s -> s.size() == 1), "a duplicate carries the same id, so the consumer drops it");
        assertTrue(duplicates > 0, "the replay told some events again");
    }

    @Test
    void aLongTransactionMakesTheFeedWaitAndNeverSkip() throws Exception {
        String cursor = start("rita", "kinds", ONTOLOGY);
        Drained quiet = drain("rita", cursor);
        try (Connection longOne = ds.getConnection()) {
            longOne.setAutoCommit(false);
            ontology(longOne, "long-0");                     // takes its position first, commits last
            for (int i = 0; i < 5; i++) {
                ontology("after-" + i);
            }
            Thread.sleep(200);
            Drained waiting = drain("rita", quiet.cursor());
            assertTrue(subjects(waiting.events(), "after-").isEmpty(), "rows after a running transaction are not served yet");
            assertTrue(subjects(waiting.events(), "long-").isEmpty());
            longOne.commit();
            Drained d = drainUntil("rita", waiting.cursor(), e -> subjects(e, "after-").size() == 5 && subjects(e, "long-").size() == 1);
            List<String> order = d.events().stream().map(e -> e.path("subject").asText()).filter(s -> s.startsWith("long-") || s.startsWith("after-")).toList();
            assertEquals(List.of("long-0", "after-0", "after-1", "after-2", "after-3", "after-4"), order, "in position order, nothing skipped");
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------ leakage

    /** What a reader observes of a stretch of the log: each page's visible subjects (without the world's name), the cursors' lengths, the time. */
    record Observed(List<List<String>> pages, Set<Integer> cursorLengths, List<Long> nanos) {
    }

    /**
     * Writes 160 rows: a visible ontology event at every 16th, and in between rows of one hidden sort. Every world has as many rows, so only what
     * is hidden differs.
     */
    Observed world(String name, Hidden hidden) throws Exception {
        String cursor = drain("rita", start("rita")).cursor();
        try (Connection c = ds.getConnection()) {
            for (int i = 0; i < 160; i++) {
                if (i % 16 == 0) {
                    ontology(c, "vis-" + name + "-" + (i / 16));
                } else {
                    hidden.write(c, i);
                }
            }
        }
        settle();
        List<List<String>> pages = new ArrayList<>();
        Set<Integer> lengths = new HashSet<>();
        List<Long> nanos = new ArrayList<>();
        String at = cursor;
        long last = position(at);
        while (true) {
            Answer a = ask("rita", "/api/v1/feed", "cursor", at, "limit", "500");
            nanos.add(a.nanos());
            List<String> page = new ArrayList<>();
            for (JsonNode e : a.body().path("events")) {
                page.add(e.path("kind").asText() + " " + e.path("subject").asText("").replace("-" + name + "-", "-") + " " + e.path("callNumber").asText(""));
            }
            pages.add(page);
            at = a.body().path("cursor").asText();
            lengths.add(at.length());
            long now = position(at);
            if (page.isEmpty() && now == last) {
                break;
            }
            last = now;
        }
        return new Observed(pages, lengths, nanos);
    }

    /**
     * Waits until every row written so far is below the shared horizon. The test PostgreSQL is shared with other builds, whose transactions hold
     * the horizon back for a while; reading before it passes would cut the pages where those transactions happened to end, not where the
     * windows do.
     */
    void settle() throws Exception {
        long end = System.nanoTime() + 120_000_000_000L;
        try (java.sql.Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            long head;
            try (var st = c.createStatement(); var rs = st.executeQuery("SELECT max(position) FROM publication_log")) {
                rs.next();
                head = rs.getLong(1);
            }
            FeedSubscriptions.Settled at = new FeedSubscriptions.Settled(head - 1_000, null);
            while (true) {
                at = FeedSubscriptions.walk(c, at, 1_000);
                if (at.position() >= head) {
                    return;
                }
                assertTrue(System.nanoTime() < end, "the shared horizon did not pass in two minutes");
                Thread.sleep(50);
            }
        }
    }

    interface Hidden {
        void write(Connection c, int i) throws Exception;
    }

    @Test
    void aReaderLearnsNothingOfHiddenEvents() throws Exception {
        String sealed = "cn=LeakSealed," + SEALED, open = "cn=LeakOpen," + OPEN, future = "cn=LeakFuture," + OPEN;
        volume(sealed);
        volume(open);
        volume(future);
        UUID openCard = publish(open, 1);
        int[] version = {0, 0};
        Map<String, Hidden> worlds = new LinkedHashMap<>();
        // Editions of a Stack the reader is denied
        worlds.put("sealed", (c, i) -> edition(sealed, ++version[0], true, null, null));
        // legal holds on a document the reader reads: only curators hear of them
        worlds.put("holds", (c, i) -> event(c, openCard, i % 2 == 1 ? "HELD" : "UNHELD"));
        // Editions published but not yet effective: the reader's view does not change
        worlds.put("future", (c, i) -> edition(future, ++version[1], true, "2099-01-01T00:00:00Z", null));
        // events for another audience
        worlds.put("exams", (c, i) -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO publication_log (kind, subject) VALUES ('EXAM_COMPLETED', ?)")) {
                ps.setString(1, UUID.randomUUID().toString());
                ps.executeUpdate();
            }
        });
        Map<String, Observed> seen = new LinkedHashMap<>();
        for (Map.Entry<String, Hidden> w : worlds.entrySet()) {
            seen.put(w.getKey(), world(w.getKey(), w.getValue()));
        }
        Observed first = seen.get("sealed");
        assertEquals(10, first.pages().stream().mapToInt(List::size).sum(), "every visible event is told: " + first.pages());
        assertEquals(1, first.cursorLengths().size(), "a cursor always has the same length");
        for (Map.Entry<String, Observed> o : seen.entrySet()) {
            assertEquals(first.pages(), o.getValue().pages(), o.getKey() + ": the same pages, page for page");
            assertEquals(first.cursorLengths(), o.getValue().cursorLengths(), o.getKey());
        }
        // time: every reply ends on the same step, so the hidden sort shows in no median beyond a step
        int step = 50;
        long reference = median(first.nanos());
        for (Map.Entry<String, Observed> o : seen.entrySet()) {
            long m = median(o.getValue().nanos());
            assertTrue(Math.abs(m - reference) < step * 1_000_000L, o.getKey() + ": median " + m / 1_000_000 + " ms against " + reference / 1_000_000 + " ms");
        }
    }

    static long median(List<Long> values) {
        List<Long> v = new ArrayList<>(values);
        Collections.sort(v);
        return v.get(v.size() / 2);
    }

    static Set<String> diff(Set<String> a, Set<String> b) {
        Set<String> out = new HashSet<>(a);
        out.removeAll(b);
        return out;
    }
}
