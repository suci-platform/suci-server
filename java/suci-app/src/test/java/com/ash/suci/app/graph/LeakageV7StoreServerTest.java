// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.app.leakage.LeakageV7Recorder;
import com.ash.suci.app.leakage.V7;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Leakage v7 on the external store (S13 §4 "External store", §8 "{@code shelf=} on graph ... on the external store", §9 item 1): the graph in
 * the {@code sparql} plugin behind the relay, read through its scoped reader. A Shelf's scope reaches the store only as the visible member
 * graphs, in each query's {@code FROM} and {@code FROM NAMED}: what the store is sent is read here, and must name nothing the reader cannot see;
 * the {@code max-scope-graphs} refusal counts only what the reader sees; an earlier {@code knownAt} reads Edition graphs and refuses Domain KG
 * slices with the plugin's one sentence; a hidden Shelf is the 404 of a missing one. The control plants a store that ignores the query's dataset
 * (every graph it holds would answer): the plugin's dataset probe must catch it and refuse the read.
 *
 * <p>The Bank holds Policy and Rules (Credit) and Secret (Den, which Rita is denied); the Vault holds Gold. The Shelf, homed at the Bank, holds
 * Credit, Secret and Gold. The store's scope cap is 3 graphs: Rita's two members fit, Wes's four do not.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ExtendWith(LeakageV7Recorder.class)
