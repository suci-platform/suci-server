// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.holdshelf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.ontology.OntologyBundle;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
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
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The Dock's SHACL gate and the Hold Shelf, end to end (Sprint 8): an Edition that fails its bound ontology's shapes is held and readers
 * stay on the one before, through REST and MCP; a curator reads the report, validates it again once the binding is fixed, or releases it
 * (never the person who acquired it) or withdraws it; shredding empties the report and drops the graph. Holds are scoped like nodes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class HoldShelfServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-hold";
    static final String ONT = "https://ns.suci.example/test", V1 = ONT + "/0.1.0", STRICT = ONT + "/0.2.0";
    static final String RISK = "ou=Risk,o=Bank";
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;

    @Autowired
    MockMvc mvc;
    @Autowired
    com.ash.suci.persistence.PgEditionKeys editionKeys;
    @LocalServerPort
    int port;
    final ObjectMapper json = new ObjectMapper();

    static String stack(String s) {
        return "ou=" + s + "," + RISK;
    }

    static String volume(String s, String v) {
        return "cn=" + v + "," + stack(s);
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_hold_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
            for (String s : List.of("Revalidate", "Release", "Shred", "Unknown", "Open", "Agent")) {
                dir.add(CallNumber.parse(stack(s)), NodeType.STACK, s);
            }
            for (String[] v : List.of(new String[] {"Revalidate", "Credit Policy"}, new String[] {"Release", "Limits Policy"},
                    new String[] {"Shred", "Shred Policy"}, new String[] {"Unknown", "Odd Thing"}, new String[] {"Open", "Free Note"},
                    new String[] {"Agent", "Bot Policy"})) {
                dir.add(CallNumber.parse(volume(v[0], v[1])), NodeType.VOLUME, v[1]);
            }
            dir.add(CallNumber.parse("o=Vault"), NodeType.LIBRARY, "Vault");
            dir.add(CallNumber.parse("ou=Records,o=Vault"), NodeType.WING, "Records");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"root", "admin", "o=Bank"}, new String[] {"wes", "writer", RISK}, new String[] {"cora", "curator", RISK},
                    new String[] {"carl", "curator", RISK}, new String[] {"priya", "reader", "o=Bank"}, new String[] {"nora", "reader", "o=Vault"},
                    new String[] {"aud", "auditor", null})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], p[1], p[2] == null ? null : CallNumber.parse(p[2]), before, "setup");
            }
            // an agent reads no more than the person answerable for it, and nothing with nobody behind it: Priya sponsors it
            new com.ash.suci.persistence.PgPeople(ds).add("risk-bot", "AGENT", "Risk assistant", null, "priya");
            ac.assignRole("risk-bot", "reader", CallNumber.parse(RISK), before, "setup");
            new com.ash.suci.persistence.PgPeople(ds).add("carl-bot", "AGENT", "Carl's drafting agent", null, "carl");
            ac.assignRole("carl-bot", "writer", CallNumber.parse(stack("Agent")), before, "setup");
        }
        registry.add("suci.node.id", () -> "hold-1");
        registry.add("suci.node.address", () -> "http://localhost:19497");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-hold-home");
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

    // ------------------------------------------------------------------------------------------------------------------------ fixtures

    static boolean published;

    /** The compiled test ontology (0.1.0) and a stricter Edition of it (0.2.0) in which a Policy must name its owner. */
    synchronized void ontologies() throws Exception {
        if (published) {
            return;
        }
        byte[] real = getClass().getResourceAsStream("/ontology/suci-test-bundle.json").readAllBytes();
        mvc.perform(post("/api/v1/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON).content(real))
                .andExpect(status().isCreated());
        ObjectNode strict = (ObjectNode) json.readTree(real);
        String owl = strict.get("owl").asText().replace("<" + V1 + ">", "<" + STRICT + ">");
        String shacl = strict.get("shacl").asText().replace("_:c14n62 sh:class suci:Role ;", "_:c14n62 sh:class suci:Role ;\n\tsh:minCount 1 ;");
        assertFalse(shacl.equals(strict.get("shacl").asText()), "the Policy's owner shape is in the bundle");
        strict.put("versionIri", STRICT).put("version", "0.2.0").put("owl", owl).put("shacl", shacl);
        ((ObjectNode) strict.get("sha256")).put("owl", OntologyBundle.sha256(owl)).put("shacl", OntologyBundle.sha256(shacl));
        mvc.perform(post("/api/v1/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(strict))).andExpect(status().isCreated());
        published = true;
    }

    void bind(String at, String versionIri) throws Exception {
        ontologies();
        mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("at", at, "ontologyIri", ONT, "versionIri", versionIri)))).andExpect(status().isOk());
    }

    static String policy(String body, boolean owner) {
        return "---\ntype: Policy\ntitle: Credit Policy\n" + (owner ? "owner: Chief Risk Officer\n" : "") + "effective_from: 2026-01-31\n"
                + "classification: INTERNAL\n---\n# Credit Policy\n\n" + body + "\n";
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

    static JsonNode step(JsonNode acquisition, String name) {
        for (JsonNode s : acquisition.get("steps")) {
            if (s.get("step").asText().equals(name)) {
                return s;
            }
        }
        throw new AssertionError("no step " + name);
    }

    JsonNode get200(String who, String path, String... params) throws Exception {
        var req = get(path).header("Authorization", bearer(who));
        for (int i = 0; i < params.length; i += 2) {
            req.param(params[i], params[i + 1]);
        }
        return json.readTree(mvc.perform(req).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    org.springframework.test.web.servlet.ResultActions act(String who, String holdId, String what, String reason) throws Exception {
        var req = post("/api/v1/holdshelf/" + holdId + "/" + what).header("Authorization", bearer(who));
        if (reason != null) {
            req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("reason", reason)));
        }
        return mvc.perform(req);
    }

    /** The hold of an Edition, as a curator finds it on the Hold Shelf. */
    String holdOf(String cardId) throws Exception {
        for (JsonNode h : get200("cora", "/api/v1/holdshelf", "under", RISK).get("holds")) {
            if (h.get("cardId").asText().equals(cardId)) {
                return h.get("holdId").asText();
            }
        }
        throw new AssertionError("no hold for " + cardId);
    }

    /** The card ids a reader sees of a Volume. */
    List<String> readerSees(String who, String volume) throws Exception {
        List<String> out = new ArrayList<>();
        for (JsonNode e : get200(who, "/api/v1/editions", "volume", volume)) {
            out.add(e.get("cardId").asText());
        }
        return out;
    }

    io.modelcontextprotocol.client.McpSyncClient mcp(String who) {
        var transport = io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport.builder("http://localhost:" + port)
                .endpoint("/api/v1/mcp").requestBuilder(java.net.http.HttpRequest.newBuilder().header("Authorization", bearer(who))).build();
        var client = io.modelcontextprotocol.client.McpClient.sync(transport).requestTimeout(java.time.Duration.ofSeconds(20)).build();
        client.initialize();
        return client;
    }

    static String text(McpSchema.CallToolResult r) {
        return ((McpSchema.TextContent) r.content().get(0)).text();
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

    // --------------------------------------------------------------------------------------------------------------------------- tests

    @Test
    void aPolicyMissingItsOwnerIsHeldReadersStayOnTheOneBeforeAndRevalidatingAfterTheFixPublishesIt() throws Exception {
        String v = volume("Revalidate", "Credit Policy");
        bind(stack("Revalidate"), STRICT);
        JsonNode first = upload("wes", v, policy("First issue: limits are set by the committee.", true));
        assertEquals("DONE", first.get("state").asText(), first.toString());
        for (String s : List.of("resolve", "extract", "validate", "graph", "publish")) {
            assertEquals("DONE", step(first, s).get("state").asText(), s);
        }
        JsonNode resolved = step(first, "resolve").get("detail").get("ontologies");
        assertEquals(STRICT, resolved.get(0).get("versionIri").asText());
        assertEquals(stack("Revalidate"), resolved.get(0).get("from").asText(), "the binding, as of the Edition's committed_at, and where it came from");
        assertTrue(step(first, "validate").get("detail").get("conforms").asBoolean());
        String firstCard = first.get("upload").get("cardId").asText();
        String graphIri = first.get("upload").get("graph").asText();
        assertEquals(List.of("CREATE_GRAPH"), sql("SELECT kind FROM suci.graph_outbox WHERE graph_iri = '" + graphIri + "'"));
        assertEquals(step(first, "graph").get("detail").get("quads").asInt() > 0, true);

        JsonNode second = upload("wes", v, policy("Second issue: limits are set by nobody in particular.", false));
        assertEquals("HELD", second.get("state").asText(), second.toString());
        assertEquals("HELD", step(second, "validate").get("state").asText());
        assertEquals("WAITING", step(second, "graph").get("state").asText());
        String secondCard = second.get("upload").get("cardId").asText();
        assertTrue(sql("SELECT kind FROM suci.graph_outbox WHERE graph_iri = '" + second.get("upload").get("graph").asText() + "'").isEmpty(),
                "a held Edition has no graph");
        // readers stay on @1, through REST and MCP
        assertEquals(List.of(firstCard), readerSees("priya", v));
        mvc.perform(get("/api/v1/editions/" + secondCard + "/content").header("Authorization", bearer("priya"))).andExpect(status().isNotFound());
        try (var bot = mcp("risk-bot")) {
            var current = bot.callTool(new McpSchema.CallToolRequest("get_edition", Map.of("edition", v)));
            assertFalse(current.isError(), text(current));
            assertTrue(text(current).contains("First issue") && !text(current).contains("Second issue"), text(current));
            var held = bot.callTool(new McpSchema.CallToolRequest("get_edition", Map.of("edition", v + "@2")));
            assertTrue(held.isError() && text(held).startsWith("there is no such Edition"), text(held));
        }

        // the curator sees the report and the bindings it was checked against
        String hold = holdOf(secondCard);
        JsonNode h = get200("cora", "/api/v1/holdshelf/" + hold);
        assertEquals("SHACL", h.get("reason").asText());
        assertEquals(1, h.get("violations").asInt());
        assertEquals(v, h.get("volume").asText());
        assertEquals("Credit Policy", h.get("volumeName").asText());
        assertEquals(v + "@2", h.get("edition").asText());
        assertEquals("0.2.0", h.get("bindings").get(0).get("version").asText());
        assertTrue(h.get("report").asText().contains("MinCountConstraintComponent") && h.get("report").asText().contains("owner"), h.toString());
        assertTrue(h.get("resolution").isNull());
        assertTrue(h.get("you").get("revalidate").asBoolean() && h.get("you").get("release").asBoolean());
        String reportSha = h.get("reportSha256").asText();
        assertTrue(sql("SELECT outcome || ' ' || target FROM suci.audit_log WHERE action = 'holdshelf.read' AND principal_id = 'cora'")
                .contains("ALLOWED " + v + "@2 (hold " + hold + "): report read"), "reading a report that quotes held content is audited");

        // validated again against the same binding: the same report, still held
        act("cora", hold, "revalidate", null).andExpect(status().isOk()).andExpect(jsonPath("$.resolution").isEmpty())
                .andExpect(jsonPath("$.reportSha256").value(reportSha)).andExpect(jsonPath("$.violations").value(1));
        // the binding fixed (back to 0.1.0, where an owner is optional): revalidating publishes it
        bind(stack("Revalidate"), V1);
        act("cora", hold, "revalidate", null).andExpect(status().isOk()).andExpect(jsonPath("$.resolution").value("REVALIDATED"));
        JsonNode done = await("wes", second.get("acquisitionId").asText());
        assertEquals("DONE", done.get("state").asText(), done.toString());
        assertEquals("RELEASED", step(done, "publish").get("detail").get("event").asText(), "the quarantine is ended");
        assertEquals(V1, step(done, "validate").get("detail").get("ontologies").get(0).get("versionIri").asText());
        assertTrue(readerSees("priya", v).contains(secondCard));
        try (var bot = mcp("risk-bot")) {
            assertTrue(text(bot.callTool(new McpSchema.CallToolRequest("get_edition", Map.of("edition", v)))).contains("Second issue"));
        }
        // a resolved hold is evidence: it still answers, with nothing left to do, and is off the open list
        JsonNode after = get200("cora", "/api/v1/holdshelf/" + hold);
        assertEquals("REVALIDATED", after.get("resolution").asText());
        assertEquals("cora", after.get("resolvedBy").asText());
        assertFalse(after.get("you").get("revalidate").asBoolean() || after.get("you").get("release").asBoolean());
        act("cora", hold, "revalidate", null).andExpect(status().isConflict());
        assertTrue(get200("cora", "/api/v1/holdshelf", "under", stack("Revalidate")).get("count").asInt() == 0);
        // the graph carries its provenance, and conforms to what it was validated against
        List<com.ash.suci.graph.model.Quad> graph = StubGraphWriter.GRAPHS.get(graphOf(secondCard));
        if (graph != null) {                                              // the stub keeps the graphs it wrote (a real provider is queried in its own lane)
            String nq = String.join("\n", graph.stream().map(com.ash.suci.dock.graph.NQuads::line).toList());
            assertTrue(nq.contains("<http://purl.org/dc/terms/conformsTo> <" + V1 + ">") && nq.contains("prov#wasRevisionOf> <" + graphIri + ">"), nq);
        }
    }

    String graphOf(String card) throws Exception {
        return sql("SELECT edition_graph_uri FROM suci.catalog_cards WHERE card_id = '" + card + "'").getFirst();
    }

    @Test
    void releaseNeedsAnotherCuratorAndAReasonAndWithdrawnIsNeverShown() throws Exception {
        String v = volume("Release", "Limits Policy");
        bind(stack("Release"), STRICT);
        JsonNode held = upload("cora", v, policy("Limits, first draft.", false));
        assertEquals("HELD", held.get("state").asText());
        String card = held.get("upload").get("cardId").asText();
        String hold = holdOf(card);
        JsonNode mine = get200("cora", "/api/v1/holdshelf/" + hold);
        assertFalse(mine.get("you").get("release").asBoolean(), "the acquirer may not release it");
        assertTrue(mine.get("you").get("revalidate").asBoolean());

        act("cora", hold, "release", "I wrote it and I like it.").andExpect(status().isForbidden());
        act("wes", hold, "release", "a writer cannot release anything").andExpect(status().isNotFound());   // may not review: not there
        act("carl", hold, "release", "too short").andExpect(status().isBadRequest());
        act("carl", hold, "release", null).andExpect(status().isBadRequest());
        assertTrue(readerSees("priya", v).isEmpty());
        act("carl", hold, "release", "Owner is named in section 2; the template omitted the key.").andExpect(status().isOk())
                .andExpect(jsonPath("$.resolution").value("RELEASED")).andExpect(jsonPath("$.you.release").value(false));
        JsonNode done = await("cora", held.get("acquisitionId").asText());
        assertEquals("DONE", done.get("state").asText(), done.toString());
        assertEquals("DONE", step(done, "graph").get("state").asText());
        // the release takes effect at the publish step, once the graph is written, and names the curator who released it
        assertEquals("RELEASED", step(done, "publish").get("detail").get("event").asText());
        assertEquals("carl", step(done, "publish").get("detail").get("releasedBy").asText());
        assertEquals(List.of(card), readerSees("priya", v), "released and published: readers see it");
        assertEquals(List.of("CREATE_GRAPH"), sql("SELECT kind FROM suci.graph_outbox WHERE graph_iri = '" + graphOf(card) + "'"));
        List<String> events = sql("SELECT kind || ' ' || actor FROM suci.edition_events WHERE card_id = '" + card + "' ORDER BY at");
        assertEquals(List.of("QUARANTINED dock", "RELEASED carl"), events);
        assertEquals(List.of("t"), sql("SELECT (SELECT max(at) FROM suci.edition_events WHERE card_id = '" + card + "' AND kind = 'RELEASED') > "
                + "(SELECT max(at) FROM suci.edition_events WHERE card_id = '" + card + "' AND kind = 'QUARANTINED')"));
        act("carl", hold, "release", "once more, with feeling").andExpect(status().isConflict());

        // withdrawn: never shown, the acquisition fails, readers stay on @1
        JsonNode again = upload("wes", v, policy("Limits, second draft.", false));
        String hold2 = holdOf(again.get("upload").get("cardId").asText());
        act("carl", hold2, "withdraw", "Superseded by a draft still being written.").andExpect(status().isOk())
                .andExpect(jsonPath("$.resolution").value("WITHDRAWN"));
        assertEquals("FAILED", await("wes", again.get("acquisitionId").asText()).get("state").asText());
        assertEquals(List.of(card), readerSees("priya", v));
        JsonNode w = get200("carl", "/api/v1/holdshelf/" + hold2);
        assertEquals("WITHDRAWN", w.get("resolution").asText());
        assertEquals("Superseded by a draft still being written.", w.get("note").asText());

        List<String> audit = sql("SELECT action || ' ' || outcome FROM suci.audit_log WHERE action LIKE 'holdshelf.%'");
        assertTrue(audit.containsAll(List.of("holdshelf.release DENIED", "holdshelf.release FAILED", "holdshelf.release ALLOWED",
                "holdshelf.withdraw ALLOWED")), audit.toString());
        assertTrue(audit.stream().allMatch(a -> a.endsWith(" ALLOWED") || a.endsWith(" DENIED") || a.endsWith(" FAILED")));
    }

    @Test
    void holdsAreScopedLikeTheNodesTheyAreIn() throws Exception {
        String v = volume("Unknown", "Odd Thing");
        bind(stack("Unknown"), V1);
        JsonNode odd = upload("wes", v, "---\ntype: Spaceship\ntitle: Not a document class\n---\nWarp drive specifications.\n");
        assertEquals("HELD", odd.get("state").asText());
        String hold = holdOf(odd.get("upload").get("cardId").asText());
        JsonNode h = get200("cora", "/api/v1/holdshelf/" + hold);
        assertEquals("UNKNOWN_CLASS", h.get("reason").asText());
        assertTrue(h.get("report").asText().contains("'Spaceship'"), h.toString());

        // a reader of the Bank may look at the shelf but sees no hold, and no count of them
        JsonNode reader = get200("priya", "/api/v1/holdshelf", "under", RISK);
        assertEquals(0, reader.get("count").asInt());
        assertEquals(0, reader.get("holds").size());
        assertFalse(reader.get("you").get("revalidate").asBoolean());
        mvc.perform(get("/api/v1/holdshelf/" + hold).header("Authorization", bearer("priya"))).andExpect(status().isNotFound());
        act("priya", hold, "revalidate", null).andExpect(status().isNotFound());
        // a node the caller cannot see answers 404, as does a hold under it
        mvc.perform(get("/api/v1/holdshelf").param("under", RISK).header("Authorization", bearer("nora"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/holdshelf").param("under", "ou=Nowhere,o=Bank").header("Authorization", bearer("cora"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/holdshelf/" + hold).header("Authorization", bearer("nora"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/holdshelf/" + UUID.randomUUID()).header("Authorization", bearer("cora"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/holdshelf/not-a-hold").header("Authorization", bearer("cora"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/holdshelf").header("Authorization", bearer("cora"))).andExpect(status().isBadRequest());
        // the curator sees it, counted
        JsonNode curator = get200("cora", "/api/v1/holdshelf", "under", stack("Unknown"));
        assertEquals(1, curator.get("count").asInt());
        assertTrue(curator.get("you").get("revalidate").asBoolean() && curator.get("you").get("release").asBoolean());
        JsonNode item = curator.get("holds").get(0);
        for (String f : List.of("holdId", "volume", "volumeName", "edition", "reason", "violations", "heldAt", "bindings")) {
            assertNotNull(item.get(f), f);
        }
    }

    @Test
    void withNoBindingsAnEditionPassesWithNoOntologies() throws Exception {
        ontologies();
        JsonNode a = upload("wes", volume("Open", "Free Note"), policy("No ontology is bound here.", false));
        assertEquals("DONE", a.get("state").asText(), a.toString());
        assertEquals(0, step(a, "resolve").get("detail").get("ontologies").size());
        assertEquals(0, step(a, "validate").get("detail").get("ontologies").size());
        assertTrue(step(a, "validate").get("detail").get("conforms").asBoolean());
    }

    @Test
    void shapesBeyondShaclCoreAreRefusedAtPublishing() throws Exception {
        String owl = "<https://ns.test.example/sparql> a <http://www.w3.org/2002/07/owl#Ontology> ; "
                + "<http://www.w3.org/2002/07/owl#versionIRI> <https://ns.test.example/sparql/1> .";
        String shacl = "@prefix sh: <http://www.w3.org/ns/shacl#> .\n<urn:x:s> a sh:NodeShape ; sh:targetClass <urn:x:C> ; "
                + "sh:sparql [ sh:select \"SELECT $this WHERE { }\" ] .";
        String linkml = "id: https://ns.test.example/sparql";
        ObjectNode b = json.createObjectNode().put("format", "suci-ontology-bundle/1").put("ontologyIri", "https://ns.test.example/sparql")
                .put("versionIri", "https://ns.test.example/sparql/1").put("version", "1").put("title", "SPARQL").put("linkml", linkml).put("owl", owl)
                .put("shacl", shacl);
        b.putObject("sha256").put("linkml", OntologyBundle.sha256(linkml)).put("owl", OntologyBundle.sha256(owl)).put("shacl", OntologyBundle.sha256(shacl));
        mvc.perform(post("/api/v1/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(b)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("the SHACL uses sh:sparql or sh:js, and only SHACL Core is accepted."));
    }

    @Test
    void shreddingDropsTheGraphAndEmptiesTheReport() throws Exception {
        String v = volume("Shred", "Shred Policy");
        bind(stack("Shred"), STRICT);
        JsonNode ok = upload("wes", v, policy("A secret that conforms.", true));
        assertEquals("DONE", ok.get("state").asText());
        JsonNode bad = upload("wes", v, policy("A secret that does not.", false));
        assertEquals("HELD", bad.get("state").asText());
        String okGraph = ok.get("upload").get("graph").asText();
        String hold = holdOf(bad.get("upload").get("cardId").asText());
        assertTrue(get200("cora", "/api/v1/holdshelf/" + hold).get("report").asText().length() > 0);
        assertTrue(sql("SELECT octet_length(body) FROM suci.graph_outbox WHERE graph_iri = '" + okGraph + "'").stream().allMatch(n -> Integer.parseInt(n) > 0));
        String okCard = ok.get("upload").get("cardId").asText();
        String badCard = bad.get("upload").get("cardId").asText();
        String cards = "('" + okCard + "', '" + badCard + "')";
        assertTrue(Integer.parseInt(sql("SELECT count(*) FROM suci.extractions WHERE card_id IN " + cards).getFirst()) > 0, "the Dock extracted both");
        // what later tiers and the index write, so the shred is shown to reach them too
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement()) {
            st.execute("INSERT INTO suci.facts (card_id, tier, ordinal, kind, value, value_text, currency, span_ref, extractor) VALUES ('" + okCard
                    + "', 1, 0, 'LIMIT', 5000000, 'EUR 5,000,000', 'EUR', 'char=0,9', 'test')");
            st.execute("INSERT INTO suci.catalog_chunks (chunk_id, card_id, ltree_path, edition_graph, heading, content) SELECT 'ch-" + okCard + "', '" + okCard
                    + "', ltree_path, '" + okGraph + "', 'Credit Policy', 'A secret that conforms.' FROM suci.library_nodes WHERE call_number = '" + v + "'");
            st.execute("INSERT INTO suci.chunk_vectors (chunk_id, model_id, embedding) VALUES ('ch-" + okCard + "', 'emb-test', '[0.1,0.2,0.3]')");
        }

        for (String key : new java.util.TreeSet<>(List.of(ok.get("upload").get("keyId").asText(), bad.get("upload").get("keyId").asText()))) {
            editionKeys.destroy(key, "key-custodian", UUID.randomUUID());
        }
        JsonNode h = get200("cora", "/api/v1/holdshelf/" + hold);
        assertTrue(h.get("report").isNull(), "the report quoted the content");
        assertEquals(64, h.get("reportSha256").asText().length(), "its hash stays as the proof");
        assertEquals(List.of("CREATE_GRAPH 0", "DROP_GRAPH"), sql("SELECT kind || CASE WHEN kind = 'DROP_GRAPH' THEN '' ELSE ' ' || octet_length(body) END "
                + "FROM suci.graph_outbox WHERE graph_iri = '" + okGraph + "' ORDER BY position"));
        assertTrue(sql("SELECT 1 FROM suci.rdf_graphs WHERE iri = '" + okGraph + "' AND dropped_at IS NULL").isEmpty(), "no live graph remains");
        // no table holds text taken from either Edition: extractions, facts, chunks and their vectors, graph change bodies, hold reports
        assertEquals(List.of("0"), sql("SELECT (SELECT count(*) FROM suci.extractions WHERE card_id IN " + cards + ") + (SELECT count(*) FROM suci.facts "
                + "WHERE card_id IN " + cards + ") + (SELECT count(*) FROM suci.catalog_chunks WHERE card_id IN " + cards + ") + (SELECT count(*) FROM "
                + "suci.chunk_vectors WHERE chunk_id = 'ch-" + okCard + "') + (SELECT count(*) FROM suci.graph_outbox o JOIN suci.catalog_cards cc ON "
                + "cc.edition_graph_uri = o.graph_iri WHERE cc.card_id IN " + cards + " AND o.kind <> 'DROP_GRAPH' AND octet_length(o.body) > 0) + "
                + "(SELECT count(*) FROM suci.hold_shelf WHERE card_id IN " + cards + " AND report_ttl IS NOT NULL)"));
        assertTrue(sql("SELECT 1 FROM suci.extractions WHERE value::text LIKE '%secret%' UNION ALL SELECT 1 FROM suci.catalog_chunks WHERE content LIKE "
                + "'%secret%' UNION ALL SELECT 1 FROM suci.hold_shelf WHERE report_ttl LIKE '%secret%'").isEmpty(), "the secret is nowhere in the catalogue");
        if (StubGraphWriter.GRAPHS.containsKey(okGraph) || !StubGraphWriter.GRAPHS.isEmpty()) {
            assertFalse(StubGraphWriter.GRAPHS.containsKey(okGraph));
        }
    }

    @Test
    void anAgentAndItsSponsorAreOnePersonAtTheHoldShelf() throws Exception {
        // an agent made through the API is sponsored by the person who made it
        mvc.perform(post("/api/v1/admin/people").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"root-bot\",\"kind\":\"AGENT\",\"name\":\"Root's agent\",\"library\":\"o=Bank\"}")).andExpect(status().isCreated());
        assertEquals(List.of("root"), sql("SELECT sponsor FROM suci.principals WHERE principal_id = 'root-bot'"));
        mvc.perform(post("/api/v1/admin/people").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"root-person\",\"kind\":\"USER\",\"name\":\"Not an agent\",\"library\":\"o=Bank\"}")).andExpect(status().isCreated());
        assertEquals(java.util.Collections.singletonList(null), sql("SELECT sponsor FROM suci.principals WHERE principal_id = 'root-person'"));

        // carl's agent uploads; carl may not release it, another curator may
        String v = volume("Agent", "Bot Policy");
        bind(stack("Agent"), STRICT);
        JsonNode held = upload("carl-bot", v, policy("Drafted by an agent.", false));
        assertEquals("HELD", held.get("state").asText(), held.toString());
        String hold = holdOf(held.get("upload").get("cardId").asText());
        assertFalse(get200("carl", "/api/v1/holdshelf/" + hold).get("you").get("release").asBoolean(), "the sponsor is the acquirer, for four eyes");
        act("carl", hold, "release", "My agent drafted it and it reads fine.").andExpect(status().isForbidden());
        assertTrue(sql("SELECT outcome FROM suci.audit_log WHERE action = 'holdshelf.release' AND principal_id = 'carl' AND target LIKE '%"
                + hold + "%'").contains("DENIED"));
        assertTrue(get200("cora", "/api/v1/holdshelf/" + hold).get("you").get("release").asBoolean());
        act("cora", hold, "release", "Reviewed by a second curator; the owner is in the text.").andExpect(status().isOk());
        assertEquals("DONE", await("carl-bot", held.get("acquisitionId").asText()).get("state").asText());
    }
}
