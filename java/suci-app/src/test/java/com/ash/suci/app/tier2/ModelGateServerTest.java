// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.ash.suci.app.models.CardFixture;
import com.ash.suci.app.models.ModelGate;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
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
 * The gate on real documents: Tier 2 and Tier 3 are held without an APPROVED card, the Dock says why, the wait costs no attempt, and once
 * the card is approved the Edition goes on and its runs name the card.
 */
@SpringBootTest
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext          // its pool is given back: the test server allows 100 connections
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class ModelGateServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-gate";
    static final String RISK = "ou=Risk,o=Bank", ON = "ou=On," + RISK, VOLUME = "cn=Held," + ON, LLM_SHA = "9".repeat(64);
    // in English by its front matter: the LLM card lists English, and Tier 3 holds a document that states no language (S13)
    static final String DOC = "---\nlang: en\n---\n# Facility\n\nDeutsche Bank AG, Frankfurt, capped the facility at EUR 5,000,000.\n";
    static String admin, name, url, user, pw;
    static Path testHome;
    static FakeExtractServer worker;
    static com.sun.net.httpserver.HttpServer model;

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_gate_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
            dir.add(CallNumber.parse(VOLUME), NodeType.VOLUME, "Held");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"cur", "curator", "o=Bank"}, new String[] {"mgr", "admin", "o=Bank"},
                    new String[] {"cleo", "compliance-officer", null}, new String[] {"mv1", "model-validator", null},
                    new String[] {"mv2", "model-validator", null})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], p[1], p[2] == null ? null : CallNumber.parse(p[2]), before, "setup");
            }
        }
        worker = new FakeExtractServer().start(0);
        // a local model that finds nothing: the stub cannot carry a pinned digest
        model = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        model.createContext("/v1/chat/completions", x -> {
            x.getRequestBody().readAllBytes();
            byte[] answer = "{\"choices\":[{\"message\":{\"content\":\"{\\\"items\\\":[]}\"},\"finish_reason\":\"stop\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, answer.length);
            x.getResponseBody().write(answer);
            x.close();
        });
        model.start();
        testHome = Files.createTempDirectory("suci-gate-home");
        registry.add("suci.node.id", () -> "gate-1");
        registry.add("suci.node.address", () -> "http://localhost:19495");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        registry.add("suci.home", testHome::toString);
        registry.add("suci.lake.root", () -> testHome.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.dock.max-attempts", () -> "2");
        registry.add("suci.dock.poll-millis", () -> "200");
        registry.add("suci.search.embed.mode", () -> "off");
        registry.add("suci.extract.tier2.enabled-under", () -> ON);
        registry.add("suci.extract.tier2.endpoint", () -> "127.0.0.1:" + worker.port());
        registry.add("suci.extract.tier2.labels", () -> "organisation,location,person");
        registry.add("suci.extract.tier2.model-sha256", () -> FakeExtractServer.MODEL);
        registry.add("suci.llm.providers", () -> "local-model");
        registry.add("suci.llm.provider.local-model.base-url", () -> "http://127.0.0.1:" + model.getAddress().getPort() + "/v1");
        registry.add("suci.llm.provider.local-model.model", () -> "test-model");
        registry.add("suci.llm.provider.local-model.model-digest", () -> LLM_SHA);
        registry.add("suci.llm.provider.local-model.residency", () -> "local");
        registry.add("suci.llm.provider.local-model.max-tokens", () -> "256");
        registry.add(ModelGate.ENFORCE, () -> "true");
        registry.add(ModelGate.RETRY, () -> "1");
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
        if (model != null) {
            model.stop(0);
        }
        if (testHome != null && Files.exists(testHome)) {
            try (var all = Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    CardFixture cards() {
        return new CardFixture(mvc, url, user, pw, SECRET);
    }

    JsonNode acquisition(String id) throws Exception {
        return cards().body(mvc.perform(get("/api/v1/acquisitions/" + id).header("Authorization", cards().bearer("cur"))));
    }

    static JsonNode step(JsonNode a, String name) {
        for (JsonNode s : a.get("steps")) {
            if (s.get("step").asText().equals(name)) {
                return s;
            }
        }
        throw new AssertionError("no step " + name);
    }

    @Test
    void aHeldRunWaitsOnTheDockAndGoesOnOnceItsCardIsApproved() throws Exception {
        CardFixture f = cards();
        JsonNode up = f.body(mvc.perform(post("/api/v1/acquisitions").param("volume", VOLUME).header("Authorization", f.bearer("cur"))
                .contentType(MediaType.parseMediaType("text/markdown")).content(DOC.getBytes(StandardCharsets.UTF_8))));
        String id = up.get("acquisition").get("acquisitionId").asText(), card = up.get("cardId").asText();
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(120);
        JsonNode a = acquisition(id);
        while (!step(a, "extract2").has("reason") && System.nanoTime() < until) {
            Thread.sleep(100);
            a = acquisition(id);
        }
        assertEquals("RUNNING", a.get("state").asText(), a.toString());
        assertEquals("WAITING", step(a, "extract2").get("state").asText());
        assertTrue(step(a, "extract2").get("reason").asText().startsWith("Held: no APPROVED model card matches the Tier 2 model"), a.toString());
        assertEquals("WAITING", step(a, "publish").get("state").asText());
        assertEquals("0", f.sql("SELECT count(*)::text FROM suci.extractions WHERE card_id = ?::uuid AND tier = 2", card));
        Thread.sleep(4_000);                                      // more retries than suci.dock.max-attempts allows a failure
        assertEquals("RUNNING", acquisition(id).get("state").asText(), "a hold is not a failed attempt");

        String t2 = f.approvedCard("mv1", "mv2", CardFixture.card("gliner-test", "EXTRACT_T2", "tier2", "model.onnx", FakeExtractServer.MODEL));
        while (!"DONE".equals(acquisition(id).get("state").asText()) && System.nanoTime() < until) {
            Thread.sleep(200);
        }
        assertEquals("DONE", acquisition(id).get("state").asText(), acquisition(id).toString());
        assertEquals(t2, f.sql("SELECT model_card_id::text FROM suci.extraction_runs WHERE card_id = ?::uuid AND tier = 'T2'", card));
        assertEquals("1", f.sql("SELECT count(*)::text FROM suci.extraction_runs WHERE card_id = ?::uuid AND tier = 'T1'", card));

        // Tier 3 on, through the maker-checker door
        JsonNode policy = f.body(mvc.perform(put("/api/v1/llm/policies").header("Authorization", f.bearer("mgr")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"node\":\"" + ON + "\",\"enabled\":true,\"maxResidency\":\"local\",\"locked\":false,\"queueAfterPublish\":false,"
                        + "\"reason\":\"Tier 3 for the test\"}")));
        assertEquals("APPLIED", f.body(f.approve("cleo", policy.get("changeId").asText())).get("state").asText());
        var held = f.send("cur", "/api/v1/editions/" + card + "/extract3", null).andReturn().getResponse();
        assertEquals(409, held.getStatus(), held.getContentAsString());
        assertTrue(held.getContentAsString().contains("no APPROVED model card matches the Tier 3 model"), held.getContentAsString());

        String llm = f.approvedCard("mv1", "mv2", CardFixture.card("llm-test", "LLM", "llm", "test.gguf", LLM_SHA));
        var ran = f.send("cur", "/api/v1/editions/" + card + "/extract3", null).andReturn().getResponse();
        assertEquals(200, ran.getStatus(), ran.getContentAsString());
        assertEquals(llm, f.sql("SELECT DISTINCT model_card_id::text FROM suci.llm_calls WHERE card_id = ?::uuid AND status = 'OK'", card));
        assertEquals(llm, f.sql("SELECT model_card_id::text FROM suci.extraction_runs WHERE card_id = ?::uuid AND tier = 'T3'", card));
    }
}
