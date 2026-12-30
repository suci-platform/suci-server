// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.ash.suci.app.exam.ExamLibrary;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.eval.exam.Corpus;
import com.ash.suci.eval.exam.Exam;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgVectors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The R2 gate's two search checks that are tests (S12 contract, "R2 gate without benches", 2b and 2c), on the exam corpus embedded in this
 * server with the real model (so only with SUCI_TEST_EMBED_MODEL=1): the index route finds what the exact route finds (recall@10 at least
 * 0.9, counted by ties), and eight searches at once answer as each does alone. No time is asserted.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@DirtiesContext          // its pool is given back: the test server allows 100 connections
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_EMBED_MODEL", matches = "1")
class SearchGateServerTest {

    static final String EXAM_LIBRARY = "o=Library Exam", CARVED = "ou=generated," + EXAM_LIBRARY;
    static final List<String> READERS = List.of("eve", "carl", "nil");
    static final int CLIENTS = 8;

    static InServerFixture f;
    static boolean loaded;

    @Autowired
    MockMvc mvc;
    @Autowired
    ExamLibrary library;
    @Autowired
    QueryVectors vectors;
    @Autowired
    DataSource ds;
    final ObjectMapper json = new ObjectMapper();

    @BeforeAll
    static void needsTheModel() {
        InServerFixture.realModels();           // skips, or fails when required, before the server's context is built
    }

    @DynamicPropertySource
    static void setUp(DynamicPropertyRegistry registry) throws Exception {
        f = new InServerFixture(registry, "suci_searchgate_", InServerFixture.realModels());
        registry.add("suci.database.pool-size", () -> "24");
        // a lane left out as late would make two answers differ by the machine's load: this test asserts answers, never times
        registry.add("suci.search.lane-budget-millis", () -> "10000");
        registry.add("suci.search.concept-wait-millis", () -> "5000");
    }

    @AfterAll
    static void tearDown() {
        loaded = false;
        if (f != null) {
            f.drop();
        }
    }

    static List<Exam.SearchItem> questions() {
        return Exam.load(Corpus.Source.classpath(), "search-scenarios").searchItems();
    }

