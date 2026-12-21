// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The embed job, end to end, against a stand-in for the ML worker (Sprint 11): publication never waits for it; what the worker is asked for is the
 * title, the headings and the text, from the pinned model; an answer that is not what was asked for is not stored; a shred while the worker
 * computes leaves no vector.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class EmbedServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-embed11";
    static final String RISK = "ou=Risk,o=Bank", CREDIT = "ou=Credit," + RISK, OPS = "ou=Ops,o=Bank", OPS_STACK = "ou=Desk," + OPS;
    static final String RUN = HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;
    static FakeEmbedServer worker;

    @Autowired
    MockMvc mvc;
    @Autowired
    PgEditionKeys keys;
    @Autowired
    ReindexSweeper sweeper;
    @Autowired
    ReindexJob reindex;
    @Autowired
    com.ash.suci.app.editions.EditionService editions;
    @Autowired
    javax.sql.DataSource pool;
    final ObjectMapper json = new ObjectMapper();

    static String volume(String stack, String v) {
        return "cn=" + v + "," + stack;
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_embed_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(CREDIT), NodeType.STACK, "Credit");
            dir.add(CallNumber.parse(OPS), NodeType.WING, "Ops");
            dir.add(CallNumber.parse(OPS_STACK), NodeType.STACK, "Desk");
            for (String v : List.of("Sealed", "Plain", "Down", "Bad", "Shred", "Again", "Race", "OffRace", "Busy", "Fresh")) {
                dir.add(CallNumber.parse(volume(CREDIT, v)), NodeType.VOLUME, v);
            }
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                st.execute("INSERT INTO encryption_policies (node_id, mode, set_by) SELECT node_id, 'NONE', 'setup' FROM library_nodes "
                        + "WHERE call_number IN ('" + volume(CREDIT, "Plain") + "')");     // a Volume whose Editions have no key
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"wes", "writer", "o=Bank"}, new String[] {"rita", "reader", RISK}, new String[] {"adam", "admin", RISK},
                    new String[] {"cleo", "compliance-officer", "o=Bank"},
                    new String[] {"olga", "reader", OPS}, new String[] {"noah", null, null})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                if (p[1] != null) {
                    ac.assignRole(p[0], p[1], CallNumber.parse(p[2]), before, "setup");
                }
            }
        }
        registry.add("suci.node.id", () -> "embed-1");
        registry.add("suci.node.address", () -> "http://localhost:19494");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-embed-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.dock.poll-millis", () -> "200");
        worker = new FakeEmbedServer();
        registry.add("suci.search.embed.endpoint", () -> worker.endpoint());
        registry.add("suci.search.embed.attempts", () -> "1");
        registry.add("suci.search.embed.batch", () -> "1");
        registry.add("suci.dock.max-attempts", () -> "8");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            } catch (Exception ignored) {
                // a throwaway database on a test server
            }
        }));
    }

    @AfterAll
    static void cleanUp() throws Exception {
        if (worker != null) {
            worker.close();
        }
        if (testHome != null && java.nio.file.Files.exists(testHome)) {
            try (var all = java.nio.file.Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    java.nio.file.Files.deleteIfExists(f);
                }
            }
        }
    }

    static String bearer(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(3600), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    static String doc(String canary, String limit) {
        return "---\ntitle: Limits " + canary + "\n---\n# Limits\n\nThe CET1 ratio must be at least 4.5%. Large exposures must not exceed "
                + limit + ".\n\n## Desks\n\n| Desk | Limit (EUR m) | Usage % | Owner |\n|---|---:|---:|---|\n| Rates | 120 | 64.5 | " + canary
                + " |\n| FX | 80 | 12 | Ann |\n";
    }

    /** Uploads a Markdown Edition and waits for its acquisition; returns the upload's answer with the acquisition's final state. */
    JsonNode publish(String volume, String text, boolean encrypt) throws Exception {
        JsonNode up = json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", volume).param("encrypt", String.valueOf(encrypt))
                .header("Authorization", bearer("wes")).contentType(MediaType.parseMediaType("text/markdown")).content(text.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String id = up.get("acquisition").get("acquisitionId").asText();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            JsonNode a = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + id).header("Authorization", bearer("wes"))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            if (!"RUNNING".equals(a.get("state").asText())) {
                assertEquals("DONE", a.get("state").asText(), a.toString());
                ((com.fasterxml.jackson.databind.node.ObjectNode) up).set("saga", a);
                return up;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + id + " did not finish");
    }

    static JsonNode step(JsonNode up, String name) {
        for (JsonNode s : up.get("saga").get("steps")) {
            if (s.get("step").asText().equals(name)) {
                return s;
            }
        }
        throw new AssertionError("no step " + name);
    }

    List<String> sql(String query) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(query)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }

    /** The Edition's embed job once it is in {@code state}. */
    JsonNode job(String card, String state) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        List<String> s = List.of();
        while (System.nanoTime() < until) {
            s = sql("SELECT jsonb_build_object('state', state, 'error', error, 'detail', payload->'detail')::text FROM suci.work_queue WHERE kind = 'embed' "
                    + "AND payload->>'card' = '" + card + "'");
            if (s.size() == 1 && json.readTree(s.getFirst()).get("state").asText().equals(state)) {
                return json.readTree(s.getFirst());
            }
            Thread.sleep(50);
        }
        throw new AssertionError("the embed job of " + card + " is not " + state + ": " + s);
    }

    String served(String card) throws Exception {
        return sql("SELECT count(*) || ' ' || count(i.embedding) FROM suci.chunk_index i JOIN suci.catalog_cards cc USING (card_no) WHERE cc.card_id = '" + card + "'")
                .getFirst();
    }

    String stored(String card) throws Exception {
        return sql("SELECT count(*) FROM suci.chunk_vectors JOIN suci.catalog_chunks USING (chunk_id) WHERE card_id = '" + card + "'").getFirst();
    }

    @Test
    void theSameDocumentSealedOrNotIsAskedForWithItsTitleAndHeadingsAndServedWithItsVectors() throws Exception {
        String canary = "EMBEDCANARY" + RUN;
        String sealed = publish(volume(CREDIT, "Sealed"), doc(canary, "EUR 1m"), true).get("cardId").asText();
        String plain = publish(volume(CREDIT, "Plain"), doc(canary, "EUR 1m"), false).get("cardId").asText();
        JsonNode a = job(sealed, "DONE").get("detail"), b = job(plain, "DONE").get("detail");
        int n = a.get("passages").asInt();
        assertTrue(n > 1, "more than one batch: " + a);
        assertEquals(n, a.get("vectors").asInt(), a.toString());
        assertEquals(n, a.get("embedded").asInt(), a.toString());
        assertEquals(64, a.get("vectorsSha256").asText().length());
        assertEquals(a.get("vectorsSha256"), b.get("vectorsSha256"), "the worker got the same texts");
        assertEquals("avx2", a.get("runtime").get("cpuIsa").asText());
        assertEquals(n + " " + n, served(sealed));
        String chunk = sql("SELECT chunk_id FROM suci.catalog_chunks WHERE card_id = '" + sealed + "' AND heading LIKE '%Desks%' AND kind = 'TABLE' LIMIT 1").getFirst();
        var asked = worker.asked.stream().filter(r -> r.getPassagesList().stream().anyMatch(p -> p.getId().equals(chunk))).findFirst().orElseThrow();
        assertEquals(com.ash.suci.ml.v1.EmbedKind.PASSAGE, asked.getKind());
        String text = asked.getPassagesList().stream().filter(p -> p.getId().equals(chunk)).findFirst().orElseThrow().getText();
        assertTrue(text.startsWith("Limits " + canary + "\nLimits \u203a Desks\n") && text.contains("Rates"), text);
        sql2("INSERT INTO suci.edition_events (card_id, kind, actor) VALUES ('" + sealed + "', 'QUARANTINED', 'test')");
        assertEquals("0 0", served(sealed));
        assertEquals(String.valueOf(n), stored(sealed));
    }

    void sql2(String statement) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement()) {
            st.execute(statement);
        }
    }

    @Test
    void anEditionIsPublishedWhileTheWorkerIsDownAndGetsItsVectorsLater() throws Exception {
        worker.down = true;
        String card;
        try {
            card = publish(volume(CREDIT, "Down"), doc("DOWN" + RUN, "EUR 2m"), true).get("cardId").asText();
            assertTrue(served(card).endsWith(" 0") && !served(card).startsWith("0"), "found by its words only: " + served(card));
        } finally {
            worker.down = false;
        }
        job(card, "DONE");
        assertFalse(served(card).endsWith(" 0"));
    }

    @Test
    void anAnswerThatIsNotWhatWasAskedForIsNeverStored() throws Exception {
        worker.answer = r -> r.toBuilder().setVectors(0, com.ash.suci.ml.v1.Vector.newBuilder().addAllValues(java.util.Collections.nCopies(384, Float.NaN))).build();
        try {
            String card = publish(volume(CREDIT, "Bad"), doc("BAD" + RUN, "EUR 3m"), true).get("cardId").asText();
            JsonNode j = job(card, "FAILED");
            assertTrue(j.get("error").asText().contains("not of length one"), j.toString());
            assertEquals("0", stored(card));
        } finally {
            worker.answer = r -> r;
        }
        var ask = List.of(com.ash.suci.ml.v1.Passage.newBuilder().setId("1").setText("x").build());
        try (var client = new com.ash.suci.app.tier2.EmbedClient(worker.endpoint(), 1, java.time.Duration.ofSeconds(5), 1, java.time.Duration.ofMillis(1))) {
            assertEquals(1, client.embed(ask, com.ash.suci.ml.v1.EmbedKind.QUERY, FakeEmbedServer.MODEL, 384).getVectorsCount());
            refused(() -> client.embed(ask, com.ash.suci.ml.v1.EmbedKind.QUERY, "f".repeat(64), 384));
            refused(() -> client.embed(ask, com.ash.suci.ml.v1.EmbedKind.QUERY, FakeEmbedServer.MODEL, 768));
        }
    }

    static void refused(org.junit.jupiter.api.function.Executable call) {
        org.junit.jupiter.api.Assertions.assertThrows(com.ash.suci.app.tier2.Tier2Client.Refused.class, call);
    }

    @Test
    void aShredWhileTheWorkerComputesLeavesNoVectorAndSendsNoMore() throws Exception {
        String marker = "SHREDDED" + RUN;
        var shredded = new java.util.concurrent.atomic.AtomicBoolean();
        var error = new java.util.concurrent.atomic.AtomicReference<Exception>();
        worker.before = () -> {
            boolean ours = worker.asked.getLast().getPassagesList().stream().anyMatch(p -> p.getText().contains(marker));
            if (ours && shredded.compareAndSet(false, true)) {
                try {
                    keys.destroy(sql("SELECT key_id FROM suci.catalog_cards JOIN suci.catalog_chunks USING (card_id) WHERE chunk_id = "
                            + worker.asked.getLast().getPassages(0).getId()).getFirst(), "key-custodian", UUID.randomUUID());
                } catch (Exception e) {
                    error.set(e);
                }
            }
        };
        try {
            String card = publish(volume(CREDIT, "Shred"), doc(marker, "EUR 4m"), true).get("cardId").asText();
            JsonNode j = job(card, "FAILED");
            assertTrue(j.get("error").asText().contains("shredded"), j.toString());
            assertEquals(null, error.get());
            assertEquals("0", stored(card));
            assertEquals("0 0", served(card));
            assertEquals(1, worker.asked.stream().filter(r -> r.getPassagesList().stream().anyMatch(p -> p.getText().contains(marker))).count());
        } finally {
            worker.before = () -> {
            };
        }
    }

    org.springframework.test.web.servlet.ResultActions reindex(String who, String node) throws Exception {
        return mvc.perform(post("/api/v1/search/reindex").header("Authorization", bearer(who)).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("node", node, "reason", "a test"))));
    }

    String chunks(String card) throws Exception {
        return String.join(",", sql("SELECT chunk_id::text FROM suci.catalog_chunks WHERE card_id = '" + card + "' ORDER BY ordinal"));
    }

    /** Waits until no work on the Edition is open; returns the latest re-index job's state and whether it changed anything. */
    String settled(String card) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!sql("SELECT 1 FROM suci.work_queue WHERE partition_key = '" + card + "' AND state IN ('READY','CLAIMED')").isEmpty()) {
            assertTrue(System.nanoTime() < until, "the work on " + card + " does not end");
            Thread.sleep(50);
        }
        return String.join("", sql("SELECT state || ' ' || coalesce(payload->'detail'->>'changed', error) FROM suci.work_queue WHERE partition_key = '" + card
                + "' AND kind = 'reindex' ORDER BY work_id DESC LIMIT 1"));
    }

    @Test
    void anEditionIsIndexedAgainOnRequestAfterSearchIsTurnedOnAndWhenTheSweepMissesSomething() throws Exception {
        String vol = volume(CREDIT, "Again"), card = publish(vol, doc("AGAIN" + RUN, "EUR 5m"), true).get("cardId").asText();
        job(card, "DONE");
        String before = chunks(card), full = served(card);
        reindex("rita", vol).andExpect(status().isForbidden());
        reindex("olga", vol).andExpect(status().isNotFound());
        reindex("adam", vol).andExpect(status().isAccepted());
        assertEquals("DONE false", settled(card));
        assertEquals(before, chunks(card), "nothing changed, so nothing was rewritten");
        assertEquals(List.of("adam a test"), sql("SELECT payload->>'by' || ' ' || (payload->>'reason') FROM suci.work_queue WHERE kind = 'reindex' AND partition_key = '" + card + "'"));

        sql2("UPDATE suci.catalog_chunks SET lex = '' WHERE card_id = '" + card + "' AND ordinal = 0");     // as an older analyzer would have left it
        sql2("UPDATE suci.chunk_state SET version = 'older' WHERE card_id = '" + card + "'");
        sweeper.sweep();
        assertEquals("DONE true", settled(card));
        assertNotEquals(before, chunks(card));
        assertEquals(full, served(card), "with its vectors");

        sql2("DELETE FROM suci.chunk_vectors USING suci.catalog_chunks k WHERE k.chunk_id = chunk_vectors.chunk_id AND k.card_id = '" + card + "'");
        sql2("UPDATE suci.chunk_index SET model_id = NULL, embedding = NULL");
        sql2("UPDATE suci.chunk_state SET vectors_of = NULL WHERE card_id = '" + card + "'");
        sweeper.sweep();
        settled(card);
        assertEquals(full, served(card), "vectors lost to an outage come back");

        sql2("INSERT INTO suci.search_off (node_id, set_by, reason) SELECT node_id, 'u', 'r' FROM suci.library_nodes WHERE call_number = '" + vol + "'");
        assertEquals("", chunks(card));
        reindex("adam", vol).andExpect(status().isConflict());
        try (Connection c = pool.getConnection()) {
            new SearchOnChange().apply(c, SearchOnChange.payload(CallNumber.parse(vol)), "cleo");
        }
        assertEquals("DONE true", settled(card));
        assertEquals(full, served(card));
    }

    /** Runs the re-index of an Edition as a node would, with {@code meanwhile} between making the passages and writing them. */
    void race(String card, org.junit.jupiter.api.function.Executable meanwhile) throws Exception {
        var c = editions.card(UUID.fromString(card)).orElseThrow();
        reindex.run(new com.ash.suci.app.dock.DockJob.Context() {
            @Override
            public com.ash.suci.persistence.PgDock.Work work() {
                return new com.ash.suci.persistence.PgDock.Work(0, "reindex", "{}", 1);
            }

            @Override
            public com.ash.suci.persistence.PgEditions.Card card() {
                return c;
            }

            @Override
            public String nodeId() {
                return "embed-1";
            }

            @Override
            public com.ash.suci.app.editions.EditionService.Opened open() {
                return editions.open(c);
            }

            @Override
            public void done(com.ash.suci.persistence.PgDock.Results results) {
                try {
                    meanwhile.execute();
                } catch (Throwable e) {
                    throw new IllegalStateException(e);
                }
                com.ash.suci.llm.store.Jdbc.tx(pool, t -> {
                    results.write(t);
                    return null;
                });
            }

            @Override
            public RuntimeException permanent(String message) {
                return new IllegalStateException(message);
            }
        });
    }

    @Test
    void searchTurnedOffWhileAnEditionIsIndexedAgainLeavesNothing() throws Exception {
        String vol = volume(CREDIT, "OffRace"), card = publish(vol, doc("OFFRACE" + RUN, "EUR 6m"), true).get("cardId").asText();
        job(card, "DONE");
        race(card, () -> sql2("INSERT INTO suci.search_off (node_id, set_by, reason) SELECT node_id, 'u', 'r' FROM suci.library_nodes WHERE call_number = '" + vol + "'"));
        assertEquals("", chunks(card));
        assertEquals("0 0", served(card));
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.chunk_state WHERE card_id = '" + card + "'"));
    }

    @Test
    void aShredWhileAnEditionIsIndexedAgainLeavesNothing() throws Exception {
        String card = publish(volume(CREDIT, "Race"), doc("RACE" + RUN, "EUR 7m"), true).get("cardId").asText();
        job(card, "DONE");
        String key = sql("SELECT key_id FROM suci.catalog_cards WHERE card_id = '" + card + "'").getFirst();
        // the real path: the job waits for the key's row, which the shred holds until it commits
        try (Connection held = DriverManager.getConnection(url, user, pw)) {
            held.setAutoCommit(false);
            try (Statement st = held.createStatement()) {
                st.execute("SET search_path = suci");
                st.execute("SELECT 1 FROM edition_keys WHERE key_id = '" + key + "' FOR UPDATE");
                st.execute("UPDATE chunk_state SET version = 'older' WHERE card_id = '" + card + "'");
                st.execute("SELECT chunks_erase(ARRAY['" + card + "'::uuid])");
                sql2("INSERT INTO suci.work_queue (kind, partition_key, payload) VALUES ('reindex', '" + card + "', '{\"card\":\"" + card + "\"}')");
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (sql("SELECT 1 FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock' AND query LIKE '%edition_keys%'").isEmpty()) {
                    assertTrue(System.nanoTime() < until, "the job waits for the shred");
                    Thread.sleep(20);
                }
                st.execute("UPDATE edition_keys SET wrapped_key = NULL, state = 'DESTROYED', destroyed_at = now(), destroyed_by = 'k' WHERE key_id = '" + key + "'");
                st.execute("INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', 'SHREDDED', 'k')");
            }
            held.commit();
        }
        assertTrue(settled(card).startsWith("FAILED") && settled(card).contains("shredded"), settled(card));
        assertEquals("", chunks(card));
        assertEquals("0 0", served(card));
        sweeper.sweep();
        assertEquals(List.of(), sql("SELECT 1 FROM suci.work_queue WHERE partition_key = '" + card + "' AND state = 'READY'"));
    }

    @Test
    void aNewDocumentIsPublishedWhileEveryBackgroundWorkerIsBusy() throws Exception {
        String busy = publish(volume(CREDIT, "Busy"), doc("BUSY" + RUN, "EUR 8m"), true).get("cardId").asText();
        job(busy, "DONE");
        var release = new java.util.concurrent.CountDownLatch(1);
        worker.before = () -> {
            try {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            sql2("DELETE FROM suci.chunk_vectors USING suci.catalog_chunks k WHERE k.chunk_id = chunk_vectors.chunk_id AND k.card_id = '" + busy + "'");
            sql2("INSERT INTO suci.work_queue (kind, partition_key, payload) SELECT 'embed', '" + busy + "', '{\"card\":\"" + busy + "\"}' FROM generate_series(1, 20)");
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!sql("SELECT count(*) FROM suci.work_queue WHERE partition_key = '" + busy + "' AND state = 'CLAIMED'").equals(List.of("2"))) {
                assertTrue(System.nanoTime() < until, "both are busy");
                Thread.sleep(20);
            }
            long t0 = System.nanoTime();
            publish(volume(CREDIT, "Fresh"), doc("FRESH" + RUN, "EUR 9m"), true);
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(30), "no Dock worker waits behind them");
            assertEquals(List.of("2"), sql("SELECT count(*) FROM suci.work_queue WHERE partition_key = '" + busy + "' AND state = 'CLAIMED'"));
        } finally {
            release.countDown();
            worker.before = () -> {
            };
        }
        settled(busy);
    }
}
