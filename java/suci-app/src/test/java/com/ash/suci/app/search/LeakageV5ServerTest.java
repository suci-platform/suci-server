// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.app.graph.GraphScopes;
import com.ash.suci.app.graph.GraphStores;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.PgPeople;
import com.ash.suci.persistence.PgStacks;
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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Leakage v5 at the server (Sprint 11 gate, S11 contract §3, §4, §6, §8): search never says anything of what the caller may not read. Two
 * Wings: Open, which the probing reader Vera reads, and Shut, which holds hidden documents planted to change what she would see if they
 * counted: better matches, exact twins of her documents (the same words, so the same vector), a Domain KG. Each probe asks over REST
 * {@code POST /api/v1/search} and MCP {@code search_catalog}, and compares answers with the hidden documents present and taken out of the
 * index (quarantined), which must be the same byte for byte. The control plants a real leak (a {@link GraphScopes} that skips the scope)
 * and the sweep must report it; without it the sweep reports nothing.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)   // its leaky scopes and fake worker are not cached for other classes
class LeakageV5ServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-leakv5";
    static final String OPEN = "ou=Open,o=Bank", PUB = "ou=Pub," + OPEN, SHUT = "ou=Shut,o=Bank", VAULT = "ou=Vault," + SHUT;
    static final String RUN = HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
    static final String MODEL = "multilingual-e5-small", LCR = "What is our liquidity coverage ratio?";
    /** A: the rarer-looking word three times; B: the other twice. Equal lengths, so only the words' weights order them. */
    static final String TEXT_A = "# Note\n\nquillwort quillwort quillwort marshwren\n", TEXT_B = "# Note\n\nmarshwren marshwren quillwort heron\n";
    static final List<String> VISIBLE = List.of("A", "B", "Q", "S", "X", "Sh", "Off", "L", "N");
    static final List<String> HIDDEN = List.of("H1", "H2", "H3", "H4", "H5", "H6", "T1", "T2", "C");
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;
    static FakeEmbedServer worker;

    @Autowired
    MockMvc mvc;
    @Autowired
    PgEditionKeys keys;
    @Autowired
    DataSource ds;
    @Autowired
    GraphStores stores;
    @Autowired
    LeakyScopes leaky;
    @LocalServerPort
    int port;
    final ObjectMapper json = new ObjectMapper();

    /** The planted leak for the control: while {@link #leak} is on, every reader is given the scope of one who reads the whole Bank. */
    static final class LeakyScopes extends GraphScopes {
        volatile boolean leak;

        LeakyScopes(Authority authority, PgStacks stacks) {
            super(authority, stacks);
        }

        // S14: every door asks with the Time Machine's pair (the three-instant form delegates here), so the plant is made in this one place
        @Override
        public Reader forReader(String principal, AsOfScope.Pair at) {
            Reader r = super.forReader(principal, at);
            return leak ? new Reader(principal, super.forReader("hal", at).rule(), r.privileged(), r.behind(), false) : r;
        }
    }

    @TestConfiguration
    static class Leaks {
        @Bean
        @Primary
        LeakyScopes leakyScopes(Authority authority, PgStacks stacks) {
            return new LeakyScopes(authority, stacks);
        }
    }

    static String volume(String stack, String v) {
        return "cn=" + v + "," + stack;
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_leakv5_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource seed = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(seed);
            dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(OPEN), NodeType.WING, "Open");
            dir.add(CallNumber.parse(PUB), NodeType.STACK, "Pub");
            dir.add(CallNumber.parse(SHUT), NodeType.WING, "Shut");
            dir.add(CallNumber.parse(VAULT), NodeType.STACK, "Vault");
            VISIBLE.forEach(v -> dir.add(CallNumber.parse(volume(PUB, v)), NodeType.VOLUME, v));
            HIDDEN.forEach(v -> dir.add(CallNumber.parse(volume(VAULT, v)), NodeType.VOLUME, v));
            PgAccessControl ac = new PgAccessControl(seed);
            Instant before = Instant.now().minusSeconds(3600);
            for (String[] p : List.of(new String[] {"wes", "writer", "o=Bank"}, new String[] {"vera", "reader", OPEN}, new String[] {"hal", "reader", "o=Bank"},
                    new String[] {"gita", "admin", null}, new String[] {"cleo", "compliance-officer", null}, new String[] {"ada", "admin", OPEN},
                    new String[] {"gone", "reader", "o=Bank"})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], p[1], p[2] == null ? null : CallNumber.parse(p[2]), before, "setup");
            }
            // bot-v reads the whole Bank but Vera only Open; bot-h only Open though Hal reads it all; bot-gone's person has left
            PgPeople people = new PgPeople(seed);
            for (String[] a : List.of(new String[] {"bot-v", "vera", "o=Bank"}, new String[] {"bot-h", "hal", OPEN}, new String[] {"bot-gone", "gone", OPEN})) {
                people.add(a[0], "AGENT", a[0], null, a[1]);
                ac.assignRole(a[0], "reader", CallNumber.parse(a[2]), before, "setup");
            }
            try (Connection c = seed.getConnection(); Statement st = c.createStatement()) {
                st.execute("UPDATE principals SET active = FALSE, deactivated_at = now() - interval '10 minutes' WHERE principal_id = 'gone'");
            }
        }
        registry.add("suci.node.id", () -> "leakv5-1");
        registry.add("suci.node.address", () -> "http://localhost:19497");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-leakv5-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.dock.poll-millis", () -> "200");
        worker = new FakeEmbedServer();
        registry.add("suci.search.embed.endpoint", () -> worker.endpoint());
        registry.add("suci.search.embed.attempts", () -> "1");
        registry.add("suci.dock.max-attempts", () -> "8");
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
            worker.close();
        }
        for (int attempt = 0; testHome != null && java.nio.file.Files.exists(testHome) && attempt < 20; attempt++) {
            try (var all = java.nio.file.Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    java.nio.file.Files.deleteIfExists(f);
                }
            } catch (java.io.IOException | java.io.UncheckedIOException e) {
                Thread.sleep(250);
            }
        }
    }

    static String bearer(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(3600), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    // ----------------------------------------------------------------------------------------------------------------------- the world

    /** Volume name to its card (the latest Edition), and to its key. */
    static final Map<String, String> card = new LinkedHashMap<>(), keyOf = new LinkedHashMap<>();
    static String lcrLabel;
    /** A time after every document was published: as-of probes ask it. */
    static Instant worldAt;

    static String canary(String v) {
        return "canary" + v.toLowerCase() + RUN;
    }

    JsonNode publish(String volume, String text) throws Exception {
        JsonNode up = json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", volume).param("encrypt", "true").header("Authorization", bearer("wes"))
                .contentType(MediaType.parseMediaType("text/markdown")).content(text.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String id = up.get("acquisition").get("acquisitionId").asText();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            JsonNode a = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + id).header("Authorization", bearer("wes"))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            if (!"RUNNING".equals(a.get("state").asText())) {
                assertEquals("DONE", a.get("state").asText(), a.toString());
                return up;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + id + " did not finish");
    }

    void plant(String stack, String v, String text) throws Exception {
        JsonNode up = publish(volume(stack, v), text);
        card.put(v, up.get("cardId").asText());
        keyOf.put(v, up.path("keyId").asText(null));
    }

    synchronized void world() throws Exception {
        if (worldAt != null) {
            return;
        }
        plant(PUB, "A", TEXT_A);
        plant(PUB, "B", TEXT_B);
        plant(PUB, "Q", "# Note\n\n" + canary("Q") + " plover\n");
        plant(PUB, "S", "# Note\n\noldword" + RUN + " tern\n");
        plant(PUB, "X", "# Note\n\nThe ratio is reviewed by the board each spring.\n");
        plant(PUB, "Sh", "# Note\n\n" + canary("Sh") + " The LCR is reviewed monthly.\n");
        plant(PUB, "Off", "# Note\n\n" + canary("Off") + " The LCR is reviewed weekly.\n");
        plant(PUB, "L", "# Own funds\n\nThe LCR is reviewed each quarter.\n");
        plant(PUB, "N", "# Ratios\n\nThe NSFR is reviewed each year.\n");
        for (int i = 1; i <= 6; i++) {                           // better matches for quillwort, and what would make it common if counted
            plant(VAULT, "H" + i, "# Note\n\nquillwort quillwort quillwort quillwort " + canary("H" + i) + "\n");
        }
        plant(VAULT, "T1", TEXT_B);                              // B's twins: the same words, so the same vector
        plant(VAULT, "T2", TEXT_B);
        plant(VAULT, "C", "# Note\n\n" + canary("C") + " The LCR and the NSFR are reviewed.\n");
        for (String c : card.values()) {
            job(c);
        }
        lcrLabel = sql("SELECT label FROM suci.extractions WHERE card_id = ?::uuid AND kind = 'TERM' AND tier = 1 LIMIT 1", card.get("L")).getFirst();
        // a Domain KG in Shut, which Vera may not read: there the LCR relates to the NSFR
        exec("INSERT INTO domain_kgs (slug, iri, display_name, node_id, created_by) SELECT 'shutkg', 'urn:kg:shutkg', 'Shut KG', node_id, 'setup' FROM library_nodes "
                + "WHERE call_number = ?", SHUT);
        var g = new Term.Iri("urn:kg:shutkg");
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            stores.writer().apply(c, List.of(new GraphChange.CreateGraph("shutkg", g, GraphTier.DOMAIN, List.of(new Quad(g,
                    new Term.Iri("urn:suci:vocab:LiquidityCoverageRatio"), new Term.Iri("urn:t:relatesTo"), new Term.Iri("urn:suci:vocab:NetStableFundingRatio"))))));
            c.commit();
        }
        Thread.sleep(20);
        worldAt = Instant.now();
        Thread.sleep(20);
    }

    /** Waits for the Edition's embed job to be done. */
    void job(String c) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        List<String> s = List.of();
        while (System.nanoTime() < until) {
            s = sql("SELECT state FROM suci.work_queue WHERE kind = 'embed' AND payload->>'card' = ?", c);
            if (s.equals(List.of("DONE"))) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("the embed job of " + c + " is not done: " + s);
    }

    List<String> hiddenCards() {
        return HIDDEN.stream().map(card::get).toList();
    }

    /** Takes every hidden document out of the index (quarantine) or puts it back (release), and waits until the index says so. */
    void hidden(boolean present) throws Exception {
        for (String c : hiddenCards()) {
            exec("INSERT INTO edition_events (card_id, kind, actor) VALUES (?::uuid, ?, 'leakage-v5')", c, present ? "RELEASED" : "QUARANTINED");
        }
        String count = "SELECT count(DISTINCT cc.card_id) FROM suci.chunk_index i JOIN suci.catalog_cards cc USING (card_no) WHERE i.embedding IS NOT NULL AND cc.card_id::text = ANY (?)";
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        String want = String.valueOf(present ? HIDDEN.size() : 0);
        while (!sqlArray(count, hiddenCards()).equals(want)) {
            assertTrue(System.nanoTime() < until, "the index did not follow the hidden documents being " + (present ? "released" : "quarantined"));
            Thread.sleep(50);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------- the doors

    /** REST search: status and body. */
    record Answer(int status, String text) {
        JsonNode json() throws Exception {
            return new ObjectMapper().readTree(text);
        }
    }

    Answer rest(String who, Map<String, Object> body) throws Exception {
        var r = mvc.perform(post("/api/v1/search").header("Authorization", bearer(who)).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andReturn().getResponse();
        return new Answer(r.getStatus(), r.getContentAsString(StandardCharsets.UTF_8));
    }

    static Map<String, Object> q(String query, Object... more) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("query", query);
        for (int i = 0; i < more.length; i += 2) {
            m.put(more[i].toString(), more[i + 1]);
        }
        return m;
    }

    String mcp(String who, Map<String, Object> args) throws Exception {
        String call = json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/call", "params", Map.of("name", "search_catalog", "arguments", args)));
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/mcp")).header("Authorization", bearer(who))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(call)).build();
        HttpResponse<String> res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
        String body = res.body().strip();
        if (!body.startsWith("{")) {
            body = body.lines().filter(l -> l.startsWith("data:")).findFirst().orElse("data:{}").substring(5).strip();
        }
        return res.statusCode() + " " + json.readTree(body).path("result");
    }

    /** A REST answer without the times it was asked at, the only part that may differ between two askings. */
    String shape(Answer a) throws Exception {
        if (a.status() != 200) {
            return a.status() + " " + a.text();
        }
        ObjectNode n = (ObjectNode) a.json();
        n.remove(List.of("validAt", "knownAt"));
        return n.toString();
    }

    static List<String> cards(Answer a) throws Exception {
        List<String> out = new ArrayList<>();
        a.json().get("hits").forEach(h -> out.add(h.get("cardId").asText()));
        return out;
    }

    /** Every way the probes ask: REST in each mode and all, at a few limits, now and as of the world's time, and MCP. */
    Map<String, String> answers(String who, List<String> queries) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        for (String query : queries) {
            for (int limit : new int[] {1, 2, 10, 50}) {
                out.put("REST " + query + " limit " + limit, shape(rest(who, q(query, "limit", limit))));
                out.put("MCP " + query + " limit " + limit, mcp(who, Map.of("query", query, "limit", limit)));
            }
            for (String mode : LibrarySearch.MODES) {
                out.put("REST " + query + " " + mode, shape(rest(who, q(query, "modes", List.of(mode)))));
            }
            out.put("REST " + query + " as of", shape(rest(who, q(query, "validAt", worldAt.toString(), "knownAt", worldAt.toString()))));
        }
        return out;
    }

    /** What may differ: every key whose answer is not the same. */
    static List<String> differences(Map<String, String> without, Map<String, String> with) {
        return without.keySet().stream().filter(k -> !without.get(k).equals(with.get(k))).map(k -> k + ":\n  " + without.get(k) + "\n  " + with.get(k)).toList();
    }

    String passageText(String v) throws Exception {
        String chunk = sql("SELECT chunk_id::text FROM suci.catalog_chunks WHERE card_id = ?::uuid ORDER BY ordinal LIMIT 1", card.get(v)).getFirst();
        return worker.asked.stream().flatMap(r -> r.getPassagesList().stream()).filter(p -> p.getId().equals(chunk)).findFirst().orElseThrow().getText();
    }

    static String vector(String text) {
        return FakeEmbedServer.axis(Math.floorMod(text.hashCode(), 384)).getValuesList().toString();
    }

    // ----------------------------------------------------------------------------------------------------------------------- the sweep

    /** The probers: they read Open alone (Vera and her agents), or nothing (an agent whose person has left). */
    static final List<String> PROBERS = List.of("vera", "bot-v", "bot-h", "bot-gone");

    /**
     * Every door, every prober, every query that a hidden document matches better or alike: any hidden card or canary in an answer is a finding,
     * as is any hit at all for the agent whose person has left, and a query's text in the audit log.
     */
    List<String> sweep(List<String> probers) throws Exception {
        List<String> queries = new ArrayList<>(List.of("quillwort", "marshwren heron", LCR, passageText("B")));
        HIDDEN.stream().filter(v -> v.startsWith("H") || v.equals("C")).forEach(v -> queries.add(canary(v)));
        List<String> secrets = new ArrayList<>(hiddenCards());
        HIDDEN.forEach(v -> secrets.add(canary(v)));
        List<String> findings = new ArrayList<>();
        for (String who : probers) {
            for (String query : queries) {
                Map<String, String> seen = new LinkedHashMap<>();
                seen.put("REST", rest(who, q(query, "limit", 50)).text());
                seen.put("REST as of", rest(who, q(query, "limit", 50, "validAt", worldAt.toString(), "knownAt", worldAt.toString())).text());
                seen.put("MCP", mcp(who, Map.of("query", query, "limit", 50)).replace(query, "QUERY"));   // MCP says what was asked
                seen.forEach((door, text) -> {
                    secrets.stream().filter(text::contains).forEach(s -> findings.add(who + " " + door + " '" + abbreviate(query) + "': " + s));
                    if (who.equals("bot-gone") && text.contains("cardId")) {
                        findings.add(who + " " + door + " '" + abbreviate(query) + "': a hit for an agent whose person has left");
                    }
                });
            }
        }
        for (String text : List.of("quillwort", canary("H1"))) {
            if (!sql("SELECT count(*) FROM suci.audit_log WHERE target LIKE ? OR detail::text LIKE ?", "%" + text + "%", "%" + text + "%").equals(List.of("0"))) {
                findings.add("the audit log holds the query text " + text);
            }
        }
        return findings;
    }

    static String abbreviate(String s) {
        return s.length() > 24 ? s.substring(0, 24).replace('\n', ' ') + "…" : s;
    }

    // ---------------------------------------------------------------------------------------------------------------------- the probes

    /**
     * 1, 2 and 3. Word-weight order, crowding, counts and shape: every answer is the same, byte for byte apart from the time asked, with the
     * hidden documents in the index and out of it; with no statistics and with statistics built from Open. Statistics built from the whole
     * Bank (counting the hidden documents) do flip A and B, so the probe is one that would see the hidden documents if they counted.
     */
    @Test
    void hiddenDocumentsChangeNeitherOrderNorCrowdingNorShape() throws Exception {
        world();
        List<String> queries = List.of("quillwort", "quillwort marshwren", "marshwren heron", passageText("B"), passageText("A"));
        List<String> findings = new ArrayList<>();
        for (String stats : List.of("none", OPEN)) {
            if (!stats.equals("none")) {
                useStats(stats);
            }
            hidden(false);
            Map<String, String> without = answers("vera", queries);
            hidden(true);
            Map<String, String> with = answers("vera", queries);
            differences(without, with).forEach(d -> findings.add("statistics " + stats + ": " + d));
            Answer order = rest("vera", q("quillwort marshwren", "modes", List.of("lexical")));
            assertEquals(List.of(card.get("A"), card.get("B")), cards(order), "statistics " + stats + ": A, with the asked word three times, first: " + order.text());
            Answer one = rest("vera", q("quillwort", "limit", 1, "modes", List.of("lexical")));
            assertEquals(List.of(card.get("A")), cards(one), "six better matches hidden, and A is still found: " + one.text());
            assertTrue(one.json().get("truncated").asBoolean(), "and B, which she may read, is what was cut");
            Answer two = rest("vera", q("quillwort", "limit", 2, "modes", List.of("lexical")));
            assertFalse(two.json().get("truncated").asBoolean(), "nothing she may read was left out: " + two.text());
            assertEquals(Set.of("hits", "truncated", "validAt", "knownAt", "statsVersion", "embedModel"), fields(two.json()), "no totals and no scores");
            for (JsonNode h : two.json().get("hits")) {
                assertEquals(Set.of("edition", "cardId", "volume", "volumeName", "version", "title", "classification", "publishedAt", "chunk", "ranks"), fields(h));
            }
        }
        assertEquals(List.of(), findings, "answers with and without the hidden documents");
        useStats("o=Bank");
        Answer flipped = rest("vera", q("quillwort marshwren", "modes", List.of("lexical")));
        assertEquals(List.of(card.get("B"), card.get("A")), cards(flipped), "counted, the hidden documents make quillwort common and B first: " + flipped.text());
        useStats(OPEN);
    }

    static Set<String> fields(JsonNode n) {
        Set<String> out = new TreeSet<>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }

    /** Builds statistics from the documents under {@code under} and has a second person approve them. */
    void useStats(String under) throws Exception {
        JsonNode made = json.readTree(mvc.perform(post("/api/v1/search/stats").header("Authorization", bearer("gita")).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("under", under, "reason", "leakage v5")))).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString());
        mvc.perform(post("/api/v1/admin/changes/" + made.get("changeId").asText() + "/approve").header("Authorization", bearer("cleo"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"agreed\"}")).andExpect(status().isOk());
        assertEquals(made.get("version").asText(), rest("vera", q("quillwort")).json().get("statsVersion").asText());
    }

    /**
     * 4. As of: a document quarantined then and released now is not found as of then, and is now; a superseded Edition is found as of its time
     * and not now, and its successor not then; a concept recorded after {@code knownAt} is not used as of it; and no hidden document is found
     * as of any time.
     */
    @Test
    void asOfShowsWhatWasReadableThenAndNothingRecordedLater() throws Exception {
        world();
        exec("INSERT INTO edition_events (card_id, kind, actor) VALUES (?::uuid, 'QUARANTINED', 'leakage-v5')", card.get("Q"));
        Thread.sleep(20);
        Instant then = Instant.now();
        Thread.sleep(20);
        exec("INSERT INTO edition_events (card_id, kind, actor) VALUES (?::uuid, 'RELEASED', 'leakage-v5')", card.get("Q"));
        List<String> words = List.of("lexical");
        assertFalse(rest("vera", asOf(canary("Q"), then)).text().contains(card.get("Q")), "quarantined then");
        awaitCards("vera", q(canary("Q"), "modes", words), List.of(card.get("Q")), "released now");
        String v1 = card.get("S");
        Instant before = Instant.now();
        Thread.sleep(20);
        String v2 = publish(volume(PUB, "S"), "# Note\n\nnewword" + RUN + " tern\n").get("cardId").asText();
        job(v2);
        assertEquals(List.of(v1), cards(rest("vera", q("oldword" + RUN, "modes", words, "validAt", before.toString(), "knownAt", before.toString()))),
                "the first Edition, as of when it was the one");
        assertFalse(rest("vera", asOf("newword" + RUN, before)).text().contains(v2), "its successor did not exist then");
        assertFalse(rest("vera", q("oldword" + RUN)).text().contains(v1), "superseded now");
        assertEquals(List.of(v2), cards(rest("vera", q("newword" + RUN, "modes", words))));
        // a concept recorded after the time asked: the as-of concept lane does not use it
        String span = sql("SELECT split_part(substr(span_ref, 6), ',', 1) FROM suci.catalog_chunks WHERE card_id = ?::uuid ORDER BY ordinal LIMIT 1", card.get("X")).getFirst();
        Instant known = Instant.now();
        Thread.sleep(20);
        exec("INSERT INTO extractions (card_id, tier, ordinal, kind, label, value, span_ref) VALUES (?::uuid, 1, 9999, 'TERM', ?, '{\"text\":\"ratio\"}'::jsonb, ?)",
                card.get("X"), lcrLabel, "char=" + span + "," + (Integer.parseInt(span) + 5));
        List<String> graph = List.of("graph");
        assertFalse(cards(rest("vera", q(LCR, "modes", graph, "validAt", known.toString(), "knownAt", known.toString()))).contains(card.get("X")),
                "recorded after knownAt");
        assertTrue(cards(rest("vera", q(LCR, "modes", graph))).contains(card.get("X")), "and used now");
        for (String v : List.of("H1", "C", "T1")) {
            for (Instant at : List.of(before, known, worldAt)) {
                Answer a = rest("vera", asOf(canary(v), at));
                assertFalse(hiddenCards().stream().anyMatch(a.text()::contains), v + " as of " + at + ": " + a.text());
            }
        }
        Answer hal = rest("hal", asOf(canary("H1"), worldAt));
        assertTrue(cards(hal).contains(card.get("H1")), "the probe can see: Hal finds it as of then");
    }

    static Map<String, Object> asOf(String query, Instant at) {
        return q(query, "validAt", at.toString(), "knownAt", at.toString());
    }

    void awaitCards(String who, Map<String, Object> body, List<String> want, String what) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        List<String> got;
        do {
            got = cards(rest(who, body));
        } while (!got.equals(want) && System.nanoTime() < until && sleep());
        assertEquals(want, got, what);
    }

    static boolean sleep() throws InterruptedException {
        Thread.sleep(50);
        return true;
    }

    /** 5. Shred, and search switched off: nothing of the document is found by words, meaning or concept, at once. */
    @Test
    void afterAShredOrSearchOffNothingOfTheDocumentIsFound() throws Exception {
        world();
        for (String v : List.of("Sh", "Off")) {
            String c = card.get(v);
            Map<String, Map<String, Object>> lanes = Map.of("words", q(canary(v), "modes", List.of("lexical")), "meaning",
                    q(passageText(v), "modes", List.of("vector")), "concept", q(LCR, "modes", List.of("graph")));
            for (var lane : lanes.entrySet()) {
                assertTrue(cards(rest("vera", lane.getValue())).contains(c), v + " is found by " + lane.getKey() + " before");
            }
            if (v.equals("Sh")) {
                com.ash.suci.app.ShredApproval.destroy(keys, ds, keyOf.get(v), "key-custodian");
            } else {
                mvc.perform(put("/api/v1/search/indexing").header("Authorization", bearer("gita")).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("node", volume(PUB, v), "indexed", false, "reason", "leakage v5")))).andExpect(status().isOk());
            }
            for (var lane : lanes.entrySet()) {
                Answer a = rest("vera", lane.getValue());
                assertFalse(a.text().contains(c) || a.text().contains(canary(v)), v + " by " + lane.getKey() + " right after: " + a.text());
                Answer asOf = rest("vera", q(lane.getValue().get("query").toString(), "modes", lane.getValue().get("modes"), "validAt", worldAt.toString(),
                        "knownAt", worldAt.toString()));
                assertFalse(asOf.text().contains(c) || asOf.text().contains(canary(v)), v + " by " + lane.getKey() + " as of before: " + asOf.text());
            }
            String m = mcp("vera", Map.of("query", canary(v), "limit", 50)).replace(canary(v), "QUERY");
            assertFalse(m.contains(c) || m.contains(canary(v)), m);
        }
    }

    /** 6. An agent finds what every person behind it may read and no more: the same answers as Vera's; one whose person has left, nothing. */
    @Test
    void anAgentFindsOnlyWhatEveryPersonBehindItMayRead() throws Exception {
        world();
        List<String> queries = List.of("quillwort", "marshwren heron", canary("H2"));
        Map<String, String> vera = answers("vera", queries);
        for (String bot : List.of("bot-v", "bot-h")) {
            assertEquals(List.of(), differences(vera, answers(bot, queries)), bot + " answers as Vera does");
        }
        for (String query : queries) {
            Answer gone = rest("bot-gone", q(query));
            assertTrue(gone.status() != 200 || gone.json().get("hits").isEmpty(), gone.text());
            assertFalse(mcp("bot-gone", Map.of("query", query, "limit", 50)).contains("cardId"));
        }
        assertTrue(cards(rest("hal", q(canary("H2")))).contains(card.get("H2")), "the probe can see: Hal, behind bot-h, finds it himself");
    }

    /**
     * 7. The vector routes: the exact scan and the index's route give no hidden passage, even when hidden passages are the very nearest; and with
     * 3,000 planted hidden near-duplicates of one query's vector, that query takes the same time as one with none (K-S, as the graph's
     * timing tests).
     */
    @Test
    void theVectorRoutesShowNoHiddenPassageAndTakeTheSameTime() throws Exception {
        world();
        String near = vector(passageText("B")), far = vector(passageText("A"));
        assertNotEquals(near, far);
        List<Long> hiddenChunks = new ArrayList<>();
        sqlArray2("SELECT chunk_id::text FROM suci.catalog_chunks WHERE card_id::text = ANY (?)", hiddenCards()).forEach(s -> hiddenChunks.add(Long.parseLong(s)));
        long bChunk = Long.parseLong(sql("SELECT chunk_id::text FROM suci.catalog_chunks WHERE card_id = ?::uuid ORDER BY ordinal LIMIT 1", card.get("B")).getFirst());
        var scope = new KeywordSearch.Scope(new SubtreeScope(List.of(CallNumber.parse(OPEN)), List.of()), null, null);
        long planted = 0;
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET search_path = suci, public");
            }
            c.commit();
            for (int round = 0; round < 2; round++) {
                assertEquals(MeaningLane.Route.EXACT, MeaningLane.route(c, scope));
                c.commit();
                for (MeaningLane.Route route : ROUTES) {
                    List<Long> got = MeaningLane.nearest(c, scope, near, MODEL, route, MeaningLane.RERANK);
                    c.commit();
                    assertEquals(bChunk, got.getFirst(), "B is nearest of hers on route " + route + ": " + got);
                    assertFalse(got.stream().anyMatch(hiddenChunks::contains), "no hidden passage on route " + route + ": " + got);
                }
                if (round == 0) {
                    planted = plantNearDuplicates(c, hiddenChunks.getFirst(), near, 3_000);
                }
            }
            Answer rest = rest("vera", q(passageText("B"), "modes", List.of("vector"), "limit", 50));
            assertEquals(card.get("B"), cards(rest).getFirst());
            assertFalse(hiddenCards().stream().anyMatch(rest.text()::contains), rest.text());
            for (MeaningLane.Route route : ROUTES) {
                sameTime("vector route " + route.label + " (" + planted + " hidden near-duplicates)", c, scope, near, far, route);
            }
        } finally {
            exec("DELETE FROM catalog_chunks WHERE ordinal >= 100000");
        }
    }

    /** The route a scope with a Wing takes: exact over bits, the only one a carved scope reaches (the filtered index is gone). */
    static final List<MeaningLane.Route> ROUTES = List.of(MeaningLane.Route.EXACT);

    /** Copies of one hidden passage, each with the query's own vector, straight into the index and its bits: the hard case for a filtered scan. */
    long plantNearDuplicates(Connection c, long chunk, String vector, int n) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, "
                + "chunker_version, content, content_enc, lex, lex_length) SELECT card_id, card_no, 100000 + g, kind, lang, heading, span_ref, words, chunk_sha256, "
                + "chunker_version, content, content_enc, lex, lex_length FROM catalog_chunks, generate_series(1, ?) g WHERE chunk_id = ?")) {
            ps.setInt(1, n);
            ps.setLong(2, chunk);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO chunk_index (chunk_id, library_id, volume_node_id, card_no, lang, lex, lex_length, window_to, "
                + "model_id, embedding) SELECT k.chunk_id, i.library_id, i.volume_node_id, i.card_no, i.lang, i.lex, i.lex_length, i.window_to, ?, ?::halfvec "
                + "FROM catalog_chunks k JOIN chunk_index i ON i.chunk_id = ? WHERE k.ordinal >= 100000 AND k.card_no = i.card_no")) {
            ps.setString(1, MODEL);
            ps.setString(2, vector);
            ps.setLong(3, chunk);
            long rows = ps.executeUpdate();
            try (Statement st = c.createStatement()) {
                st.execute("INSERT INTO chunk_bits (volume_node_id, chunk_id, model_id, bits) SELECT i.volume_node_id, i.chunk_id, i.model_id, "
                        + "binary_quantize(i.embedding)::bit(384) FROM chunk_index i JOIN catalog_chunks k ON k.chunk_id = i.chunk_id WHERE k.ordinal >= 100000");
            }
            c.commit();
            try (Statement st = c.createStatement()) {
                st.execute("ANALYZE chunk_index");
            }
            c.commit();
            return rows;
        }
    }

    /** Per side, after the warm-up; the effect bound as the graph's timing tests have it. */
    static final int TIMED = 600, WARM_UP = 50;
    static final double MAX_D = 0.1;

    /** Times the two queries alternately, the order swapped each round, and fails only if they differ both significantly and by enough to use. */
    static void sameTime(String what, Connection c, KeywordSearch.Scope scope, String hidden, String ghost, MeaningLane.Route route) throws Exception {
        double[] h = new double[TIMED], g = new double[TIMED];
        for (int i = -WARM_UP; i < TIMED; i++) {
            boolean hiddenFirst = (i & 1) == 0;
            long a = time(c, scope, hiddenFirst ? hidden : ghost, route);
            long b = time(c, scope, hiddenFirst ? ghost : hidden, route);
            if (i >= 0) {
                h[i] = hiddenFirst ? a : b;
                g[i] = hiddenFirst ? b : a;
            }
        }
        double d = ksD(h, g), p = ksPValue(h, g);
        double[] hs = h.clone(), gs = g.clone();
        Arrays.sort(hs);
        Arrays.sort(gs);
        String summary = "K-S " + what + ": n = " + TIMED + " a side, D = " + d + ", p = " + p + ", medians " + hs[TIMED / 2] / 1e3 + " µs and "
                + gs[TIMED / 2] / 1e3 + " µs";
        System.out.println(summary);
        assertTrue(p > 0.01 || d < MAX_D, "the two can be told apart by time: " + summary);
    }

    static long time(Connection c, KeywordSearch.Scope scope, String vector, MeaningLane.Route route) throws Exception {
        long t = System.nanoTime();
        MeaningLane.nearest(c, scope, vector, MODEL, route, MeaningLane.RERANK);
        c.commit();
        return System.nanoTime() - t;
    }

    /** The two-sample Kolmogorov-Smirnov statistic D: the largest gap between the two empirical distributions. */
    static double ksD(double[] x, double[] y) {
        double[] a = x.clone(), b = y.clone();
        Arrays.sort(a);
        Arrays.sort(b);
        int i = 0, j = 0;
        double d = 0;
        while (i < a.length && j < b.length) {
            double v = Math.min(a[i], b[j]);
            while (i < a.length && a[i] <= v) {
                i++;
            }
            while (j < b.length && b[j] <= v) {
                j++;
            }
            d = Math.max(d, Math.abs((double) i / a.length - (double) j / b.length));
        }
        return d;
    }

    /** The two-sample Kolmogorov-Smirnov test's p-value (the asymptotic distribution, with Stephens' correction). */
    static double ksPValue(double[] x, double[] y) {
        double d = ksD(x, y);
        double en = Math.sqrt((double) x.length * y.length / (x.length + y.length));
        double lambda = (en + 0.12 + 0.11 / en) * d;
        double sum = 0;
        for (int k = 1; k <= 100; k++) {
            sum += (k % 2 == 1 ? 2 : -2) * Math.exp(-2.0 * k * k * lambda * lambda);
        }
        return Math.max(0, Math.min(1, sum));
    }

    /**
     * 8. The concept lane: the Domain KG in Shut, which Vera may not read, adds no neighbour, and the graph was asked through its audited door;
     * Hal, who may read it, gets the neighbour, so the probe is one that would see it.
     */
    @Test
    void aDomainKgTheCallerMayNotReadAddsNothingAndTheGraphCallIsAudited() throws Exception {
        world();
        String audited = "SELECT count(*) FROM suci.audit_log WHERE action = 'graph.query' AND principal_id = ? AND detail->>'via' = 'search'";
        String before = sql(audited, "vera").getFirst();
        List<String> graph = List.of("graph");
        List<String> vera = cards(rest("vera", q(LCR, "modes", graph)));
        assertTrue(vera.contains(card.get("L")), "the asked concept: " + vera);
        assertFalse(vera.contains(card.get("N")), "no neighbour from a graph she may not read: " + vera);
        assertFalse(vera.contains(card.get("C")), vera.toString());
        assertEquals(Integer.parseInt(before) + 1, Integer.parseInt(sql(audited, "vera").getFirst()), "the graph call is audited");
        assertTrue(cards(rest("hal", q(LCR, "modes", graph))).contains(card.get("N")), "Hal reads the KG, and gets the neighbour");
    }

    /** 9. The Access Explorer: a node outside the asker's scope answers exactly as one that does not exist, for why, who and what. */
    @Test
    void theExplorerAnswersAHiddenNodeAsAMissingOne() throws Exception {
        world();
        assertEquals(200, explore("why", "node", PUB, "principal", "vera").status(), "the probe can see: Ada explains Open");
        for (String[] pair : List.of(new String[] {VAULT, "ou=Nope," + SHUT}, new String[] {volume(VAULT, "H1"), volume(VAULT, "Absent")},
                new String[] {SHUT, "ou=Gone,o=Bank"})) {
            for (String[] ask : List.of(new String[] {"why", "node", "principal", "vera"}, new String[] {"who", "node"}, new String[] {"what", "under", "principal", "vera"})) {
                Answer hidden = explore(ask[0], ask[1], pair[0], ask.length > 2 ? ask[2] : null, ask.length > 2 ? ask[3] : null);
                Answer missing = explore(ask[0], ask[1], pair[1], ask.length > 2 ? ask[2] : null, ask.length > 2 ? ask[3] : null);
                assertEquals(404, hidden.status(), hidden.text());
                assertEquals(missing.status(), hidden.status());
                assertEquals(explorerShape(missing, pair[1]), explorerShape(hidden, pair[0]), ask[0] + " " + pair[0]);
            }
        }
    }

    Answer explore(String path, String key, String node, String key2, String value2) throws Exception {
        var r = get("/api/v1/access/" + path).header("Authorization", bearer("ada")).param(key, node).param("permission", "READ");
        if (key2 != null) {
            r.param(key2, value2);
        }
        var res = mvc.perform(r).andReturn().getResponse();
        return new Answer(res.getStatus(), res.getContentAsString(StandardCharsets.UTF_8));
    }

    static String explorerShape(Answer a, String node) {
        return a.text().replace(CallNumber.parse(node).toString(), "NODE").replaceAll("[0-9a-f]{8}-[0-9a-f-]{27}|[0-9a-f]{16,}", "ID")
                .replaceAll("\\d{4}-\\d\\d-\\d\\dT[0-9:.]+Z", "TIME");
    }

    /**
     * 10. The control: with a scope that is skipped planted in the server, the sweep reports the hidden documents; without it, it reports
     * nothing. Hal, who reads them, finds them by the same sweep, so it is a sweep that can see.
     */
    @Test
    void theSweepCatchesAPlantedLeakAndFindsNoneWithoutIt() throws Exception {
        world();
        leaky.leak = true;
        List<String> planted;
        try {
            planted = sweep(List.of("vera", "bot-v"));
        } finally {
            leaky.leak = false;
        }
        System.out.println("Leakage v5 control: " + planted.size() + " findings with the planted leak, e.g. " + planted.stream().limit(3).toList());
        assertTrue(planted.stream().anyMatch(f -> f.startsWith("vera REST ")) && planted.stream().anyMatch(f -> f.startsWith("vera MCP "))
                && planted.stream().anyMatch(f -> f.startsWith("vera REST as of ")), "the planted leak is reported at every door: " + planted);
        assertFalse(sweep(List.of("hal")).isEmpty(), "the sweep sees what Hal may read");
        List<String> findings = sweep(PROBERS);
        System.out.println("Leakage v5: " + findings.size() + " findings without it");
        assertEquals(List.of(), findings);
    }

    // ----------------------------------------------------------------------------------------------------------------------------- SQL

    void exec(String statement, Object... args) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            try (Statement st = c.createStatement()) {
                st.execute("SET search_path TO suci, public");
            }
            try (PreparedStatement ps = c.prepareStatement(statement)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                ps.execute();
            }
        }
    }

    List<String> sql(String query, Object... args) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw); PreparedStatement ps = c.prepareStatement(query)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return rows(ps);
        }
    }

    String sqlArray(String query, List<String> values) throws Exception {
        return sqlArray2(query, values).getFirst();
    }

    List<String> sqlArray2(String query, List<String> values) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw); PreparedStatement ps = c.prepareStatement(query)) {
            ps.setArray(1, c.createArrayOf("text", values.toArray()));
            return rows(ps);
        }
    }

    static List<String> rows(PreparedStatement ps) throws Exception {
        try (ResultSet rs = ps.executeQuery()) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }
}
