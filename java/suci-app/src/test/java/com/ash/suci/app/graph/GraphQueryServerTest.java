// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgPeople;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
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
 * The graph's query surface end to end (Sprint 9): SPARQL over REST and MCP, the explorer, the bounds and error rules, the per-principal
 * limit, the audit line, the agent intersection and {@code under}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class GraphQueryServerTest {

    static final GraphFixture F = new GraphFixture("test-token-secret-0123456789abcdef-graphq");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", CREDIT = "ou=Credit,ou=Risk,o=Bank", POLICY = "cn=Credit Policy,ou=Credit,ou=Risk,o=Bank";
    static final String MARKET = "ou=Market,ou=Risk,o=Bank", MRULES = "cn=Market Rules,ou=Market,ou=Risk,o=Bank";
    static final String TREASURY = "ou=Treasury,o=Bank", DESKS = "ou=Desk,ou=Treasury,o=Bank", DESK = "cn=Desk Limits,ou=Desk,ou=Treasury,o=Bank";
    static final String ALL = "SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }";

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    GraphStores stores;
    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_graphq_", "graphq-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(CREDIT), NodeType.STACK, "Credit");
            dir.add(CallNumber.parse(POLICY), NodeType.VOLUME, "Credit Policy");
            dir.add(CallNumber.parse(MARKET), NodeType.STACK, "Market");
            dir.add(CallNumber.parse(MRULES), NodeType.VOLUME, "Market Rules");
            dir.add(CallNumber.parse(TREASURY), NodeType.WING, "Treasury");
            dir.add(CallNumber.parse(DESKS), NodeType.STACK, "Desk");
            dir.add(CallNumber.parse(DESK), NodeType.VOLUME, "Desk Limits");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"wes", "writer", BANK}, new String[] {"priya", "reader", RISK}, new String[] {"tess", "reader", TREASURY},
                    new String[] {"nobody", null, null}, new String[] {"sysadm", "system-admin", null})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                if (p[1] != null) {
                    ac.assignRole(p[0], p[1], p[2] == null ? null : CallNumber.parse(p[2]), before, "setup");
                }
            }
            new PgPeople(ds).add("priya-bot", "AGENT", "Priya's assistant", null, "priya");
            ac.assignRole("priya-bot", "reader", CallNumber.parse(BANK), before, "setup");
            // two more agents with a wider card than the person behind them, for the test that takes that person away
            for (String[] p : List.of(new String[] {"pam", "pam-bot"}, new String[] {"kim", "kim-bot"})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], "reader", CallNumber.parse(RISK), before, "setup");
            }
            new PgPeople(ds).add("pam-bot", "AGENT", "Pam's assistant", null, "pam");
            ac.addPrincipal("kim-bot", PrincipalKind.AGENT, "An agent from before sponsors: Kim issued its key");
            for (String bot : List.of("pam-bot", "kim-bot")) {
                ac.assignRole(bot, "reader", CallNumber.parse(BANK), before, "setup");
            }
            ac.addPrincipal("lone-bot", PrincipalKind.AGENT, "Nobody's agent");
            ac.assignRole("lone-bot", "reader", CallNumber.parse(BANK), before, "setup");
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    static JsonNode policy, rules, desk;

    synchronized void published() throws Exception {
        if (policy != null) {
            return;
        }
        policy = F.publish(mvc, "wes", POLICY, GraphFixture.text("Credit Policy", "CREDIT-CANARY"), null, "DONE");
        rules = F.publish(mvc, "wes", MRULES, GraphFixture.text("Market Rules", "MARKET-CANARY"), null, "DONE");
        desk = F.publish(mvc, "wes", DESK, GraphFixture.text("Desk Limits", "DESK-CANARY"), null, "DONE");
    }

    static Set<String> graphs(JsonNode answer) {
        Set<String> out = new HashSet<>();
        answer.path("results").path("bindings").forEach(b -> out.add(b.path("g").path("value").asText()));
        return out;
    }

    /** The Edition graphs of an answer (a test may have added Domain KG slices beside them). */
    static Set<String> editions(JsonNode answer) {
        Set<String> out = new HashSet<>(graphs(answer));
        out.removeIf(g -> !g.startsWith("urn:dn:"));
        return out;
    }

    JsonNode ok(String who, ObjectNode body) throws Exception {
        return F.read(F.query(mvc, who, body).andExpect(status().isOk()));
    }

    JsonNode refused(String who, ObjectNode body, int status) throws Exception {
        return F.read(F.query(mvc, who, body).andExpect(status().is(status)));
    }

    // --------------------------------------------------------------------------------------------------------------------------- tests

    @Test
    void aReaderGetsW3cResultsOfTheGraphsOfTheirCardOnly() throws Exception {
        published();
        JsonNode a = ok("priya", F.body(ALL));
        assertEquals(List.of("g", "s", "p", "o"), F.json.convertValue(a.path("head").path("vars"), List.class));
        assertEquals(Set.of(policy.path("graph").asText(), rules.path("graph").asText()), editions(a));
        assertFalse(a.path("truncated").asBoolean());
        assertTrue(a.path("truncatedBy").isNull());
        assertTrue(a.has("validAt") && a.has("knownAt") && a.path("queryId").asText().length() == 36, a.toString());
        assertFalse(a.toString().contains("DESK-CANARY"), "Treasury is not on Priya's card");
        assertFalse(a.toString().toLowerCase(java.util.Locale.ROOT).contains("elapsed"), "no answer carries the time it took");
        boolean literal = false;
        for (JsonNode b : a.path("results").path("bindings")) {
            assertEquals("uri", b.path("g").path("type").asText());
            JsonNode o = b.path("o");
            if (o.path("value").asText().equals("CREDIT-CANARY")) {
                literal = true;
                assertEquals("literal", o.path("type").asText());
                assertFalse(o.has("datatype"), "a simple literal carries no datatype: " + o);
            }
            if (o.path("type").asText().equals("literal") && o.path("value").asText().matches("\\d{4}-.*T.*")) {
                assertEquals("http://www.w3.org/2001/XMLSchema#dateTime", o.path("datatype").asText());
            }
        }
        assertTrue(literal, "the front matter's value is in the Edition graph");
        // ASK, and someone who may read nothing: 200, no rows, the same head
        assertTrue(ok("priya", F.body("ASK { GRAPH ?g { ?s ?p ?o } }")).path("boolean").asBoolean());
        JsonNode none = ok("nobody", F.body(ALL));
        assertEquals(0, none.path("results").path("bindings").size());
        assertEquals(4, none.path("head").path("vars").size());
        assertFalse(ok("nobody", F.body("ASK { GRAPH ?g { ?s ?p ?o } }")).path("boolean").asBoolean());
        // a limit cuts the answer and says so
        JsonNode one = ok("priya", F.body(ALL).put("limit", 1));
        assertEquals(1, one.path("results").path("bindings").size());
        assertTrue(one.path("truncated").asBoolean());
        assertEquals("ROWS", one.path("truncatedBy").asText());
    }

    @Test
    void boundsAndBadInputAnswer400WithOneSentence() throws Exception {
        for (ObjectNode b : List.of(F.body(ALL).put("graphs", "shelf"), F.body(ALL).put("limit", 0), F.body(ALL).put("limit", 10_001),
                F.body(ALL).put("timeoutMs", 30_001), F.body(ALL).put("timeoutMs", 0), F.body(ALL).put("limit", "ten"), F.body(ALL).put("surprise", 1),
                F.body(ALL).put("validAt", "yesterday"), F.body(ALL).put("validAt", Instant.now().plusSeconds(3600).toString()),
                F.body(ALL).put("knownAt", Instant.now().plusSeconds(3600).toString()), F.body(ALL).put("under", "not a dn"),
                F.json.createObjectNode().put("query", ""), F.body(ALL).put("kg", "risk"))) {
            JsonNode r = refused("priya", b, 400);
            assertEquals("SUC-1000", r.path("code").asText(), b + " -> " + r);
            assertTrue(r.path("detail").asText().endsWith("."), r.toString());
        }
        ObjectNode badKg = F.body(ALL);
        badKg.putArray("kg").add("Risk KG");
        refused("priya", badKg, 400);
        mvc.perform(post("/api/v1/graph/query").header("Authorization", F.bearer("priya")).contentType(MediaType.APPLICATION_JSON).content("{nope"))
                .andExpect(status().isBadRequest());
        String big = "SELECT * WHERE { ?s ?p ?o } #" + "x".repeat(GraphQueries.MAX_QUERY_BYTES);
        refused("priya", F.body(big), 400);
        mvc.perform(post("/api/v1/graph/query").header("Authorization", F.bearer("priya")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"" + "x".repeat(GraphQueries.MAX_BODY_BYTES) + "\"}")).andExpect(status().isPayloadTooLarge());

        // a parse error gives its position only, never the text
        JsonNode p = refused("priya", F.body("SELECT ?s WHERE { ?s ?p SECRETWORD ?o }"), 400);
        assertTrue(p.path("detail").asText().matches("The query does not parse at line 1, column \\d+\\."), p.toString());
        assertFalse(p.toString().contains("SECRETWORD"));
        // an unsupported operator is named
        JsonNode m = refused("priya", F.body("SELECT ?s WHERE { ?s ?p ?o MINUS { ?s ?p 1 } }"), 400);
        assertTrue(m.path("detail").asText().contains("MINUS"), m.toString());
        // plans are capped
        StringBuilder many = new StringBuilder("SELECT * WHERE { ");
        for (int i = 0; i <= GraphQueries.MAX_PATTERNS; i++) {
            many.append("?s").append(i).append(" ?p").append(i).append(" ?o").append(i).append(" . ");
        }
        assertTrue(refused("priya", F.body(many + "}"), 400).path("detail").asText().contains("48"));
        StringBuilder values = new StringBuilder("SELECT * WHERE { VALUES ?x { ");
        for (int i = 0; i <= GraphQueries.MAX_VALUES_ROWS; i++) {
            values.append(i).append(' ');
        }
        assertTrue(refused("priya", F.body(values + "} }"), 400).path("detail").asText().contains("1000"));
        // the explorer's bounds
        for (String q : List.of("iri=urn:x&dir=sideways", "iri=urn:x&limit=101", "iri=urn:x&limit=0", "iri=not%20an%20iri", "iri=urn:x&cursor=12",
                "iri=urn:x&dir=out&cursor=in:0")) {
            mvc.perform(get("/api/v1/graph/node?" + q).header("Authorization", F.bearer("priya"))).andExpect(status().isBadRequest());
        }
    }

    @Test
    void underNarrowsAndAHiddenNodeIsANodeThatDoesNotExist() throws Exception {
        published();
        JsonNode credit = ok("priya", F.body(ALL).put("under", CREDIT));
        assertEquals(Set.of(policy.path("graph").asText()), editions(credit));
        assertEquals(graphs(ok("priya", F.body(ALL))), graphs(ok("priya", F.body(ALL).put("under", BANK))), "under above the card adds nothing");
        JsonNode hidden = refused("priya", F.body(ALL).put("under", TREASURY), 404);
        JsonNode ghost = refused("priya", F.body(ALL).put("under", "ou=Nowhere,o=Bank"), 404);
        assertEquals("there is no node " + TREASURY, hidden.path("detail").asText());
        assertEquals(hidden.path("code"), ghost.path("code"));
        assertEquals(hidden.path("detail").asText().replace(TREASURY, "X"), ghost.path("detail").asText().replace("ou=Nowhere,o=Bank", "X"));
        assertEquals(Set.of(desk.path("graph").asText()), editions(ok("tess", F.body(ALL).put("under", TREASURY))));
    }

    @Test
    void anAgentReadsNoMoreThanItsSponsorAndOneWithNobodyBehindItReadsNothing() throws Exception {
        published();
        assertEquals(graphs(ok("priya", F.body(ALL))), graphs(ok("priya-bot", F.body(ALL))), "the agent's card is the whole Bank, Priya's is Risk");
        assertTrue(graphs(ok("lone-bot", F.body(ALL))).isEmpty());
        // and over MCP, audited on Priya's behalf
        try (var bot = mcp("priya-bot")) {
            var r = bot.callTool(new McpSchema.CallToolRequest("query_graph", Map.of("sparql", ALL, "limit", 500)));
            assertFalse(r.isError(), text(r));
            JsonNode s = F.json.readTree(text(r));
            assertEquals(Set.of(policy.path("graph").asText(), rules.path("graph").asText()), editions(s));
            assertNull(r.structuredContent(), "the JSON is sent once, as text");
            var tooMany = bot.callTool(new McpSchema.CallToolRequest("query_graph", Map.of("sparql", ALL, "limit", 501)));
            assertTrue(tooMany.isError() && text(tooMany).contains("500"), text(tooMany));
            var bad = bot.callTool(new McpSchema.CallToolRequest("query_graph", Map.of("sparql", "SELECT nope")));
            assertTrue(bad.isError() && text(bad).startsWith("The query does not parse"), text(bad));
            var hidden = bot.callTool(new McpSchema.CallToolRequest("query_graph", Map.of("sparql", ALL, "under", TREASURY)));
            assertTrue(hidden.isError() && text(hidden).equals("there is no node " + TREASURY), text(hidden));
        }
        assertTrue(F.sql("SELECT DISTINCT on_behalf_of FROM suci.audit_log WHERE action = 'graph.query' AND principal_id = 'priya-bot'")
                .equals(List.of("priya")));
        assertTrue(F.sql("SELECT detail->>'via' FROM suci.audit_log WHERE action = 'graph.query' AND principal_id = 'priya-bot'").contains("mcp"));
    }

    @Test
    void everyQueryIsAuditedByItsHashNeverItsText() throws Exception {
        published();
        String q = "SELECT ?s WHERE { ?s ?p \"AUDIT-PROBE-TEXT\" }";
        JsonNode a = ok("priya", F.body(q));
        String id = a.path("queryId").asText();
        List<String> line = F.sql("SELECT target || ' ' || outcome || ' ' || privileged || ' ' || (detail->>'rows') || ' ' || (detail->>'truncated') "
                + "FROM suci.audit_log WHERE action = 'graph.query' AND detail->>'queryId' = '" + id + "'");
        assertEquals(List.of("sha256:" + GraphQueries.sha256(q) + " ALLOWED false 0 false"), line);
        assertTrue(F.sql("SELECT 1 FROM suci.audit_log WHERE detail::text LIKE '%AUDIT-PROBE-TEXT%' OR target LIKE '%AUDIT-PROBE-TEXT%'").isEmpty());
        refused("priya", F.body(ALL).put("under", TREASURY), 404);
        refused("priya", F.body("SELECT nope"), 400);
        // asking as of a time to come is a 400 and, as a question the reader may not ask, a DENIED line
        String later = "SELECT ?s WHERE { ?s ?p \"FUTURE-PROBE\" }";
        refused("priya", F.body(later).put("validAt", Instant.now().plusSeconds(3600).toString()), 400);
        assertEquals(List.of("DENIED"), F.sql("SELECT outcome FROM suci.audit_log WHERE action = 'graph.query' AND target = 'sha256:"
                + GraphQueries.sha256(later) + "'"));
        assertTrue(F.sql("SELECT DISTINCT outcome FROM suci.audit_log WHERE action = 'graph.query' AND principal_id = 'priya'")
                .containsAll(List.of("ALLOWED", "DENIED", "FAILED")));
        assertTrue(F.sql("SELECT DISTINCT outcome FROM suci.audit_log WHERE action = 'graph.query'").stream()
                .allMatch(o -> Set.of("ALLOWED", "DENIED", "FAILED").contains(o)));
        // a system-admin's read is privileged
        JsonNode s = ok("sysadm", F.body(ALL));
        assertTrue(graphs(s).contains(desk.path("graph").asText()));
        assertEquals(List.of("t"), F.sql("SELECT privileged FROM suci.audit_log WHERE detail->>'queryId' = '" + s.path("queryId").asText() + "'"));
    }

    @Test
    void theExplorerPagesANodesEdgesAndAnswersAHiddenNodeAsAMissingOne() throws Exception {
        published();
        String iri = policy.path("graph").asText();
        JsonNode n = F.json.readTree(mvc.perform(get("/api/v1/graph/node").param("iri", iri).header("Authorization", F.bearer("priya")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals(iri, n.path("node").path("iri").asText());
        assertTrue(n.path("node").path("types").toString().contains("Edition"), n.toString());
        assertTrue(n.path("node").path("labels").isArray());
        assertTrue(n.path("edges").size() > 0);
        for (JsonNode e : n.path("edges")) {
            assertTrue(Set.of("out", "in").contains(e.path("dir").asText()));
            assertTrue(e.path("graph").asText().equals(iri) || e.path("graph").asText().startsWith("urn:kg:risk/"), e.toString());
            assertTrue(e.path("other").has("type") && e.path("other").has("value"), e.toString());
        }
        // a page at a time, the same edges in the same order
        List<String> paged = new ArrayList<>();
        String cursor = null;
        for (int i = 0; i < 100; i++) {
            var req = get("/api/v1/graph/node").param("iri", iri).param("limit", "2").header("Authorization", F.bearer("priya"));
            if (cursor != null) {
                req.param("cursor", cursor);
            }
            JsonNode page = F.json.readTree(mvc.perform(req).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            assertTrue(page.path("edges").size() <= 2);
            page.path("edges").forEach(e -> paged.add(e.toString()));
            if (page.path("next").isNull()) {
                break;
            }
            cursor = page.path("next").asText();
        }
        List<String> whole = new ArrayList<>();
        n.path("edges").forEach(e -> whole.add(e.toString()));
        assertEquals(whole, paged);
        JsonNode out = F.json.readTree(mvc.perform(get("/api/v1/graph/node").param("iri", iri).param("dir", "out").header("Authorization", F.bearer("priya")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        out.path("edges").forEach(e -> assertEquals("out", e.path("dir").asText()));

        String hidden = desk.path("graph").asText(), ghost = "urn:dn:cn=Ghost,o=Bank@1";
        String h = mvc.perform(get("/api/v1/graph/node").param("iri", hidden).header("Authorization", F.bearer("priya"))).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        String g = mvc.perform(get("/api/v1/graph/node").param("iri", ghost).header("Authorization", F.bearer("priya"))).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        assertEquals(F.json.readTree(g).path("detail").asText().replace(ghost, "X"), F.json.readTree(h).path("detail").asText().replace(hidden, "X"));
        assertFalse(h.contains("DESK-CANARY"));
    }

    @Test
    void kgsListsOnlyTheDomainKgsWithASliceInScope() throws Exception {
        published();
        F.kg("risk", "Risk domain", RISK, "https://ns.test.example/risk");
        F.kg("treasury", "Treasury domain", TREASURY, "https://ns.test.example/treasury");
        F.kg("unused", "No slices yet", BANK, "https://ns.test.example/none");
        F.slice(ds, stores, "risk", policy.path("cardId").asText(), policy.path("graph").asText(),
                List.<String[]>of(new String[] {"", "https://ns.test.example/risk#limit", "RISK-SLICE"}));
        F.slice(ds, stores, "treasury", desk.path("cardId").asText(), desk.path("graph").asText(),
                List.<String[]>of(new String[] {"", "https://ns.test.example/treasury#limit", "TREASURY-SLICE"}));
        JsonNode p = F.json.readTree(mvc.perform(get("/api/v1/graph/kgs").header("Authorization", F.bearer("priya"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertEquals(1, p.path("kgs").size(), p.toString());
        JsonNode kg = p.path("kgs").get(0);
        assertEquals("risk", kg.path("slug").asText());
        assertEquals("urn:kg:risk", kg.path("iri").asText());
        assertEquals("Risk domain", kg.path("displayName").asText());
        assertEquals(RISK, kg.path("node").asText());
        assertEquals("[]", kg.path("routes").toString(), "the ontology it routes is bound nowhere, so no route is named");
        JsonNode t = F.json.readTree(mvc.perform(get("/api/v1/graph/kgs").header("Authorization", F.bearer("nobody"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertEquals(0, t.path("kgs").size());
        // the slice is read with the Edition it came from; the other KG's is not
        Set<String> g = graphs(ok("priya", F.body(ALL)));
        assertTrue(g.contains("urn:kg:risk/" + policy.path("cardId").asText()), g.toString());
        assertFalse(g.contains("urn:kg:treasury/" + desk.path("cardId").asText()));
        // naming a KG never adds one the card does not admit
        ObjectNode named = F.body(ALL);
        named.putArray("kg").add("treasury");
        assertFalse(ok("priya", named).toString().contains("TREASURY-SLICE"));
    }

    @Test
    void atMostTwoQueriesRunAtOnceForOnePrincipalAndATimeLimitCutsTheAnswer() throws Exception {
        published();
        String slow = "SELECT * WHERE { ?a ?b ?c . ?d ?e ?f . ?g ?h ?i . ?j ?k ?l . ?m ?n ?o . ?q ?r ?s } ORDER BY ?c ?f ?i ?l ?o ?s";
        ObjectNode body = F.body(slow).put("timeoutMs", 4000);
        List<CompletableFuture<JsonNode>> running = new ArrayList<>();
        // two threads of its own, so both queries run at once even where the common pool has one thread (a small runner); the latch says
        // both have been sent before the third is tried
        java.util.concurrent.ExecutorService two = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch sent = new java.util.concurrent.CountDownLatch(2);
        for (int i = 0; i < 2; i++) {
            running.add(CompletableFuture.supplyAsync(() -> {
                try {
                    sent.countDown();
                    return F.read(F.query(mvc, "sysadm", body));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, two));
        }
        two.shutdown();
        assertTrue(sent.await(60, TimeUnit.SECONDS), "both queries were sent");
        JsonNode third = null;
        for (int i = 0; i < 70 && third == null; i++) {
            Thread.sleep(50);
            var r = F.query(mvc, "sysadm", F.body("ASK { ?s ?p ?o }")).andReturn().getResponse();
            if (r.getStatus() == 429) {
                third = F.json.readTree(r.getContentAsString());
            }
        }
        assertTrue(third != null, "a third query while two run is refused");
        assertEquals("SUC-1029", third.path("code").asText());
        assertNull(third.get("queryId"));
        // someone else is not held up by sysadm's two
        ok("priya", F.body("ASK { ?s ?p ?o }"));
        for (CompletableFuture<JsonNode> f : running) {
            JsonNode a = f.get(60, TimeUnit.SECONDS);
            assertTrue(a.path("truncated").asBoolean(), a.toString());
            assertEquals("TIME", a.path("truncatedBy").asText());
        }
        assertEquals(List.of("DENIED"), F.sql("SELECT DISTINCT outcome FROM suci.audit_log WHERE action = 'graph.query' AND principal_id = 'sysadm' "
                + "AND outcome <> 'ALLOWED'"));
        // an ASK past its time says no, and that it was cut: an answer, not a failure
        String ask = "ASK { ?a ?b ?c . ?d ?e ?f . ?g ?h ?i . ?j ?k ?l . ?m ?n ?o FILTER(?c < ?f && ?f < ?c) }";
        JsonNode cut = ok("priya", F.body(ask).put("timeoutMs", 1000));
        assertFalse(cut.path("boolean").asBoolean());
        assertTrue(cut.path("truncated").asBoolean());
        assertEquals("TIME", cut.path("truncatedBy").asText());
        assertEquals(List.of("ALLOWED true"), F.sql("SELECT outcome || ' ' || (detail->>'truncated') FROM suci.audit_log WHERE detail->>'queryId' = '"
                + cut.path("queryId").asText() + "'"));
    }

    /** Reading an Edition's content over REST, as {@code who} (a bearer token, or a principal to make one for): its status. */
    int content(String auth, JsonNode edition) throws Exception {
        return mvc.perform(get("/api/v1/editions/" + edition.path("cardId").asText() + "/content").header("Authorization", auth)).andReturn()
                .getResponse().getStatus();
    }

    @Test
    void anAgentWithAWiderCardThanItsSponsorGetsTheSponsorsViewAtEveryDoor() throws Exception {
        published();
        String bot = F.bearer("priya-bot");
        // REST: Priya reads Risk; her agent's own card is the whole Bank, and Treasury's Edition is not there for it
        assertEquals(200, content(bot, policy));
        assertEquals(404, content(bot, desk));
        assertEquals(content(bot, desk), mvc.perform(get("/api/v1/editions/" + java.util.UUID.randomUUID() + "/content").header("Authorization", bot))
                .andReturn().getResponse().getStatus(), "hidden and missing alike");
        var listed = mvc.perform(get("/api/v1/editions").param("volume", DESK).header("Authorization", bot)).andReturn().getResponse();
        var priyas = mvc.perform(get("/api/v1/editions").param("volume", DESK).header("Authorization", F.bearer("priya"))).andReturn().getResponse();
        assertEquals(priyas.getStatus() + " " + F.json.readTree(priyas.getContentAsString()).path("detail"),
                listed.getStatus() + " " + F.json.readTree(listed.getContentAsString()).path("detail"),
                "the agent is answered as its sponsor is");
        try (var c = mcp("priya-bot")) {
            var hidden = c.callTool(new McpSchema.CallToolRequest("get_edition", Map.of("edition", desk.path("cardId").asText())));
            var missing = c.callTool(new McpSchema.CallToolRequest("get_edition", Map.of("edition", java.util.UUID.randomUUID().toString())));
            assertTrue(hidden.isError() && text(hidden).startsWith("there is no such Edition"), text(hidden));
            assertEquals(text(missing).replaceAll("[0-9a-f-]{36}", "X"), text(hidden).replaceAll("[0-9a-f-]{36}", "X"));
            var shown = c.callTool(new McpSchema.CallToolRequest("get_edition", Map.of("edition", policy.path("cardId").asText())));
            assertFalse(shown.isError(), text(shown));
            var desks = c.callTool(new McpSchema.CallToolRequest("search_catalog", Map.of("query", "Desk Limits")));
            assertFalse(text(desks).contains(desk.path("cardId").asText()) || text(desks).contains(DESK), text(desks));
            var credit = c.callTool(new McpSchema.CallToolRequest("search_catalog", Map.of("query", "Credit Policy")));
            assertTrue(text(credit).contains("Credit Policy"), text(credit));
            var graph = c.callTool(new McpSchema.CallToolRequest("query_graph", Map.of("sparql", ALL, "limit", 500)));
            assertFalse(editions(F.json.readTree(text(graph))).contains(desk.path("graph").asText()));
        }
        assertEquals(Set.of(policy.path("graph").asText(), rules.path("graph").asText()), editions(ok("priya-bot", F.body(ALL))));
    }

    @Test
    void anAgentWhosePersonIsGoneReadsNothingAnywhere() throws Exception {
        published();
        String pamBot = F.bearer("pam-bot");
        String kimBot = "Bearer " + new PgPeople(ds).issueKey("kim-bot", "test", 1, "kim").token();
        for (String auth : List.of(pamBot, kimBot)) {
            assertEquals(200, content(auth, policy));
            assertEquals(404, content(auth, desk), "no more than the person behind it");
        }
        assertEquals(Set.of(policy.path("graph").asText(), rules.path("graph").asText()), editions(ok("pam-bot", F.body(ALL))));
        PgPeople people = new PgPeople(ds);
        people.setActive("pam", false);
        people.setActive("kim", false);
        try {
            for (String auth : List.of(pamBot, kimBot)) {
                assertEquals(404, content(auth, policy), "its person is gone, so it reads nothing");
            }
            assertTrue(graphs(ok("pam-bot", F.body(ALL))).isEmpty());
            JsonNode risk = refused("pam-bot", F.body(ALL).put("under", RISK), 404);
            JsonNode ghost = refused("pam-bot", F.body(ALL).put("under", "ou=Nowhere,o=Bank"), 404);
            assertEquals(risk.path("detail").asText().replace(RISK, "X"), ghost.path("detail").asText().replace("ou=Nowhere,o=Bank", "X"));
            try (var c = mcp("pam-bot")) {
                var r = c.callTool(new McpSchema.CallToolRequest("get_edition", Map.of("edition", policy.path("cardId").asText())));
                assertTrue(r.isError() && text(r).startsWith("there is no such Edition"), text(r));
                var g = c.callTool(new McpSchema.CallToolRequest("query_graph", Map.of("sparql", ALL)));
                assertTrue(graphs(F.json.readTree(text(g))).isEmpty(), text(g));
            }
        } finally {
            people.setActive("pam", true);
            people.setActive("kim", true);
        }
        assertEquals(200, content(pamBot, policy), "and reads again when its person is back");
    }

    io.modelcontextprotocol.client.McpSyncClient mcp(String who) {
        var transport = io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport.builder("http://localhost:" + port)
                .endpoint("/api/v1/mcp").requestBuilder(java.net.http.HttpRequest.newBuilder().header("Authorization", F.bearer(who))).build();
        var client = io.modelcontextprotocol.client.McpClient.sync(transport).requestTimeout(java.time.Duration.ofSeconds(30)).build();
        client.initialize();
        return client;
    }

    static String text(McpSchema.CallToolResult r) {
        return ((McpSchema.TextContent) r.content().get(0)).text();
    }
}
