// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * A review workflow end to end (S17 §7): bound by two people, an upload is held with reason REVIEW and no reader sees it, the Hold Shelf will
 * not release it, the author decides nothing, and it is published after the second approval. A review the caller may not see is a missing one.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class WorkflowServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-flow";
    static final String RISK = "ou=Risk,o=Bank";
    static final String STACK = "ou=Credit," + RISK;
    static final String VOLUME = "cn=Credit Policy," + STACK;
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;

    @Autowired
    MockMvc mvc;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_flow_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
            dir.add(CallNumber.parse(STACK), NodeType.STACK, "Credit");
            dir.add(CallNumber.parse(VOLUME), NodeType.VOLUME, "Credit Policy");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"root", "admin", "o=Bank"}, new String[] {"wes", "curator", RISK}, new String[] {"cora", "curator", RISK},
                    new String[] {"carl", "curator", RISK}, new String[] {"priya", "reader", "o=Bank"}, new String[] {"chloe", "compliance-officer", null})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], p[1], p[2] == null ? null : CallNumber.parse(p[2]), before, "setup");
            }
        }
        registry.add("suci.node.id", () -> "flow-1");
        registry.add("suci.node.address", () -> "http://localhost:19498");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-flow-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            } catch (Exception ignored) {
                // a throwaway database on a test server
            }
        }));
    }

    @AfterAll
    static void removeHome() throws java.io.IOException {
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

    /** Uploads a Markdown document and waits for the Dock: the acquisition as its acquirer sees it, with the upload's answer under "upload". */
    JsonNode upload(String who, String volume, String text) throws Exception {
        JsonNode up = json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", volume).header("Authorization", bearer(who))
                .contentType(MediaType.parseMediaType("text/markdown")).content(text.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        ObjectNode a = (ObjectNode) await(who, up.get("acquisition").get("acquisitionId").asText());
        a.set("upload", up);
        return a;
    }

    JsonNode await(String who, String acquisition) throws Exception {
        for (int i = 0; i < 300; i++) {
            JsonNode a = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + acquisition).header("Authorization", bearer(who)))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            if (!"RUNNING".equals(a.get("state").asText())) {
                return a;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + acquisition + " did not finish");
    }

    // ------------------------------------------------------------------------------------------------------------------------ helpers

    record Answer(int status, JsonNode body) {
    }

    Answer call(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req, String who, Object body) throws Exception {
        req.header("Authorization", bearer(who));
        if (body != null) {
            req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        var res = mvc.perform(req).andReturn().getResponse();
        String text = res.getContentAsString();
        return new Answer(res.getStatus(), text.isBlank() ? json.createObjectNode() : json.readTree(text));
    }

    List<String> readerSees() throws Exception {
        List<String> out = new ArrayList<>();
        for (JsonNode e : call(get("/api/v1/editions").param("volume", VOLUME), "priya", null).body()) {
            out.add(e.get("cardId").asText());
        }
        return out;
    }

    // --------------------------------------------------------------------------------------------------------------------------- tests

    @Test
    void anUploadUnderABindingWaitsForTwoPeopleWhoAreNotItsAuthor() throws Exception {
        String flow = null;
        for (JsonNode d : call(get("/api/v1/workflows"), "root", null).body().get("items")) {
            if (d.get("code").asText().equals("review-approve")) {
                flow = d.get("definitionId").asText();
            }
        }
        assertEquals(404, call(get("/api/v1/workflows"), "priya", null).status());
        Map<String, String> binding = Map.of("node", STACK, "definition", flow, "reason", "Credit documents are reviewed.");
        assertEquals(404, call(post("/api/v1/workflows/bindings"), "priya", binding).status(), "no right: the missing node");
        Answer proposed = call(post("/api/v1/workflows/bindings"), "root", binding);
        assertEquals(200, proposed.status(), proposed.body().toString());
        Answer approved = call(post("/api/v1/admin/changes/" + proposed.body().get("changeId").asText() + "/approve"), "chloe", Map.of());
        assertEquals(200, approved.status(), approved.body().toString());

        JsonNode up = upload("wes", VOLUME, "# Credit Policy\n\nLimits are set by the committee.\n");
        assertEquals("HELD", up.get("state").asText(), up.toString());
        String card = up.get("upload").get("cardId").asText();
        assertTrue(!readerSees().contains(card), "readers see nothing until the release");

        String hold = call(get("/api/v1/holdshelf").param("under", RISK), "cora", null).body().get("holds").get(0).get("holdId").asText();
        Answer byHand = call(post("/api/v1/holdshelf/" + hold + "/release"), "cora", Map.of("reason", "I have looked at it myself."));
        assertEquals(409, byHand.status(), byHand.body().toString());
        assertEquals(409, call(post("/api/v1/holdshelf/" + hold + "/revalidate"), "cora", null).status());

        JsonNode task = call(get("/api/v1/tasks"), "cora", null).body().get("items").get(0);
        assertEquals("review.step", task.get("kind").asText());
        String run = task.get("runId").asText();
        assertEquals(run, call(get("/api/v1/holdshelf/" + hold), "cora", null).body().get("runId").asText());
        assertEquals(run, call(get("/api/v1/workflows/runs"), "cora", null).body().get("items").get(0).get("runId").asText());
        assertEquals(0, call(get("/api/v1/workflows/runs"), "priya", null).body().get("items").size());
        assertEquals(0, call(get("/api/v1/tasks"), "wes", null).body().get("items").size(), "the author is not asked");
        assertEquals(404, call(get("/api/v1/tasks/" + task.get("taskId").asText()), "priya", null).status());

        assertEquals(409, call(post("/api/v1/workflows/runs/" + run + "/approve"), "wes", null).status());
        Answer hidden = call(post("/api/v1/workflows/runs/" + run + "/approve"), "priya", null);
        Answer missing = call(post("/api/v1/workflows/runs/" + UUID.randomUUID() + "/approve"), "priya", null);
        assertEquals(404, hidden.status());
        assertEquals(missing.body().get("detail"), hidden.body().get("detail"));

        assertEquals(200, call(post("/api/v1/workflows/runs/" + run + "/approve"), "cora", null).status());
        assertTrue(!readerSees().contains(card), "one approval of two");
        Answer last = call(post("/api/v1/workflows/runs/" + run + "/approve"), "carl", null);
        assertEquals("APPROVED", last.body().get("state").asText(), last.body().toString());
        JsonNode done = await("wes", up.get("upload").get("acquisition").get("acquisitionId").asText());
        for (int i = 0; i < 100 && "HELD".equals(done.get("state").asText()); i++) {
            Thread.sleep(100);
            done = await("wes", up.get("upload").get("acquisition").get("acquisitionId").asText());
        }
        assertEquals("DONE", done.get("state").asText(), done.toString());
        assertTrue(readerSees().contains(card));
    }
}
