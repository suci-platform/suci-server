// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.ash.suci.app.models.CardFixture;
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
import java.util.concurrent.atomic.AtomicInteger;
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
 * The language hold (S13 §6, rule c): an APPROVED LLM card lists the languages its model passed; Tier 3 on an Edition in any other language, or
 * in no stated language, is held before any call with one sentence, and a passage in a listed language runs. The hold is the card's, so it holds
 * whatever provider the model is behind, and whether or not the gate is enforcing.
 */
@SpringBootTest
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LanguageHoldServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-langhold";
    static final String RISK = "ou=Risk,o=Bank", ON = "ou=On," + RISK, VOLUME = "cn=Lang," + ON, LLM_SHA = "7".repeat(64);
    static String admin, name, url, user, pw;
    static Path testHome;
    static com.sun.net.httpserver.HttpServer model;
    static final AtomicInteger calls = new AtomicInteger();

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_langhold_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
            dir.add(CallNumber.parse(VOLUME), NodeType.VOLUME, "Lang");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"cur", "curator", "o=Bank"}, new String[] {"mgr", "admin", "o=Bank"},
                    new String[] {"cleo", "compliance-officer", null}, new String[] {"mv1", "model-validator", null},
                    new String[] {"mv2", "model-validator", null})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], p[1], p[2] == null ? null : CallNumber.parse(p[2]), before, "setup");
            }
        }
        // a local model that finds nothing and counts what it is sent
        model = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        model.createContext("/v1/chat/completions", x -> {
            x.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            byte[] answer = "{\"choices\":[{\"message\":{\"content\":\"{\\\"items\\\":[]}\"},\"finish_reason\":\"stop\"}]}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, answer.length);
            x.getResponseBody().write(answer);
            x.close();
        });
        model.start();
        testHome = Files.createTempDirectory("suci-langhold-home");
        registry.add("suci.node.id", () -> "langhold-1");
        registry.add("suci.node.address", () -> "http://localhost:19496");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        registry.add("suci.home", testHome::toString);
        registry.add("suci.lake.root", () -> testHome.resolve("lake").toString());
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.dock.poll-millis", () -> "200");
        registry.add("suci.search.embed.mode", () -> "off");
        registry.add("suci.llm.providers", () -> "local-model");
        registry.add("suci.llm.provider.local-model.base-url", () -> "http://127.0.0.1:" + model.getAddress().getPort() + "/v1");
        registry.add("suci.llm.provider.local-model.model", () -> "phi-4-mini-instruct-q4km");
        registry.add("suci.llm.provider.local-model.model-digest", () -> LLM_SHA);
        registry.add("suci.llm.provider.local-model.max-tokens", () -> "256");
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

    CardFixture f() {
        return new CardFixture(mvc, url, user, pw, SECRET);
    }

    /** Publishes a Markdown Edition and waits for it; returns its card id. */
    String published(String text) throws Exception {
        CardFixture f = f();
        JsonNode up = f.body(mvc.perform(post("/api/v1/acquisitions").param("volume", VOLUME).header("Authorization", f.bearer("cur"))
                .contentType(MediaType.parseMediaType("text/markdown")).content(text.getBytes(StandardCharsets.UTF_8))));
        String id = up.get("acquisition").get("acquisitionId").asText();
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < until) {
            JsonNode a = f.body(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/acquisitions/" + id)
                    .header("Authorization", f.bearer("cur"))));
            if ("DONE".equals(a.path("state").asText())) {
                return up.get("cardId").asText();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("the Edition was not published in time");
    }

    @Test
    void aPassageInALanguageTheCardDoesNotListIsHeldBeforeAnyCall() throws Exception {
        CardFixture f = f();
        f.approvedCard("mv1", "mv2", CardFixture.card("phi-4-mini-instruct-q4km", "LLM", "llm", "model.gguf", LLM_SHA));    // languages: [en]
        JsonNode policy = f.body(mvc.perform(put("/api/v1/llm/policies").header("Authorization", f.bearer("mgr")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"node\":\"" + ON + "\",\"enabled\":true,\"maxResidency\":\"local\",\"locked\":false,\"queueAfterPublish\":false,"
                        + "\"reason\":\"Tier 3 for the test\"}")));
        assertEquals("APPLIED", f.body(f.approve("cleo", policy.get("changeId").asText())).get("state").asText());

        String fr = published("---\nlang: fr-CA\n---\n# Facilité\n\nLa banque plafonne la facilité à 5 000 000 EUR.\n");
        var held = f.send("cur", "/api/v1/editions/" + fr + "/extract3", null).andReturn().getResponse();
        assertEquals(409, held.getStatus(), held.getContentAsString());
        JsonNode problem = new com.fasterxml.jackson.databind.ObjectMapper().readTree(held.getContentAsString());
        assertEquals("Tier 3 was not run on this passage: the language model phi-4-mini-instruct is approved for English only, and this passage is in French.",
                problem.path("detail").asText(), held.getContentAsString());

        String unknown = published("# Facility\n\nThe bank caps the facility at EUR 5,000,000.\n");
        var none = f.send("cur", "/api/v1/editions/" + unknown + "/extract3", null).andReturn().getResponse();
        assertEquals(409, none.getStatus(), none.getContentAsString());
        assertEquals("Tier 3 was not run on this passage: the language model phi-4-mini-instruct is approved for English only, and this document does not "
                + "state its language.", new com.fasterxml.jackson.databind.ObjectMapper().readTree(none.getContentAsString()).path("detail").asText());
        // long enough for the detector (S13 ruling), but French: still held as unstated, never named French by a guess
        String frLong = published("# Facilité\n\nChez Corvinval Crédit, le ratio NSFR ne doit pas dépasser 58,25 % et le ratio CET1 s'établit à 133 %. "
                + "Les questions vont au responsable de la politique, qui les transmet au comité des risques avec les chiffres du trimestre.\n");
        var frHeld = f.send("cur", "/api/v1/editions/" + frLong + "/extract3", null).andReturn().getResponse();
        assertEquals(409, frHeld.getStatus(), frHeld.getContentAsString());
        assertEquals(0, calls.get(), "held before any call: nothing was sent to the model");
        assertEquals("0", f.sql("SELECT count(*)::text FROM suci.llm_calls"), "and nothing recorded as a call");

        String enLong = published("# Facility\n\nAt Ostragate Savings, the share of a limit an excess may reach before the committee decides must stay "
                + "below 78.75%. The daily VaR of the rates desk is set at CAD 40 million, and each breach is reported to the board within a day.\n");
        var detected = f.send("cur", "/api/v1/editions/" + enLong + "/extract3", null).andReturn().getResponse();
        assertEquals(200, detected.getStatus(), "an unstated document the detector finds English runs: " + detected.getContentAsString());
        assertEquals(1, calls.get());

        String en = published("---\nlang: en\n---\n# Facility\n\nThe bank caps the facility at EUR 5,000,000.\n");
        var ran = f.send("cur", "/api/v1/editions/" + en + "/extract3", null).andReturn().getResponse();
        assertEquals(200, ran.getStatus(), ran.getContentAsString());
        assertEquals(2, calls.get(), "an English passage runs");
    }
}
