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
import java.util.HexFormat;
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
 * Failing closed (S11 §2, done means 2), without the real model: a models folder whose manifest pins the right hash but one of whose pieces was
 * altered. The server starts, the one sentence is in the node's status and in the audit (FAILED), no embed job is queued, and search answers
 * by words.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class InServerEmbedFailureServerTest {

    static final String SENTENCE = "The embedding model multilingual-e5-small was not loaded: piece model.onnx.part-01 does not have the hash in pieces.json.";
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
        byte[] tok = "{}".getBytes(StandardCharsets.UTF_8), cfg = "{\"hidden_size\":384}".getBytes(StandardCharsets.UTF_8);
        byte[] piece = "not the model".getBytes(StandardCharsets.UTF_8);
        Files.write(m.resolve("tokenizer.json"), tok);
        Files.write(m.resolve("config.json"), cfg);
        Files.write(m.resolve("model.onnx.part-01"), piece);
        Files.writeString(m.resolve("pieces.json"), """
                {"manifestVersion": 1, "model": "multilingual-e5-small", "revision": "r", "source": "s", "licence": "MIT", "pieceBytes": 49000000,
                 "files": {"model.onnx": {"size": %d, "sha256": "%s", "pieces": [{"name": "model.onnx.part-01", "size": %d, "sha256": "%s"}]},
                           "tokenizer.json": {"size": %d, "sha256": "%s"}, "config.json": {"size": %d, "sha256": "%s"}}}
                """.formatted(piece.length, InServerFixture.PIN, piece.length, "0".repeat(64), tok.length, sha(tok), cfg.length, sha(cfg)));
        f = new InServerFixture(registry, "suci_inserverfail_", models);
    }

    static String sha(byte[] b) throws Exception {
        return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(b));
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
    void anAlteredPieceLeavesTheServerUpAndSearchByWords() throws Exception {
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
        assertEquals(SENTENCE, r.path("embedder").path("problem").asText());
        assertEquals("UP", r.path("status").asText(), "never DOWN for the embedder: " + r);
        assertEquals(List.of("node:inserver-1 FAILED " + SENTENCE),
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
