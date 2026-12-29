// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.embed.ModelFolder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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
 * Done means 1 and 2 of the S11 design, with the real model (so only with SUCI_TEST_EMBED_MODEL=1): a server with no worker and no embed
 * setting but the models folder embeds a published Edition in this server, its job's detail says {@code path: in-server} and the pinned hash, a
 * query in French finds the English passage by meaning, the load is audited ALLOWED and shown in the node's status, and a second start reuses
 * the joined file.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_EMBED_MODEL", matches = "1")
class InServerEmbedServerTest {

    static InServerFixture f;

    @Autowired
    MockMvc mvc;
    final ObjectMapper json = new ObjectMapper();

    @BeforeAll
    static void needsTheModel() {
        InServerFixture.realModels();           // skips, or fails when required, before the server's context is built
    }

    @DynamicPropertySource
    static void setUp(DynamicPropertyRegistry registry) throws Exception {
        f = new InServerFixture(registry, "suci_inserver_", InServerFixture.realModels());
    }

    @AfterAll
    static void tearDown() {
        if (f != null) {
            f.drop();
        }
    }

    JsonNode ready() throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        JsonNode r = null;
        while (System.nanoTime() < until) {
            r = json.readTree(mvc.perform(get("/api/v1/health/ready")).andReturn().getResponse().getContentAsString());
            if (!"loading".equals(r.path("embedder").path("state").asText())) {
                return r;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("the embedder is still loading: " + r);
    }

    @Test
    void anEditionIsEmbeddedInThisServerAndFoundByMeaning() throws Exception {
        JsonNode r = ready();
        assertEquals("in-server", r.path("embedder").path("mode").asText(), r.toString());
        assertEquals("ready", r.path("embedder").path("state").asText(), r.toString());
        assertEquals(InServerFixture.PIN, r.path("embedder").path("modelSha256").asText());
        assertEquals(List.of("embed.model.load ALLOWED multilingual-e5-small " + InServerFixture.PIN),
                f.sql("SELECT action || ' ' || outcome || ' ' || target FROM suci.audit_log WHERE action = 'embed.model.load'"));

        String doc = "---\ntitle: Desk limits\n---\n# Desk limits\n\nA temporary excess of a trading desk limit is approved by the head of market risk "
                + "before the end of the business day.\n\n# Holidays\n\nThe office is closed on public holidays and staff take leave by agreement.\n";
        JsonNode up = json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", InServerFixture.VOLUME).param("encrypt", "true")
                .header("Authorization", InServerFixture.bearer("wes")).contentType(MediaType.parseMediaType("text/markdown")).content(doc.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String card = up.get("cardId").asText();
        JsonNode job = null;
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            List<String> s = f.sql("SELECT jsonb_build_object('state', state, 'error', error, 'detail', payload->'detail')::text FROM suci.work_queue "
                    + "WHERE kind = 'embed' AND payload->>'card' = '" + card + "'");
            if (s.size() == 1 && json.readTree(s.getFirst()).path("state").asText().matches("DONE|FAILED")) {
                job = json.readTree(s.getFirst());
                break;
            }
            Thread.sleep(200);
        }
        assertTrue(job != null && job.path("state").asText().equals("DONE"), String.valueOf(job));
        JsonNode d = job.get("detail");
        assertEquals("in-server", d.path("path").asText(), d.toString());
        assertEquals(InServerFixture.PIN, d.path("modelSha256").asText());
        assertEquals(d.path("passages").asInt(), d.path("vectors").asInt(), d.toString());
        assertEquals("e5-mean-fp16/1", d.path("runtime").path("pooling").asText());
        assertEquals("1.32.0", d.path("runtime").path("onnxruntime").asText());

        JsonNode near = json.readTree(mvc.perform(post("/api/v1/search").header("Authorization", InServerFixture.bearer("rita")).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("query", "qui approuve un dépassement de limite ?", "modes", List.of("vector")))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals("multilingual-e5-small", near.path("embedModel").asText(), near.toString());
        assertEquals(card, near.path("hits").get(0).path("cardId").asText(), near.toString());

        // a second start: the joined file in the node's cache is reused, not joined again
        ModelFolder.Ready again = ModelFolder.prepare(InServerFixture.realModels(), "multilingual-e5-small", InServerFixture.PIN,
                f.home.resolve("cache").resolve("models"), "inserver-1");
        assertFalse(again.joined());
    }
}