    /** The exam corpus in the exam Library, every passage with its vector; then the three readers. */
    void load() throws Exception {
        if (loaded) {
            return;
        }
        JsonNode ready = null;
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            ready = json.readTree(mvc.perform(get("/api/v1/health/ready")).andReturn().getResponse().getContentAsString());
            if (!"loading".equals(ready.path("embedder").path("state").asText())) {
                break;
            }
            Thread.sleep(200);
        }
        assertEquals("ready", ready == null ? "" : ready.path("embedder").path("state").asText(), String.valueOf(ready));
        Corpus.Source src = Corpus.Source.classpath();
        Corpus corpus = Corpus.open(src, Exam.load(src, "search-scenarios").corpusLock());
        corpus.verify();
        library.prepare(corpus);
        awaitVectors(Corpus.documents(corpus.files().keySet()).size());
        try (HikariDataSource seed = Database.open(new SuciConfig.Database(f.url, f.user, f.pw, 1), "grant")) {
            PgAccessControl ac = new PgAccessControl(seed);
            Instant before = Instant.now().minusSeconds(60);
            for (String p : READERS) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
            }
            // eve reads every Library of the installation (the fixture's Bank and the exam Library), carl one wing, nil nothing
            ac.assignRole("eve", "reader", CallNumber.parse("o=Bank"), before, "setup");
            ac.assignRole("eve", "reader", CallNumber.parse(EXAM_LIBRARY), before, "setup");
            ac.assignRole("carl", "reader", CallNumber.parse(CARVED), before, "setup");
        }
        loaded = true;
    }

    void awaitVectors(int documents) throws Exception {
        long until = System.nanoTime() + TimeUnit.MINUTES.toNanos(15);
        String seen = "";
        int same = 0;
        while (System.nanoTime() < until) {
            String now = f.sql("SELECT count(*) FILTER (WHERE state IN ('READY','CLAIMED')) || ' ' || count(*) FILTER (WHERE state = 'DONE') || ' ' "
                    + "|| count(*) FILTER (WHERE state = 'FAILED') || ' ' || (SELECT count(*) FROM suci.chunk_index WHERE embedding IS NULL) || ' ' "
                    + "|| (SELECT count(*) FROM suci.chunk_index) FROM suci.work_queue WHERE kind = 'embed'").getFirst();
            String[] n = now.split(" ");
            assertEquals("0", n[2], "an embed job failed: " + now);
            boolean done = n[0].equals("0") && Integer.parseInt(n[1]) >= documents && n[3].equals("0") && !n[4].equals("0");
            same = done && now.equals(seen) ? same + 1 : 0;
            seen = now;
            if (same >= 4) {
                return;
            }
            Thread.sleep(500);
        }
        throw new AssertionError("the exam corpus was not embedded (pending, done, failed, without a vector, passages): " + seen);
    }

    @Test
    void theIndexRouteFindsWhatTheExactRouteFinds() throws Exception {
        load();
        SubtreeScope all = new SubtreeScope(List.of(CallNumber.parse("o=Bank"), CallNumber.parse(EXAM_LIBRARY)), List.of());
        PgVectors.Model model = Jdbc.tx(ds, PgVectors::model);
        double sum = 0;
        List<Exam.SearchItem> items = questions();
        assertEquals(56, items.size());
        for (Exam.SearchItem item : items) {
            String vector = vectors.of(item.query(), model).orElseThrow(() -> new AssertionError("no vector for " + item.id()));
            KeywordSearch.Scope scope = Jdbc.tx(ds, c -> KeywordSearch.planned(c, new KeywordSearch.Scope(all, null, null), LibrarySearch.MOST_COUNTED));
            assertTrue(scope.everything(), "the reader of every Library takes the index route");
            List<Long> index = Jdbc.tx(ds, c -> {
                run(c, "SET LOCAL enable_sort = off");              // on a corpus this small the planner would otherwise read and sort
                List<Long> got = MeaningLane.nearest(c, scope, vector, model.id(), MeaningLane.Route.UNFILTERED, MeaningLane.RERANK, MeaningLane.EF_SEARCH);
                String plan = explain(c, MeaningLane.statement(c, scope, vector, model.id(), MeaningLane.Route.UNFILTERED, MeaningLane.RERANK));
                assertTrue(plan.contains("_embedding_idx"), "the index route reads the HNSW index: " + plan);
                return got;
            });
            List<Long> exact = Jdbc.tx(ds, c -> MeaningLane.nearest(c, scope, vector, model.id(), MeaningLane.Route.EXACT, MeaningLane.RERANK));
            List<Long> found = ten(index), reference = ten(exact);
            assertFalse(reference.isEmpty(), item.id());
            List<Long> asked = new ArrayList<>(found);
            asked.add(reference.getLast());
            Map<Long, Double> far = distances(asked, vector);
            double tenth = far.get(reference.getLast());
            Set<Long> top = new HashSet<>(reference);
            long hits = found.stream().filter(id -> top.contains(id) || SearchBenchRun.ties(far.get(id), tenth)).count();
            sum += Math.min(hits, top.size()) / (double) top.size();
        }
        double recall = sum / items.size();
        System.out.println("recall@10 of the index route on the exam corpus: " + recall);
        assertTrue(recall >= 0.9, "recall@10 of the index route is " + recall);
    }

    @Test
    void eightSearchesAtOnceAnswerAsOneAlone() throws Exception {
        load();
        List<Exam.SearchItem> items = questions();
        long before = audited();
        Map<String, JsonNode> alone = new HashMap<>();
        for (String who : READERS) {
            for (Exam.SearchItem item : items) {
                alone.put(who + " " + item.id(), ask(who, item));
            }
        }
        assertTrue(items.stream().anyMatch(i -> !alone.get("eve " + i.id()).path("hits").isEmpty()), "the reader of every Library is answered");
        assertTrue(items.stream().anyMatch(i -> !alone.get("carl " + i.id()).path("hits").isEmpty()), "the carved reader is answered");
        for (Exam.SearchItem item : items) {
            assertTrue(alone.get("nil " + item.id()).path("hits").isEmpty(), "nil sees nothing: " + item.id());
            assertEquals("multilingual-e5-small", alone.get("eve " + item.id()).path("embedModel").asText(), "searched by meaning too: " + item.id());
        }
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<String>>> clients = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(CLIENTS)) {
            for (int i = 0; i < CLIENTS; i++) {
                String who = READERS.get(i % READERS.size());          // at most 3 of a reader's at once, under the 4 a person may run
                clients.add(pool.submit(() -> {
                    start.await();
                    List<String> different = new ArrayList<>();
                    for (Exam.SearchItem item : items) {
                        JsonNode got = ask(who, item);
                        if (!got.equals(alone.get(who + " " + item.id()))) {
                            different.add(who + " " + item.id() + ": " + got);
                        }
                    }
                    return different;
                }));
            }
            start.countDown();
            for (Future<List<String>> client : clients) {
                assertEquals(List.of(), client.get(10, TimeUnit.MINUTES), "every answer equals the same search asked alone");
            }
        }
        assertEquals((long) (READERS.size() + CLIENTS) * items.size(), audited() - before, "one audit line a search");
    }

    /** One search's answer, without the instants it was asked at. Any status but 200 fails, a 5xx among them. */
    private JsonNode ask(String who, Exam.SearchItem item) throws Exception {
        var r = mvc.perform(post("/api/v1/search").header("Authorization", InServerFixture.bearer(who)).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("query", item.query())))).andReturn().getResponse();
        assertEquals(200, r.getStatus(), who + " " + item.id() + ": " + r.getContentAsString());
        ObjectNode answer = (ObjectNode) json.readTree(r.getContentAsString(StandardCharsets.UTF_8));
        answer.remove("validAt");
        answer.remove("knownAt");
        return answer;
    }

    private static long audited() throws Exception {
        return Long.parseLong(f.sql("SELECT count(*)::text FROM suci.audit_log WHERE action = 'search.query' AND principal_id IN ('eve', 'carl', 'nil')").getFirst());
    }

    private static List<Long> ten(List<Long> ids) {
        return ids.subList(0, Math.min(10, ids.size()));
    }

    private Map<Long, Double> distances(List<Long> ids, String vector) {
        return Jdbc.tx(ds, c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT chunk_id, (embedding <#> ?::halfvec)::float8 FROM chunk_vectors WHERE chunk_id = ANY (?)")) {
                ps.setString(1, vector);
                ps.setArray(2, c.createArrayOf("bigint", ids.toArray()));
                Map<Long, Double> out = new HashMap<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.put(rs.getLong(1), rs.getDouble(2));
                    }
                }
                return out;
            }
        });
    }

    private static void run(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static String explain(Connection c, MeaningLane.Sql sql) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("EXPLAIN " + sql.text())) {
            MeaningLane.bind(c, ps, sql.args());
            StringBuilder out = new StringBuilder();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.append(rs.getString(1)).append('\n');
                }
            }
            return out.toString();
        }
    }
}
