// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.util.List;
import java.util.UUID;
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
 * Tier 2 in the Dock, end to end, against an in-process fake of the ML worker (Sprint 9): off where no subtree turns it on; where it is on, the
 * mentions are rows and a slice of the card, with the fingerprint and both hashes in the step's detail; while the worker is down the Edition waits
 * (not published) and is read when it returns; a model that is not the pinned one fails the acquisition.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class Tier2ServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-tier2";
    static final String RISK = "ou=Risk,o=Bank", ON = "ou=On," + RISK, OFF = "ou=Off," + RISK;
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;
    static FakeExtractServer worker;
    static int workerPort;

    @Autowired
    MockMvc mvc;
    final ObjectMapper json = new ObjectMapper();

    static String volume(String stack, String v) {
        return "cn=" + v + "," + stack;
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_t2_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
            dir.add(CallNumber.parse(ON), NodeType.STACK, "On");
            dir.add(CallNumber.parse(OFF), NodeType.STACK, "Off");
            for (String[] v : List.of(new String[] {ON, "Mentions"}, new String[] {ON, "Down"}, new String[] {ON, "Pinned"}, new String[] {ON, "Again"},
                    new String[] {OFF, "Quiet"})) {
                dir.add(CallNumber.parse(volume(v[0], v[1])), NodeType.VOLUME, v[1]);
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            ac.addPrincipal("wes", PrincipalKind.USER, "wes");
            ac.assignRole("wes", "writer", CallNumber.parse(RISK), before, "setup");
        }
        worker = new FakeExtractServer().start(0);
        workerPort = worker.port();
        registry.add("suci.node.id", () -> "tier2-1");
        registry.add("suci.node.address", () -> "http://localhost:19498");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-t2-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.dock.max-attempts", () -> "8");
        registry.add("suci.dock.poll-millis", () -> "200");
        registry.add("suci.extract.tier2.enabled-under", () -> ON);
        registry.add("suci.extract.tier2.endpoint", () -> "127.0.0.1:" + workerPort);
        registry.add("suci.extract.tier2.labels", () -> "organisation,location,person");
        registry.add("suci.extract.tier2.model-sha256", () -> FakeExtractServer.MODEL);
        registry.add("suci.extract.tier2.attempts", () -> "2");
        registry.add("suci.extract.tier2.backoff-millis", () -> "20");
        registry.add("suci.extract.tier2.deadline-seconds", () -> "5");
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
            worker.stop();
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
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    static void ensureWorker() throws Exception {
        synchronized (Tier2ServerTest.class) {
            if (worker == null) {
                worker = new FakeExtractServer().start(workerPort);
            }
        }
    }

    JsonNode start(String volume, String text) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", volume).header("Authorization", bearer("wes"))
                .contentType(MediaType.parseMediaType("text/markdown")).content(text.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    JsonNode acquisition(String id) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/acquisitions/" + id).header("Authorization", bearer("wes"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    JsonNode await(String id) throws Exception {
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(120);     // a loaded build machine is slow
        while (System.nanoTime() < until) {
            JsonNode a = acquisition(id);
            if (!"RUNNING".equals(a.get("state").asText())) {
                return a;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + id + " did not finish");
    }

    static JsonNode step(JsonNode a, String name) {
        for (JsonNode s : a.get("steps")) {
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

    static final String DOC = "# Credit review\n\nDeutsche Bank AG, Frankfurt, asked Müller about Canada.\n\nZoë Ångström replied from Frankfurt.\n";

    @Test
    void whereTier2IsOnTheMentionsAreRowsAndTheCardsOwnSlice() throws Exception {
        ensureWorker();
        JsonNode up = start(volume(ON, "Mentions"), DOC);
        String card = up.get("cardId").asText();
        JsonNode a = await(up.get("acquisition").get("acquisitionId").asText());
        assertEquals("DONE", a.get("state").asText(), a.toString());
        JsonNode d = step(a, "extract2").get("detail");
        assertEquals(2, d.get("tier").asInt());
        assertEquals(6, d.get("found").get("ENTITY").asInt());
        assertEquals(64, d.get("tier2_fingerprint").asText().length());
        assertEquals(64, d.get("resultSha256").asText().length());
        assertEquals(64, d.get("sliceSha256").asText().length());
        assertEquals("urn:kg:mentions/" + card, d.get("graph").asText());
        assertEquals(FakeExtractServer.MODEL, d.get("runtime").get("modelSha256").asText());

        assertEquals(List.of("6"), sql("SELECT count(*) FROM suci.extractions WHERE card_id = '" + card + "' AND tier = 2 AND kind = 'ENTITY'"));
        assertEquals(List.of("Deutsche Bank AG|organisation"), sql("SELECT value->>'text' || '|' || label FROM suci.extractions WHERE card_id = '" + card
                + "' AND tier = 2 ORDER BY ordinal LIMIT 1"));
        assertEquals(List.of("char=17,33"), sql("SELECT span_ref FROM suci.extractions WHERE card_id = '" + card + "' AND tier = 2 ORDER BY ordinal LIMIT 1"));
        assertEquals(List.of("DOMAIN|" + card + "|true"), sql("SELECT tier || '|' || card_id || '|' || (kg_id IS NULL) FROM suci.rdf_graphs WHERE iri = 'urn:kg:mentions/"
                + card + "'"));
        assertEquals(List.of("36"), sql("SELECT count(*) FROM suci.rdf_quads q JOIN suci.rdf_graphs g ON g.graph_id = q.g WHERE g.iri = 'urn:kg:mentions/"
                + card + "' AND q.tx_to IS NULL"), "six statements a mention");
        assertEquals("DONE", step(a, "publish").get("state").asText());
        assertEquals("DONE", step(a, "graph").get("state").asText());

        // the same document again (another Edition): the same rows and the same fingerprint, the other card's own slice
        JsonNode up2 = start(volume(ON, "Mentions"), DOC);
        JsonNode b = await(up2.get("acquisition").get("acquisitionId").asText());
        JsonNode d2 = step(b, "extract2").get("detail");
        assertEquals(d.get("tier2_fingerprint"), d2.get("tier2_fingerprint"));
        assertEquals(d.get("resultSha256"), d2.get("resultSha256"));
        assertEquals(List.of("urn:kg:mentions/" + up2.get("cardId").asText()), sql("SELECT iri FROM suci.rdf_graphs WHERE iri = 'urn:kg:mentions/"
                + up2.get("cardId").asText() + "'"));
    }

    @Test
    void whereNoSubtreeTurnsItOnTheStepIsSkippedAndNothingIsWritten() throws Exception {
        ensureWorker();
        int before = worker.calls.get();
        JsonNode up = start(volume(OFF, "Quiet"), DOC);
        JsonNode a = await(up.get("acquisition").get("acquisitionId").asText());
        assertEquals("DONE", a.get("state").asText());
        assertEquals("tier 2 is off", step(a, "extract2").get("detail").get("skipped").asText());
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.extractions WHERE card_id = '" + up.get("cardId").asText() + "' AND tier = 2"));
        assertTrue(sql("SELECT iri FROM suci.rdf_graphs WHERE iri LIKE 'urn:kg:mentions/" + up.get("cardId").asText() + "'").isEmpty());
        assertEquals(before, worker.calls.get(), "the worker was not asked");
    }

    @Test
    void whileTheWorkerIsDownTheEditionWaitsAndIsPublishedOnlyOnceItsMentionsAreRead() throws Exception {
        ensureWorker();
        synchronized (Tier2ServerTest.class) {
            worker.stop();
            worker = null;
        }
        JsonNode up = start(volume(ON, "Down"), DOC);
        String id = up.get("acquisition").get("acquisitionId").asText();
        String card = up.get("cardId").asText();
        boolean retried = false;
        for (int i = 0; i < 300 && !retried; i++) {
            retried = !sql("SELECT error FROM suci.work_queue WHERE payload->>'card' = '" + card + "' AND error IS NOT NULL").isEmpty();
            Thread.sleep(100);
        }
        assertTrue(retried, "the step failed and was queued again");
        JsonNode waiting = acquisition(id);
        assertEquals("RUNNING", waiting.get("state").asText());
        assertEquals("WAITING", step(waiting, "extract2").get("state").asText());
        assertEquals("WAITING", step(waiting, "publish").get("state").asText(), "not published without its mentions");
        ensureWorker();
        JsonNode done = await(id);
        assertEquals("DONE", done.get("state").asText(), done.toString());
        assertEquals(6, step(done, "extract2").get("detail").get("found").get("ENTITY").asInt());
    }

    @Test
    void aModelThatIsNotThePinnedOneFailsTheAcquisitionAtOnce() throws Exception {
        ensureWorker();
        worker.model = "e".repeat(64);
        try {
            JsonNode up = start(volume(ON, "Pinned"), DOC);
            JsonNode a = await(up.get("acquisition").get("acquisitionId").asText());
            assertEquals("FAILED", a.get("state").asText(), a.toString());
            assertTrue(a.get("error").asText().contains("not the pinned"), a.get("error").asText());
            assertEquals("NOT_RUN", step(a, "publish").get("state").asText());
            assertNotEquals("DONE", step(a, "extract2").get("state").asText());
            assertFalse(a.get("steps").toString().contains("RETRY"));
        } finally {
            worker.model = FakeExtractServer.MODEL;
        }
    }
}
