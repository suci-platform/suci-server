// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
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
 * Failing closed (S11 §2, done means 2), without the real model: a models folder whose pieces.json is not the one pinned in the server. The
 * server starts, the one sentence is in the node's status and in the audit (FAILED), no embed job is queued, and search answers by words. (An
 * altered piece under the right manifest is {@code ModelPiecesTest}'s.)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class InServerEmbedFailureServerTest {

    static String sentence;
    static InServerFixture f;
    static Path models;

    @Autowired
    MockMvc mvc;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void setUp(DynamicPropertyRegistry registry) throws Exception {
        models = Files.createTempDirectory("suci-inserver-models");
        Path m = models.resolve("multilingual-e5-small");
        Files.createDirectories(m);
        Files.writeString(m.resolve("pieces.json"), "{\"manifestVersion\": 1}\n");
        sentence = "The embedding model multilingual-e5-small was not loaded: pieces.json in " + m.toAbsolutePath().normalize()
                + " is not the one this server was built with.";
        f = new InServerFixture(registry, "suci_inserverfail_", models);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (f != null) {
            f.drop();
        }
        try (var all = Files.walk(models)) {
            for (Path p : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    @Test
    void aModelsFolderThatIsNotThePinnedOneLeavesTheServerUpAndSearchByWords() throws Exception {
        JsonNode r = null;
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < until) {
            r = json.readTree(mvc.perform(get("/api/v1/health/ready")).andReturn().getResponse().getContentAsString());
            if ("unavailable".equals(r.path("embedder").path("state").asText())) {
                break;
            }
            Thread.sleep(100);
        }
        assertEquals("unavailable", r.path("embedder").path("state").asText(), r.toString());
        assertEquals(sentence, r.path("embedder").path("problem").asText());
        assertEquals("UP", r.path("status").asText(), "never DOWN for the embedder: " + r);
        assertEquals(List.of("node:inserver-1 FAILED " + sentence),
                f.sql("SELECT principal_id || ' ' || outcome || ' ' || target FROM suci.audit_log WHERE action = 'embed.model.load'"));

        String doc = "# Desk limits\n\nA temporary excess of a desk limit is approved by the head of market risk.\n";
        String card = json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", InServerFixture.VOLUME).param("encrypt", "true")
                .header("Authorization", InServerFixture.bearer("wes")).contentType(MediaType.parseMediaType("text/markdown")).content(doc.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("cardId").asText();
        JsonNode hits = null;
        until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            hits = json.readTree(mvc.perform(post("/api/v1/search").header("Authorization", InServerFixture.bearer("rita")).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("query", "temporary excess desk limit", "modes", List.of("lexical", "vector")))))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            if (hits.path("hits").size() > 0) {
                break;
            }
            Thread.sleep(200);
        }
        assertEquals(card, hits.path("hits").get(0).path("cardId").asText(), hits.toString());
        assertTrue(hits.path("embedModel").isNull() || hits.path("embedModel").isMissingNode(), "searched by words alone: " + hits);
        assertEquals("0", f.sql("SELECT count(*) FROM suci.work_queue WHERE kind = 'embed'").getFirst(), "no embed job for a node whose model failed");
    }
}
