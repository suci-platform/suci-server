// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.shelves;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Shelves over HTTP and MCP: the 404 parity, four eyes on widening shares, re-home and publish, and an agent kept to its own Study Tables. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext          // its pool is given back: the test server allows 100 connections
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class ShelvesApiServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-shelfapi";
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), OPS = CallNumber.parse("ou=Ops,o=Bank"),
            CREDIT = RISK.child("ou", "Credit");
    static String admin, name, url, user, pw;
    static Path testHome;

    @Autowired
    MockMvc mvc;
    @org.springframework.boot.test.web.server.LocalServerPort
    int port;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_shelfapi_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(BANK, NodeType.LIBRARY, "Bank");
            dir.add(RISK, NodeType.WING, "Risk");
            dir.add(OPS, NodeType.WING, "Ops");
            dir.add(CREDIT, NodeType.STACK, "Credit");
            dir.add(CREDIT.child("cn", "A"), NodeType.VOLUME, "A");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"cara", "curator"}, new String[] {"cleo", "curator"}, new String[] {"rita", "reader"},
                    new String[] {"rolf", "reader"})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], p[1], BANK, before, "setup");
            }
            ac.addPrincipal("nobody", PrincipalKind.USER, "Nobody");
            ac.addPrincipal("bot", PrincipalKind.AGENT, "bot");
            ac.assignRole("bot", "agent", BANK, before, "setup");
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                st.execute("UPDATE principals SET sponsor = 'rita' WHERE principal_id = 'bot'");
            }
            for (String who : List.of("cara", "cleo", "rita", "rolf", "bot")) {
                ac.grant(new AclEntry(null, BANK, who, who.startsWith("c") ? Permission.CURATE : Permission.READ, Effect.ALLOW, before, null, "setup",
                        "test"));
            }
            // kurt holds shelf.share and shelf.create across the Bank but curates Risk only. The curator role carries content.curate (and so a
            // CURATE Library Card over its subtree), so kurt's role over the Bank is one with the two Shelf rights and nothing else
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                st.execute("INSERT INTO roles (role_id, display_name, level, built_in, description) VALUES ('shelf-steward', 'Shelf steward', 'NODE', "
                        + "FALSE, 'Makes and shares Shelves, curates nothing')");
                st.execute("INSERT INTO role_permissions VALUES ('shelf-steward', 'content.read'), ('shelf-steward', 'shelf.create'), "
                        + "('shelf-steward', 'shelf.share')");
            }
            ac.addPrincipal("kurt", PrincipalKind.USER, "kurt");
            ac.assignRole("kurt", "shelf-steward", BANK, before, "setup");
            ac.grant(new AclEntry(null, BANK, "kurt", Permission.READ, Effect.ALLOW, before, null, "setup", "test"));
            ac.grant(new AclEntry(null, RISK, "kurt", Permission.CURATE, Effect.ALLOW, before, null, "setup", "test"));
        }
        testHome = Files.createTempDirectory("suci-shelfapi-home");
        registry.add("suci.node.id", () -> "shelfapi-1");
        registry.add("suci.node.address", () -> "http://localhost:19498");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        registry.add("suci.home", testHome::toString);
        registry.add("suci.lake.root", () -> testHome.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.search.embed.models-dir", () -> testHome.resolve("no-models").toString());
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
        for (int attempt = 0; testHome != null && Files.exists(testHome) && attempt < 20; attempt++) {
            try (var all = Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    Files.deleteIfExists(f);
                }
            } catch (java.io.IOException | java.io.UncheckedIOException e) {
                Thread.sleep(250);
            }
        }
    }

    record Answer(int status, JsonNode body, String etag) {
    }

    Answer call(String who, MockHttpServletRequestBuilder r, String body) throws Exception {
        r.header("Authorization", "Bearer " + Tokens.mint(who, List.of(), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8)));
        if (body != null) {
            r.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        var res = mvc.perform(r).andReturn().getResponse();
        byte[] b = res.getContentAsByteArray();
        return new Answer(res.getStatus(), b.length == 0 ? json.createObjectNode() : json.readTree(b), res.getHeader("ETag"));
    }

    static String sql(String query) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement()) {
            st.execute("SET search_path = " + SuciConfig.SCHEMA);
            try (ResultSet rs = st.executeQuery(query)) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    String approve(String who, String change) throws Exception {
        Answer a = call(who, post("/api/v1/admin/changes/" + change + "/approve"), "{\"note\":\"checked\"}");
        return a.status() + " " + a.body().path("state").asText(a.body().path("detail").asText());
    }

    @Test
    void shelvesSharesAndProposalsOverHttp() throws Exception {
        Answer made = call("cara", post("/api/v1/shelves"), "{\"home\":\"ou=Risk,o=Bank\",\"name\":\"Policies\"}");
        assertEquals(201, made.status(), made.body().toString());
        String id = made.body().get("id").asText();
        String at = "/api/v1/shelves/" + id;
        assertNotNull(made.etag());
        assertEquals(403, call("rita", post("/api/v1/shelves"), "{\"home\":\"ou=Risk,o=Bank\",\"name\":\"x\"}").status());

        // hidden and missing are one 404
        Answer hidden = call("nobody", get(at), null), missing = call("nobody", get("/api/v1/shelves/" + UUID.randomUUID()), null);
        assertEquals(404, hidden.status());
        assertEquals(404, missing.status());
        assertEquals(404, call("nobody", get("/api/v1/shelves/nonsense"), null).status());
        assertEquals(404, call("nobody", post(at + "/shares"), "{\"principal\":\"rita\",\"role\":\"VIEW\"}").status());
        assertEquals(404, call("cara", post(at + "/members"), "{\"members\":[{\"node\":\"cn=Z,ou=Credit,ou=Risk,o=Bank\"}]}").status());

        assertEquals(400, call("cara", patch(at), "{\"name\":\"New\"}").status(), "If-Match is required");
        assertEquals(409, call("cara", patch(at).header("If-Match", "\"stale\""), "{\"name\":\"New\"}").status());
        assertEquals(200, call("cara", patch(at).header("If-Match", made.etag()), "{\"name\":\"New\"}").status());
        assertEquals(403, call("rita", delete(at), null).status());
        assertEquals(204, call("cara", post(at + "/members"), "{\"members\":[{\"node\":\"cn=A,ou=Credit,ou=Risk,o=Bank\"}]}").status());
        Answer members = call("rita", get(at + "/members"), null);
        assertEquals(200, members.status());
        assertTrue(members.body().has("members"));
        assertTrue(!members.body().has("total"));
        assertEquals(200, call("rita", get("/api/v1/shelves?under=ou=Risk,o=Bank"), null).status());
        String rule = "{\"and\":[{\"under\":[\"ou=Risk,o=Bank\"]},{\"classification\":{\"in\":[\"INTERNAL\"]}}]}";
        Answer checked = call("cara", post("/api/v1/shelves/rules/validate"), "{\"rule\":" + rule + "}");
        assertTrue(checked.status() == 200 || checked.status() == 400, checked.body().toString());
        assertEquals(400, call("cara", post("/api/v1/shelves/rules/preview"), "{}").status());

        // a share of a Shelf waits for a second person who holds shelf.share at its home
        Answer share = call("cara", post(at + "/shares"), "{\"principal\":\"nobody\",\"role\":\"VIEW\",\"reason\":\"a new analyst\"}");
        assertEquals(202, share.status(), share.body().toString());
        String change = share.body().get("changeId").asText();
        assertEquals(409, call("cara", post(at + "/shares"), "{\"principal\":\"nobody\",\"role\":\"VIEW\"}").status());
        assertTrue(approve("cara", change).startsWith("403"), "no self-approval");
        assertEquals("200 APPLIED", approve("cleo", change));
        assertEquals(200, call("nobody", get(at), null).status());
        assertEquals(204, call("cara", delete(at + "/shares/nobody"), null).status());
        assertEquals(404, call("nobody", get(at), null).status());

        // re-home
        Answer move = call("cara", post(at + "/proposals"), "{\"action\":\"rehome\",\"home\":\"ou=Ops,o=Bank\",\"reason\":\"it belongs to Ops\"}");
        assertEquals(202, move.status(), move.body().toString());
        assertEquals("200 APPLIED", approve("cleo", move.body().get("changeId").asText()));
        assertEquals(404, call("cara", get(at), null).status());
        String next = sql("SELECT shelf_id::text FROM shelves WHERE replaces = '" + id + "'");
        assertEquals("ou=Ops,o=Bank", call("cara", get("/api/v1/shelves/" + next), null).body().get("home").asText());

        // a reader's Study Table: a direct share inside the home, a published copy through approval
        Answer table = call("rita", post("/api/v1/shelves"), "{\"kind\":\"STUDY_TABLE\",\"home\":\"ou=Risk,o=Bank\",\"name\":\"Mine\"}");
        assertEquals(201, table.status(), table.body().toString());
        String t = "/api/v1/shelves/" + table.body().get("id").asText();
        assertEquals(404, call("rolf", get(t), null).status());
        assertEquals("SHARED", call("rita", post(t + "/shares"), "{\"principal\":\"rolf\",\"role\":\"VIEW\"}").body().path("state").asText());
        assertEquals(200, call("rolf", get(t), null).status());
        assertEquals(403, call("rolf", post(t + "/proposals"), "{\"action\":\"publish\",\"home\":\"ou=Risk,o=Bank\"}").status());
        Answer publish = call("rita", post(t + "/proposals"), "{\"action\":\"publish\",\"home\":\"ou=Risk,o=Bank\",\"reason\":\"the team needs it\"}");
        assertEquals(202, publish.status(), publish.body().toString());
        assertEquals("200 APPLIED", approve("cleo", publish.body().get("changeId").asText()));
        assertEquals(404, call("rita", get(t), null).status());
        assertEquals("0", sql("SELECT count(*) FROM audit_log WHERE action LIKE 'shelf.%' AND outcome NOT IN ('ALLOWED','DENIED','FAILED')"));
        assertTrue(!"0".equals(sql("SELECT count(*) FROM audit_log WHERE action = 'shelf.publish' AND outcome = 'ALLOWED'")));
    }

    @Test
    void anApproverWhoCouldNotMakeTheShelfAtItsNewHomeIsRefusedAtApply() throws Exception {
        Answer made = call("cara", post("/api/v1/shelves"), "{\"home\":\"ou=Risk,o=Bank\",\"name\":\"Stays\"}");
        assertEquals(201, made.status(), made.body().toString());
        String id = made.body().get("id").asText();
        Answer move = call("cara", post("/api/v1/shelves/" + id + "/proposals"), "{\"action\":\"rehome\",\"home\":\"ou=Ops,o=Bank\",\"reason\":\"it belongs to Ops\"}");
        assertEquals(202, move.status(), move.body().toString());
        String change = move.body().get("changeId").asText();
        // kurt may decide it (shelf.share over Ops) but holds no content.curate at Ops: ShelfMoveChange.apply refuses with its sentence
        String sentence = "Approving this needs shelf.create and content.curate at ou=Ops,o=Bank.";
        String answer = approve("kurt", change);
        assertTrue(answer.startsWith("409 "), answer);
        assertEquals("FAILED", sql("SELECT state FROM admin_changes WHERE change_id = '" + change + "'"));
        assertEquals(sentence, sql("SELECT failure FROM admin_changes WHERE change_id = '" + change + "'"));
        assertEquals("ou=Risk,o=Bank", call("cara", get("/api/v1/shelves/" + id), null).body().get("home").asText(), "the Shelf keeps its home");
        assertEquals("0", sql("SELECT count(*) FROM shelves WHERE replaces = '" + id + "'"), "nothing was moved");
    }

    /** MCP is a servlet of its own, so it is called on the real port. */
    JsonNode tool(String who, String name, String arguments) throws Exception {
        String rpc = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}}";
        var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + "/api/v1/mcp"))
                .header("Authorization", "Bearer " + Tokens.mint(who, List.of(), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8)))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(rpc)).build();
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            var res = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, res.statusCode(), res.body());
            String body = res.body().strip();
            if (!body.startsWith("{")) {
                body = body.lines().filter(l -> l.startsWith("data:")).findFirst().orElse("data:{}").substring(5).strip();
            }
            return json.readTree(body).path("result");
        }
    }

    @Test
    void anAgentFillsOnlyItsOwnStudyTableThroughMcp() throws Exception {
        JsonNode added = tool("bot", "study_table_add", "{\"name\":\"Research\",\"members\":[\"cn=A,ou=Credit,ou=Risk,o=Bank\"]}");
        assertEquals(false, added.path("isError").asBoolean(), added.toString());
        String id = json.readTree(added.path("content").get(0).path("text").asText()).get("shelfId").asText();
        assertEquals(false, tool("bot", "get_shelf", "{\"shelf\":\"" + id + "\"}").path("isError").asBoolean());
        assertEquals(false, tool("bot", "list_shelves", "{}").path("isError").asBoolean());
        assertEquals(false, tool("rita", "get_shelf", "{\"shelf\":\"" + id + "\"}").path("isError").asBoolean(), "the sponsor sees it");
        assertEquals(true, tool("rolf", "get_shelf", "{\"shelf\":\"" + id + "\"}").path("isError").asBoolean());
        assertEquals(true, tool("rita", "study_table_add", "{\"shelf\":\"" + id + "\",\"members\":[\"cn=A,ou=Credit,ou=Risk,o=Bank\"]}")
                .path("isError").asBoolean(), "only its owner fills it");
        assertEquals(403, call("bot", post("/api/v1/shelves"), "{\"home\":\"ou=Risk,o=Bank\",\"name\":\"x\"}").status());
        assertEquals(403, call("bot", post("/api/v1/shelves/" + id + "/shares"), "{\"principal\":\"rolf\",\"role\":\"VIEW\"}").status());
    }
}