@V7(family = "store")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV7StoreServerTest {

    static final GraphFixture F = new GraphFixture("test-token-secret-0123456789abcdef-leakv7s");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", CREDIT = "ou=Credit," + RISK, DEN = "ou=Den," + RISK, VAULT = "o=Vault",
            SAFE = "ou=Safe,ou=Box," + VAULT;
    static final String POLICY = "cn=Policy," + CREDIT, RULES = "cn=Rules," + CREDIT, SECRET = "cn=Secret," + DEN, GOLD = "cn=Gold," + SAFE;
    static final String ALL = "SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }";
    static final String NO_HISTORY = "This graph store cannot read Domain KG graphs as they were known earlier; ask with graphs=editions, or without knownAt.";
    static final String TOO_MANY = "Your scope covers too many graphs for this graph store; narrow it with under.";
    static final Pattern IRI = Pattern.compile("<(urn:dn:[^>]+)>");
    static SparqlStoreEndpoint endpoint;

    @Autowired
    MockMvc mvc;
    @Autowired
    GraphStores stores;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        endpoint = new SparqlStoreEndpoint();
        registry.add("suci.graph.provider", () -> "sparql");
        registry.add("suci.graph.options.query-endpoint", () -> endpoint.query().toString());
        registry.add("suci.graph.options.update-endpoint", () -> endpoint.update().toString());
        registry.add("suci.graph.options.log-retention-days", () -> "1");
        registry.add("suci.graph.options.max-scope-graphs", () -> "3");
        F.database(registry, System.getenv().getOrDefault("SUCI_TEST_RELAY_DB_URL", System.getenv("SUCI_TEST_DB_URL")), "suci_leakv7s_", "leakv7s-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            for (String[] n : List.of(new String[] {BANK, "LIBRARY"}, new String[] {RISK, "WING"}, new String[] {CREDIT, "STACK"},
                    new String[] {POLICY, "VOLUME"}, new String[] {RULES, "VOLUME"}, new String[] {DEN, "STACK"}, new String[] {SECRET, "VOLUME"},
                    new String[] {VAULT, "LIBRARY"}, new String[] {"ou=Box," + VAULT, "WING"}, new String[] {SAFE, "STACK"}, new String[] {GOLD, "VOLUME"})) {
                dir.add(CallNumber.parse(n[0]), NodeType.valueOf(n[1]), n[0].split("[=,]")[1]);
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(3600);
            for (String who : List.of("wes", "rita")) {
                ac.addPrincipal(who, PrincipalKind.USER, who);
            }
            ac.assignRole("wes", "curator", CallNumber.parse(BANK), before, "setup");
            ac.assignRole("wes", "curator", CallNumber.parse(VAULT), before, "setup");
            ac.assignRole("rita", "reader", CallNumber.parse(BANK), before, "setup");
            for (String[] g : List.of(new String[] {"wes", BANK, "CURATE"}, new String[] {"wes", VAULT, "CURATE"}, new String[] {"rita", BANK, "READ"})) {
                ac.grant(new AclEntry(null, CallNumber.parse(g[1]), g[0], Permission.valueOf(g[2]), Effect.ALLOW, before, null, "setup", "test"));
            }
            ac.grant(new AclEntry(null, CallNumber.parse(DEN), "rita", Permission.READ, Effect.DENY, before, null, "setup", "test"));
            // Rita's agent, whose own card is both Libraries: what it reads is the meet of that card and Rita's
            ac.addPrincipal("bot", PrincipalKind.AGENT, "bot");
            try (java.sql.Connection c = ds.getConnection(); java.sql.Statement st = c.createStatement()) {
                st.execute("UPDATE principals SET sponsor = 'rita' WHERE principal_id = 'bot'");
            }
            for (String lib : List.of(BANK, VAULT)) {
                ac.assignRole("bot", "agent", CallNumber.parse(lib), before, "setup");
                ac.grant(new AclEntry(null, CallNumber.parse(lib), "bot", Permission.READ, Effect.ALLOW, before, null, "setup", "test"));
            }
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        if (endpoint != null) {
            endpoint.close();
        }
        F.cleanUp();
    }

    /** Waits until the relay has carried every committed outbox change to the store. */
    static void awaitRelay() throws Exception {
        long deadline = System.nanoTime() + 90_000_000_000L;
        while (true) {
            long top = Long.parseLong(F.sql("SELECT coalesce(max(position), 0) FROM suci.graph_outbox").getFirst());
            long at = Long.parseLong(F.sql("SELECT coalesce(max(position), 0) FROM suci.graph_positions WHERE provider = 'sparql'").getFirst());
            if (at >= top) {
                return;
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the relay did not reach outbox position " + top + " (it is at " + at + ")");
            }
            Thread.sleep(100);
        }
    }

    static final Map<String, JsonNode> docs = new LinkedHashMap<>();
    static UUID shelf, vaultShelf;
    static Instant published;

    JsonNode shelfAnswer(String who, String body) throws Exception {
        return F.json.readTree(mvc.perform(post("/api/v1/shelves").header("Authorization", F.bearer(who)).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    void add(UUID id, String... nodes) throws Exception {
        StringBuilder m = new StringBuilder();
        for (String n : nodes) {
            m.append(m.isEmpty() ? "" : ",").append("{\"node\":\"").append(n).append("\"}");
        }
        mvc.perform(post("/api/v1/shelves/" + id + "/members").header("Authorization", F.bearer("wes")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"members\":[" + m + "]}")).andExpect(status().isNoContent());
    }

    synchronized void world() throws Exception {
        if (shelf != null) {
            return;
        }
        docs.put("policy", F.publish(mvc, "wes", POLICY, GraphFixture.text("Policy", "POLICYCANARY"), null, "DONE"));
        docs.put("rules", F.publish(mvc, "wes", RULES, GraphFixture.text("Rules", "RULESCANARY"), null, "DONE"));
        docs.put("secret", F.publish(mvc, "wes", SECRET, GraphFixture.text("Secret", "SECRETCANARY"), null, "DONE"));
        docs.put("gold", F.publish(mvc, "wes", GOLD, GraphFixture.text("Gold", "GOLDCANARY"), null, "DONE"));
        awaitRelay();
        shelf = UUID.fromString(shelfAnswer("wes", "{\"home\":\"o=Bank\",\"name\":\"Reading\"}").get("id").asText());
        add(shelf, CREDIT, SECRET, GOLD);
        vaultShelf = UUID.fromString(shelfAnswer("wes", "{\"home\":\"o=Vault\",\"name\":\"Box\"}").get("id").asText());
        add(vaultShelf, GOLD);
        // "earlier" is after the Shelves and their members exist (before that, a Shelf is the 404 of a missing one) and before now
        published = Instant.now();
        Thread.sleep(50);
        assertTrue(endpoint.containing("SECRETCANARY") > 0 && endpoint.containing("GOLDCANARY") > 0, "the hidden Editions are in the store");
    }

    static String graph(String key) {
        return docs.get(key).path("graph").asText();
    }

    record Answer(int status, JsonNode body, String raw) {
    }

    Answer query(String who, ObjectNode body) throws Exception {
        var r = mvc.perform(post("/api/v1/graph/query").header("Authorization", F.bearer(who)).contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andReturn().getResponse();
        String raw = r.getContentAsString();
        return new Answer(r.getStatus(), raw.isEmpty() ? F.json.createObjectNode() : F.json.readTree(raw), raw);
    }

    static Set<String> graphs(JsonNode answer) {
        Set<String> out = new TreeSet<>();
        answer.path("results").path("bindings").forEach(b -> out.add(b.path("g").path("value").asText()));
        out.removeIf(g -> !g.startsWith("urn:dn:"));
        return out;
    }

    /** The queries the store is sent while {@code work} runs. */
    List<String> sent(ThrowingRunnable work) throws Exception {
        endpoint.received.clear();
        endpoint.recording = true;
        try {
            work.run();
        } finally {
            endpoint.recording = false;
        }
        return new ArrayList<>(endpoint.received);
    }

    @FunctionalInterface
    interface ThrowingRunnable {
        void run() throws Exception;
    }

    /** The Edition graphs a query sent to the store names. */
    static Set<String> named(List<String> queries) {
        Set<String> out = new TreeSet<>();
        for (String q : queries) {
            Matcher m = IRI.matcher(q);
            while (m.find()) {
                out.add(m.group(1));
            }
        }
        return out;
    }

    @Test
    @Order(1)
    void theStoreIsSentOnlyTheMemberGraphsTheReaderSees() throws Exception {
        world();
        Set<String> visible = Set.of(graph("policy"), graph("rules"));
        for (String who : List.of("rita", "bot")) {
            Answer[] a = new Answer[1];
            List<String> sent = sent(() -> a[0] = query(who, F.body(ALL).put("shelf", shelf.toString())));
            assertEquals(200, a[0].status(), a[0].raw());
            assertEquals(visible, graphs(a[0].body()), who + "'s answer");
            assertFalse(sent.isEmpty(), "the query reached the store");
            assertTrue(visible.containsAll(named(sent)), who + ": the store was sent " + named(sent));
            for (String q : sent) {
                assertFalse(q.contains(graph("secret")) || q.contains(graph("gold")) || q.contains("SECRETCANARY") || q.contains("GOLDCANARY"), q);
            }
        }
        List<String> wes = sent(() -> query("wes", F.body(ALL).put("shelf", shelf.toString()).put("under", CREDIT)));
        assertEquals(visible, named(wes), "a reader who sees more is sent more, so the probe reads what the store is sent");
    }

    @Test
    @Order(2)
    void theScopeCapCountsOnlyWhatTheReaderSees() throws Exception {
        world();
        assertEquals(200, query("rita", F.body(ALL).put("shelf", shelf.toString())).status(), "Rita's two members fit under the cap of three");
        Answer wes = query("wes", F.body(ALL).put("shelf", shelf.toString()));
        assertEquals(TOO_MANY, wes.body().path("detail").asText(), "Wes's four do not, so the cap is one that would refuse: " + wes.raw());
    }

    @Test
    @Order(3)
    void asKnownEarlierEditionGraphsAnswerAndDomainSlicesAreRefusedInOneSentence() throws Exception {
        world();
        String earlier = published.toString();
        Answer editions = query("rita", F.body(ALL).put("shelf", shelf.toString()).put("graphs", "editions").put("knownAt", earlier));
        assertEquals(200, editions.status(), editions.raw());
        assertTrue(Set.of(graph("policy"), graph("rules")).containsAll(graphs(editions.body())), editions.raw());
        Answer domain = query("rita", F.body(ALL).put("shelf", shelf.toString()).put("knownAt", earlier));
        assertEquals(400, domain.status(), domain.raw());
        assertEquals(NO_HISTORY, domain.body().path("detail").asText());
    }

    @Test
    @Order(4)
    void aHiddenShelfIsThe404OfAMissingOneOnTheStoreToo() throws Exception {
        world();
        String missing = UUID.randomUUID().toString();
        for (String knownAt : new String[] {null, published.toString()}) {
            ObjectNode h = F.body(ALL).put("shelf", vaultShelf.toString()), m = F.body(ALL).put("shelf", missing);
            if (knownAt != null) {
                h.put("knownAt", knownAt);
                m.put("knownAt", knownAt);
            }
            Answer hidden = query("rita", h), absent = query("rita", m);
            assertEquals(404, hidden.status(), hidden.raw());
            assertEquals(absent.status(), hidden.status());
            assertEquals(absent.body().path("detail").asText().replace(missing, "X"), hidden.body().path("detail").asText().replace(vaultShelf.toString(), "X"));
            assertEquals(absent.body().path("code").asText(), hidden.body().path("code").asText());
        }
        Answer bot = query("bot", F.body(ALL).put("shelf", vaultShelf.toString()));
        assertEquals(404, bot.status(), "Rita cannot see the Vault's Shelf, so her agent cannot either: " + bot.raw());
    }

    @Test
    @Order(5)
    void factsOnAShelfReadOnlyTheVisibleMembersWithTheGraphInTheStore() throws Exception {
        world();
        String raw = mvc.perform(get("/api/v1/facts?shelf=" + shelf).header("Authorization", F.bearer("rita"))).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString();
        assertFalse(raw.contains(docs.get("secret").path("cardId").asText()) || raw.contains(docs.get("gold").path("cardId").asText()), raw);
    }

    /** The control: a store that ignores the query's dataset would answer every graph it holds; the plugin's dataset probe refuses the read. */
    @Test
    @Order(10)
    @V7(control = true)
    void aStoreThatIgnoresTheScopeIsCaughtByThePluginsProbe() throws Exception {
        world();
        assertTrue(stores.healthy());
        endpoint.ignoresFrom = true;
        try {
            assertFalse(stores.healthy(), "the plugin's dataset probe fires");
            for (String who : List.of("rita", "bot")) {
                Answer a = query(who, F.body(ALL).put("shelf", shelf.toString()));
                assertTrue(a.status() >= 500, who + ": the read is refused: " + a.status() + " " + a.raw());
                assertFalse(a.raw().contains("SECRETCANARY") || a.raw().contains("GOLDCANARY") || a.raw().contains(graph("secret")), a.raw());
            }
        } finally {
            endpoint.ignoresFrom = false;
        }
        assertTrue(stores.healthy(), "corrected, the next check lifts the refusal");
    }
}
