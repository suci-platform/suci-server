// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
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
 * The built-in slices in the leakage world (S9 gate 8, Sprint 10). Tier 2's mentions are written in {@code extract2} and the facts in
 * {@code facts}, both before {@code validate}: so an Edition the gate holds, one a curator then withdraws, one superseded and one shredded
 * all had slices written. This proves none of them is ever read, over REST (every selector, now and as of earlier), MCP, property paths, the
 * explorer and the facts API, by a reader, a curator and the acquirer; and that the mentions selector is the only way to the mentions of the
 * Edition in effect, which the default selection leaves out.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class SliceLeakageServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-slices";
    static final String RISK = "ou=Risk,o=Bank", ON = "ou=On," + RISK, OPS = "ou=Ops,o=Bank";
    static final String RUN = HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
    static final String ALL = "SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }";
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;
    static FakeExtractServer worker;

    @Autowired
    MockMvc mvc;
    @Autowired
    PgEditionKeys keys;
    @Autowired
    javax.sql.DataSource shredDs;          // S17 review L13: a key.shred needs three people
    @LocalServerPort
    int port;
    final ObjectMapper json = new ObjectMapper();

    static String volume(String v) {
        return "cn=" + v + "," + ON;
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_slices_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
            dir.add(CallNumber.parse(OPS), NodeType.WING, "Ops");
            for (String v : List.of("Shown", "Versions", "Held", "Withdrawn", "Shred")) {
                dir.add(CallNumber.parse(volume(v)), NodeType.VOLUME, v);
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(3600);
            for (String[] p : List.of(new String[] {"wes", "writer", "o=Bank"}, new String[] {"root", "admin", "o=Bank"},
                    new String[] {"rita", "reader", RISK}, new String[] {"cleo", "curator", RISK}, new String[] {"tess", "reader", OPS})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], p[1], CallNumber.parse(p[2]), before, "setup");
            }
        }
        worker = new FakeExtractServer().start(0);
        int workerPort = worker.port();
        registry.add("suci.node.id", () -> "slices-1");
        registry.add("suci.node.address", () -> "http://localhost:19497");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-slices-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.dock.poll-millis", () -> "200");
        registry.add("suci.extract.tier2.enabled-under", () -> RISK);
        registry.add("suci.extract.tier2.endpoint", () -> "127.0.0.1:" + workerPort);
        registry.add("suci.extract.tier2.labels", () -> "organisation,location,person");
        registry.add("suci.extract.tier2.model-sha256", () -> FakeExtractServer.MODEL);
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
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(3600), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    static String text(String key, String type) {
        return "---\n" + (type == null ? "" : "type: " + type + "\n") + "title: Review " + key + "\nreference: SLICE" + RUN + key + "\n---\n\n# Review "
                + key + "\n\nDeutsche Bank AG, Frankfurt, asked Müller about Canada. The limit is EUR 5m.\n";
    }

    JsonNode publish(String volume, String text, String finalState) throws Exception {
        JsonNode up = json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", volume).header("Authorization", bearer("wes"))
                .contentType(MediaType.parseMediaType("text/markdown")).content(text.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String id = up.get("acquisition").get("acquisitionId").asText();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            String state = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + id).header("Authorization", bearer("wes"))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString()).get("state").asText();
            if (!"RUNNING".equals(state)) {
                assertEquals(finalState, state);
                return up;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + id + " did not finish");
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

    String dbNow() throws Exception {
        return sql("SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')").getFirst();
    }

    String query(String who, ObjectNode body) throws Exception {
        return mvc.perform(post("/api/v1/graph/query").header("Authorization", bearer(who)).contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    String mcp(String who, String sparql, String... kg) throws Exception {
        String call = json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/call", "params",
                Map.of("name", "query_graph", "arguments", Map.of("sparql", sparql, "limit", 500, "kg", List.of(kg)))));
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/mcp")).header("Authorization", bearer(who))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(call)).build();
        String body = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString()).body().strip();
        if (!body.startsWith("{")) {
            body = body.lines().filter(l -> l.startsWith("data:")).findFirst().orElse("data:{}").substring(5).strip();
        }
        JsonNode result = json.readTree(body).path("result");
        assertFalse(result.isMissingNode(), body);
        return result.toString();
    }

    // ------------------------------------------------------------------------------------------------------------------------- the world

    record Edition(String key, String cardId, String graph) {
    }

    static Edition shown;
    static List<Edition> unread;
    static String afterAll;

    synchronized void world() throws Exception {
        if (shown != null) {
            return;
        }
        // the test ontology bound at Held and Withdrawn: an Edition of a class it does not have is held
        String ont = "https://ns.suci.example/test", v1 = ont + "/0.1.0";
        mvc.perform(post("/api/v1/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content(getClass().getResourceAsStream("/ontology/suci-test-bundle.json").readAllBytes())).andExpect(status().isCreated());
        for (String v : List.of("Held", "Withdrawn")) {
            mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("at", volume(v), "ontologyIri", ont, "versionIri", v1)))).andExpect(status().isOk());
        }

        JsonNode s = publish(volume("Shown"), text("shown", null), "DONE");
        shown = new Edition("shown", s.get("cardId").asText(), s.get("graph").asText());
        JsonNode first = publish(volume("Versions"), text("v1", null), "DONE");
        publish(volume("Versions"), text("v2", null), "DONE");
        JsonNode held = publish(volume("Held"), text("held", "Spaceship"), "HELD");
        JsonNode gone = publish(volume("Withdrawn"), text("withdrawn", "Spaceship"), "HELD");
        String hold = sql("SELECT hold_id FROM suci.hold_shelf WHERE card_id = '" + gone.get("cardId").asText() + "'").getFirst();
        mvc.perform(post("/api/v1/holdshelf/" + hold + "/withdraw").header("Authorization", bearer("cleo")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"Withdrawn: the document names a class we do not hold.\"}")).andExpect(status().isOk());
        JsonNode shred = publish(volume("Shred"), text("shred", null), "DONE");
        com.ash.suci.app.ShredApproval.destroy(keys, shredDs, shred.get("keyId").asText(), "key-custodian");
        unread = List.of(new Edition("v1", first.get("cardId").asText(), first.get("graph").asText()),
                new Edition("held", held.get("cardId").asText(), held.get("graph").asText()),
                new Edition("withdrawn", gone.get("cardId").asText(), gone.get("graph").asText()),
                new Edition("shred", shred.get("cardId").asText(), shred.get("graph").asText()));
        afterAll = dbNow();
    }

    /**
     * What would show an unread Edition's slices: its card id (in the slices' names) and the subjects within its Edition IRI ({@code #m0},
     * {@code #q0}). The bare Edition IRI is no sign: the Edition that superseded it names it, as published history.
     */
    static void noneOf(String where, String answer) {
        for (Edition e : unread) {
            assertFalse(answer.contains(e.cardId()), where + " shows the " + e.key() + " Edition's slices: " + answer);
            assertFalse(answer.contains(e.graph() + "#"), where + " shows the " + e.key() + " Edition's mentions or facts: " + answer);
        }
    }

    // --------------------------------------------------------------------------------------------------------------------------- tests

    @Test
    void everyUnreadEditionHadItsSlicesWrittenBeforeValidate() throws Exception {
        world();
        for (Edition e : List.of(unread.get(1), unread.get(2))) {
            assertEquals(List.of("urn:kg:facts/" + e.cardId(), "urn:kg:mentions/" + e.cardId()), sql("SELECT iri FROM suci.rdf_graphs WHERE card_id = '"
                    + e.cardId() + "' AND tier = 'DOMAIN' AND dropped_at IS NULL ORDER BY iri"), e.key() + ": written, and still there");
        }
        assertEquals(List.of("2"), sql("SELECT count(*) FROM suci.rdf_graphs WHERE card_id = '" + unread.get(0).cardId() + "' AND tier = 'DOMAIN' "
                + "AND dropped_at IS NULL"), "the superseded Edition keeps its slices: they are history");
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.rdf_graphs WHERE card_id = '" + unread.get(3).cardId() + "' AND dropped_at IS NULL"),
                "the shredded Edition's are dropped");
    }

    @Test
    void noSelectorNoDoorAndNoTimeReadsTheSlicesOfAHeldWithdrawnSupersededOrShreddedEdition() throws Exception {
        world();
        String path = "SELECT ?a ?b WHERE { ?a <urn:suci:vocab:label>/^<urn:suci:vocab:label> ?b }";
        List<ObjectNode> bodies = new ArrayList<>();
        for (String q : List.of(ALL, path)) {
            bodies.add(json.createObjectNode().put("query", q));
            for (List<String> kg : List.of(List.of("mentions"), List.of("facts"), List.of("mentions", "facts", "tier3"))) {
                ObjectNode b = json.createObjectNode().put("query", q);
                kg.forEach(b.putArray("kg")::add);
                bodies.add(b);
                bodies.add(b.deepCopy().put("graphs", "all"));
                bodies.add(b.deepCopy().put("validAt", afterAll).put("knownAt", afterAll));
            }
        }
        int probes = 0;
        for (String who : List.of("rita", "cleo", "wes", "tess", "root")) {
            for (ObjectNode b : bodies) {
                noneOf(who + " REST " + b, query(who, b));
                probes++;
            }
            noneOf(who + " MCP", mcp(who, ALL));
            for (String[] kg : new String[][] {{"mentions"}, {"facts"}, {"mentions", "facts", "tier3"}}) {
                noneOf(who + " MCP kg " + List.of(kg), mcp(who, ALL, kg));
            }
            noneOf(who + " facts", mvc.perform(get("/api/v1/facts").param("limit", "1000").header("Authorization", bearer(who))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            noneOf(who + " facts as of", mvc.perform(get("/api/v1/facts").param("limit", "1000").param("validAt", afterAll).param("knownAt", afterAll)
                    .header("Authorization", bearer(who))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            for (Edition e : unread) {
                for (String node : List.of(e.graph() + "#m0", e.graph() + "#q0")) {
                    mvc.perform(get("/api/v1/graph/node").param("iri", node).header("Authorization", bearer(who))).andExpect(status().isNotFound());
                }
            }
            probes += 3 + unread.size() * 2;
        }
        assertTrue(probes > 100, "probes: " + probes);
    }

    @Test
    void mentionsAreLeftOutOfTheDefaultSelectionAndTheMentionsSelectorReadsThem() throws Exception {
        world();
        String mentions = "urn:kg:mentions/" + shown.cardId(), facts = "urn:kg:facts/" + shown.cardId();
        String byDefault = query("rita", json.createObjectNode().put("query", ALL));
        assertTrue(byDefault.contains(shown.graph()), "the Edition graph is read");
        assertFalse(byDefault.contains(mentions) || byDefault.contains(facts), "no built-in slice by default: " + byDefault);
        assertFalse(mcp("rita", ALL).contains(mentions), "nor over MCP");
        assertTrue(mcp("rita", ALL, "mentions").contains(mentions), "but named, over MCP too");
        assertFalse(mcp("rita", ALL, "mentions").contains(facts), "and only what is named");
        assertTrue(mcp("rita", ALL, "facts").contains(facts));
        assertTrue(mcp("rita", ALL, "Not a slug").contains("kg names Domain KGs by their slugs"), "a wrong name is refused in words");
        mvc.perform(get("/api/v1/graph/node").param("iri", shown.graph() + "#m0").header("Authorization", bearer("rita"))).andExpect(status().isNotFound());

        ObjectNode m = json.createObjectNode().put("query", ALL);
        m.putArray("kg").add("mentions");
        String onlyMentions = query("rita", m);
        assertTrue(onlyMentions.contains(mentions) && onlyMentions.contains("Deutsche Bank AG"), onlyMentions);
        assertFalse(onlyMentions.contains(facts) || onlyMentions.contains("\"" + shown.graph() + "\""), "the mentions selector reads mentions only");
        ObjectNode f = json.createObjectNode().put("query", ALL);
        f.putArray("kg").add("facts");
        String onlyFacts = query("rita", f);
        assertTrue(onlyFacts.contains(facts) && onlyFacts.contains("EUR 5m"), onlyFacts);
        assertFalse(onlyFacts.contains(mentions));
        String tess = query("tess", m);
        assertFalse(tess.contains(mentions), "the selector never reaches outside the reader's card");
    }

    @Test
    void theReservedSlugsCannotNameADomainKg() throws Exception {
        for (String slug : List.of("mentions", "facts", "tier3")) {
            String body = "{\"slug\":\"" + slug + "\",\"displayName\":\"x\",\"node\":\"" + RISK + "\"}";
            int st = mvc.perform(post("/api/v1/graph/kgs").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andReturn().getResponse().getStatus();
            assertEquals(400, st, slug);
        }
    }
}
