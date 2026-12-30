// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.embed.Embedder;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.io.InputStream;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** Model cards over HTTP, with the gate on: four eyes, stale bases, the exam on the exact hash, and what the embedder does without a card. */
@SpringBootTest
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext          // its pool is given back: the test server allows 100 connections
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class ModelCardsServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-cards";
    static String admin, name, url, user, pw;
    static Path testHome;

    @Autowired
    MockMvc mvc;
    @Autowired
    Embedder embedder;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_cards_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"mv1", "model-validator"}, new String[] {"mv2", "model-validator"}, new String[] {"co", "compliance-officer"},
                    new String[] {"otto", "reader"})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], p[1], null, before, "setup");
            }
            ac.addPrincipal("bot", PrincipalKind.AGENT, "bot");
            ac.assignRole("bot", "model-validator", null, before, "setup");
        }
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement()) {
            st.execute("UPDATE suci.principals SET sponsor = 'mv1' WHERE principal_id = 'bot'");
        }
        testHome = Files.createTempDirectory("suci-cards-home");
        registry.add("suci.node.id", () -> "cards-1");
        registry.add("suci.node.address", () -> "http://localhost:19496");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        registry.add("suci.home", testHome::toString);
        registry.add("suci.lake.root", () -> testHome.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.search.embed.models-dir", () -> testHome.resolve("no-models").toString());
        registry.add(ModelGate.ENFORCE, () -> "true");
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

    String state(String card) throws Exception {
        return cards().sql("SELECT state FROM suci.model_cards WHERE model_card_id = ?::uuid", card);
    }

    /** What the embedder says now: a hold, or (no model files here) that it is not loaded. */
    String embedding() throws Exception {
        String sha = cards().sql("SELECT sha256 FROM suci.embed_models");
        return assertThrows(Embedder.Unavailable.class, () -> embedder.embed(List.of(new Embedder.Text("q", "x")), Embedder.Kind.QUERY,
                new Embedder.Pin("multilingual-e5-small", sha, 384))).getMessage();
    }

    @Test
    void theShippedEmbeddingCardNamesTheFileTheServerPinsAndGatesTheEmbedder() throws Exception {
        CardFixture f = cards();
        String pinned = f.sql("SELECT sha256 FROM suci.embed_models WHERE model_id = 'multilingual-e5-small'");
        JsonNode pieces = json.readTree(Files.readAllBytes(Path.of("../../models/multilingual-e5-small/pieces.json")));
        assertEquals(pinned, pieces.at("/files/model.onnx/sha256").asText());
        try (InputStream in = getClass().getResourceAsStream("/model-cards/multilingual-e5-small.json")) {
            assertEquals(pieces.at("/files/card.md/sha256").asText(), json.readTree(in).at("/lockEntry/card/sha256").asText());
        }
        assertTrue(embedding().startsWith("Held: no APPROVED model card"));
        String card = f.approvedCard("mv1", "mv2", "{\"builtin\":\"multilingual-e5-small\"}");
        assertEquals(pinned, f.sql("SELECT model_sha256 FROM suci.model_cards WHERE model_card_id = ?::uuid", card));
        assertEquals(card, f.sql("SELECT model_card_id::text FROM suci.embed_models WHERE sha256 = ?", pinned));
        assertEquals(card, f.sql("SELECT subject FROM suci.publication_log WHERE kind = 'MODEL_CARD_APPROVED' AND subject = ?", card));
        assertTrue(!embedding().startsWith("Held:"), "the gate is open: the embedder itself answers");

        String retire = f.body(f.propose("mv1", card, "retire")).get("changeId").asText();
        assertEquals("APPLIED", f.body(f.approve("mv2", retire)).get("state").asText());
        assertEquals("RETIRED", state(card));
        assertEquals(null, f.sql("SELECT model_card_id::text FROM suci.embed_models WHERE sha256 = ?", pinned));
        assertTrue(embedding().startsWith("Held:"));
    }

    @Test
    void approvalNeedsASecondPersonAPassingRunOnThisHashAndAFreshBasis() throws Exception {
        CardFixture f = cards();
        String doc = CardFixture.card("m-four", "EXTRACT_T2", "tier2", "model.onnx", "1".repeat(64));
        JsonNode one = f.created("mv1", doc);
        String card = one.get("cardId").asText();
        assertEquals(1, one.get("version").asInt());
        assertEquals("DRAFT", one.get("state").asText());
        f.send("mv1", "/api/v1/models/cards", doc).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
        f.send("otto", "/api/v1/models/cards", doc).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
        assertEquals(403, mvc.perform(get("/api/v1/models/cards").header("Authorization", f.bearer("otto"))).andReturn().getResponse().getStatus());
        assertEquals(404, mvc.perform(get("/api/v1/models/cards/" + UUID.randomUUID()).header("Authorization", f.bearer("co"))).andReturn().getResponse()
                .getStatus());

        JsonNode two = f.body(f.send("co", "/api/v1/models/cards/" + card + "/versions", doc));
        assertEquals(2, two.get("version").asInt());
        assertNotEquals(one.get("cardSha256"), two.get("cardSha256"), "each version needs its own exam");
        String second = two.get("cardId").asText();
        String staleChange = f.body(f.propose("mv1", second, "approve")).get("changeId").asText();

        String change = f.body(f.propose("mv1", card, "approve")).get("changeId").asText();
        assertEquals("PROPOSED", state(card));
        assertEquals(409, f.propose("mv1", card, "approve").andReturn().getResponse().getStatus());
        assertEquals(403, f.approve("mv1", change).andReturn().getResponse().getStatus(), "no self-approval");
        assertEquals(404, f.approve("co", change).andReturn().getResponse().getStatus(), "change.approve does not approve a model");
        assertEquals(409, f.approve("mv2", change).andReturn().getResponse().getStatus(), "no exam run");
        assertEquals("FAILED", f.sql("SELECT state FROM suci.admin_changes WHERE change_id = ?::uuid", change));
        assertEquals("PROPOSED", state(card));

        f.examRun(second, "PASSED");                       // another version's run does not count
        f.examRun(card, "FAILED");                         // nor does a failed one
        change = f.body(f.propose("mv1", card, "approve")).get("changeId").asText();
        assertEquals(409, f.approve("mv2", change).andReturn().getResponse().getStatus());
        f.examRun(card, "PASSED");
        change = f.body(f.propose("mv1", card, "approve")).get("changeId").asText();
        assertEquals("APPLIED", f.body(f.approve("mv2", change)).get("state").asText());
        assertEquals("APPROVED", state(card));

        var stale = f.approve("mv2", staleChange).andReturn().getResponse();
        assertEquals(409, stale.getStatus());
        assertTrue(stale.getContentAsString().contains("STALE"), stale.getContentAsString());
        JsonNode listed = f.body(mvc.perform(get("/api/v1/models/cards/" + card).header("Authorization", f.bearer("co"))));
        assertEquals(2, listed.get("examRuns").size());
        assertEquals(2, f.body(mvc.perform(get("/api/v1/models/cards/" + card + "/versions").header("Authorization", f.bearer("mv1")))).get("cards").size());
    }

    @Test
    void neitherTheAuthorNorASponsorOfTheProposingAgentApproves() throws Exception {
        CardFixture f = cards();
        String card = f.created("mv2", CardFixture.card("m-author", "LLM", "llm", "x.gguf", "2".repeat(64))).get("cardId").asText();
        f.examRun(card, "PASSED");
        String change = f.body(f.propose("mv1", card, "approve")).get("changeId").asText();
        assertEquals(403, f.approve("mv2", change).andReturn().getResponse().getStatus(), "the author is not a second pair of eyes");

        String theirs = f.created("co", CardFixture.card("m-agent", "LLM", "llm", "x.gguf", "3".repeat(64))).get("cardId").asText();
        f.examRun(theirs, "PASSED");
        String byBot = f.body(f.propose("bot", theirs, "approve")).get("changeId").asText();
        assertEquals(403, f.approve("mv1", byBot).andReturn().getResponse().getStatus(), "an agent and its sponsor are one person");
        assertEquals("APPLIED", f.body(f.approve("mv2", byBot)).get("state").asText());
    }

    @Test
    void aCardIsRefusedWhenItsLockEntryDoesNotFitItsKind() throws Exception {
        CardFixture f = cards();
        assertEquals(400, f.send("mv1", "/api/v1/models/cards", CardFixture.card("m-bad", "EMBED", "llm", "x.gguf", "4".repeat(64))).andReturn()
                .getResponse().getStatus());
        assertEquals(404, f.send("mv1", "/api/v1/models/cards", "{\"builtin\":\"nothing\"}").andReturn().getResponse().getStatus());
    }
}
