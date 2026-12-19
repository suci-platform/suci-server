// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgPeople;
import com.fasterxml.jackson.databind.JsonNode;
import io.modelcontextprotocol.spec.McpSchema;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * The Sprint 9 gate's doors: every door that serves content, the Stacks, the audit log or the configuration meets an agent's own card
 * with the people behind it (a wider agent is answered as its sponsor; one whose sponsor has gone, as nobody), as the graph door does.
 * Also: an ASK whose no may lie beyond the path depth cap says so over REST and MCP, and the Domain KG list names only the routes bound
 * where the reader may read.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class AgentDoorsServerTest {

    static final GraphFixture F = new GraphFixture("test-token-secret-0123456789abcdef-doors");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", CREDIT = "ou=Credit,ou=Risk,o=Bank", POLICY = "cn=Credit Policy,ou=Credit,ou=Risk,o=Bank";
    static final String TREASURY = "ou=Treasury,o=Bank", DESKS = "ou=Desk,ou=Treasury,o=Bank", DESK = "cn=Desk Limits,ou=Desk,ou=Treasury,o=Bank";
    static final String ONT = "https://ns.suci.example/test", V1 = ONT + "/0.1.0";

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
        F.database(registry, "suci_doors_", "doors-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(CREDIT), NodeType.STACK, "Credit");
            dir.add(CallNumber.parse(POLICY), NodeType.VOLUME, "Credit Policy");
            dir.add(CallNumber.parse(TREASURY), NodeType.WING, "Treasury");
            dir.add(CallNumber.parse(DESKS), NodeType.STACK, "Desk");
            dir.add(CallNumber.parse(DESK), NodeType.VOLUME, "Desk Limits");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            // an administrator may not audit (separation of duties), so the auditing agents are separate
            String[][] people = {{"wes", "writer", BANK}, {"priya", "reader", RISK}, {"sysadm", "system-admin", null}, {"adam", "admin", BANK},
                    {"audrey", "auditor", null}, {"olga", "admin", BANK}, {"olga", "reader", BANK}, {"ozzy", "auditor", null}};
            java.util.Set<String> made = new java.util.HashSet<>();
            for (String[] p : people) {
                if (made.add(p[0])) {
                    ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                }
                ac.assignRole(p[0], p[1], p[2] == null ? null : CallNumber.parse(p[2]), before, "setup");
            }
            PgPeople pp = new PgPeople(ds);
            // w-bot's own card reads and administers the whole Bank, wa-bot audits; Priya, behind both, only reads Risk
            pp.add("w-bot", "AGENT", "Priya's assistant", null, "priya");
            pp.add("wa-bot", "AGENT", "Priya's auditing assistant", null, "priya");
            // o-bot and oa-bot hold the same, and the people behind them (Olga, Ozzy) have left
            pp.add("o-bot", "AGENT", "Olga's assistant", null, "olga");
            pp.add("oa-bot", "AGENT", "Ozzy's assistant", null, "ozzy");
            for (String bot : List.of("w-bot", "o-bot")) {
                ac.assignRole(bot, "reader", CallNumber.parse(BANK), before, "setup");
                ac.assignRole(bot, "admin", CallNumber.parse(BANK), before, "setup");
            }
            for (String bot : List.of("wa-bot", "oa-bot")) {
                ac.assignRole(bot, "auditor", null, before, "setup");
            }
            // the controls: agents whose people hold what they hold
            pp.add("adm-bot", "AGENT", "Adam's assistant", null, "adam");
            ac.assignRole("adm-bot", "admin", CallNumber.parse(BANK), before, "setup");
            pp.add("aud-bot", "AGENT", "Audrey's assistant", null, "audrey");
            ac.assignRole("aud-bot", "auditor", null, before, "setup");
            pp.setActive("olga", false);
            pp.setActive("ozzy", false);
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    static JsonNode policy, desk;

    synchronized void published() throws Exception {
        if (policy != null) {
            return;
        }
        policy = F.publish(mvc, "wes", POLICY, GraphFixture.text("Credit Policy", "CREDIT-CANARY"), null, "DONE");
        desk = F.publish(mvc, "wes", DESK, GraphFixture.text("Desk Limits", "DESK-CANARY"), null, "DONE");
    }

    int code(String who, String path) throws Exception {
        return mvc.perform(get(path).header("Authorization", F.bearer(who))).andReturn().getResponse().getStatus();
    }

    JsonNode read(String who, String path) throws Exception {
        return F.json.readTree(mvc.perform(get(path).header("Authorization", F.bearer(who))).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString());
    }

    static List<String> callNumbers(JsonNode children) {
        List<String> out = new ArrayList<>();
        children.forEach(c -> out.add(c.path("callNumber").asText()));
        return out;
    }

    // --------------------------------------------------------------------------------------------------------------------------- tests

    @Test
    void theCatalogServesAnAgentOnlyWhatThePeopleBehindItMayRead() throws Exception {
        published();
        String desks = "/api/v1/catalog/editions?volume=" + DESK, policies = "/api/v1/catalog/editions?volume=" + POLICY;
        assertEquals(403, code("priya", desks));
        assertEquals(403, code("w-bot", desks), "its own card reaches the Desk; Priya's does not");
        assertEquals(200, code("w-bot", policies));
        assertEquals(read("priya", policies).toString(), read("w-bot", policies).toString(), "answered as Priya is");
        assertEquals(403, code("o-bot", policies), "nobody behind it: nothing");
        assertEquals(200, code("sysadm", desks));
    }

    @Test
    void theStacksShowAnAgentOnlyTheNodesAndCountsThePeopleBehindItSee() throws Exception {
        JsonNode bank = read("w-bot", "/api/v1/stacks?under=" + BANK);
        assertEquals(List.of(RISK), callNumbers(bank.path("children")), "Treasury is hidden from Priya, so from her agent");
        assertEquals(1, bank.path("node").path("children").asInt(), "a count never includes a node it hides");
        assertEquals(read("priya", "/api/v1/stacks?under=" + BANK).path("children").toString(), bank.path("children").toString());
        assertEquals(2, read("sysadm", "/api/v1/stacks?under=" + BANK).path("node").path("children").asInt());
        assertEquals(404, code("w-bot", "/api/v1/stacks?under=" + TREASURY));
        assertEquals(code("w-bot", "/api/v1/stacks?under=ou=Nowhere,o=Bank"), code("w-bot", "/api/v1/stacks?under=" + TREASURY), "hidden and missing alike");
        assertEquals(404, code("w-bot", "/api/v1/holdshelf?under=" + TREASURY), "the Hold Shelf sees the Stacks as they do");
        assertEquals(0, read("o-bot", "/api/v1/stacks").path("children").size(), "nobody behind it: not even the Library");
        assertEquals(404, code("o-bot", "/api/v1/stacks?under=" + BANK));
    }

    @Test
    void theAuditLogTheConfigurationAndThePeopleListNeedThePowerOfThePeopleBehindAnAgent() throws Exception {
        for (String path : List.of("/api/v1/admin/audit", "/api/v1/admin/audit/privileged")) {
            assertEquals(403, code("wa-bot", path), path + ": Priya does not read the audit log");
            assertEquals(403, code("oa-bot", path), path + ": nobody behind it");
            assertEquals(200, code("aud-bot", path), path + ": Audrey does");
        }
        assertEquals(403, code("w-bot", "/api/v1/admin/settings"), "Priya administers nothing");
        assertEquals(403, code("o-bot", "/api/v1/admin/settings"));
        assertEquals(200, code("adm-bot", "/api/v1/admin/settings"), "Adam does");
        assertEquals(403, code("w-bot", "/api/v1/admin/people"));
        assertEquals(200, code("adm-bot", "/api/v1/admin/people"));
        var proposed = mvc.perform(post("/api/v1/admin/settings/changes").header("Authorization", F.bearer("w-bot")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"key\":\"suci.dock.workers\",\"value\":\"2\",\"reason\":\"an agent tries\"}")).andReturn().getResponse();
        assertEquals(403, proposed.getStatus(), proposed.getContentAsString());
    }

    /** A chain of twelve steps in a Domain KG at Risk: beyond the eight-step cap of a repeated path. */
    synchronized void chain() throws Exception {
        if (!F.sql("SELECT slug FROM suci.domain_kgs WHERE slug = 'chain'").isEmpty()) {
            return;
        }
        F.kg("chain", "A long chain", RISK, "https://ns.test.example/chain");
        Term.Iri g = new Term.Iri("urn:kg:chain");
        List<Quad> quads = new ArrayList<>();
        for (int k = 0; k < 12; k++) {
            quads.add(new Quad(g, new Term.Iri("urn:t:c" + k), new Term.Iri("urn:t:next"), new Term.Iri("urn:t:c" + (k + 1))));
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            stores.writer().apply(c, List.of(new GraphChange.CreateGraph("chain", g, GraphTier.DOMAIN, quads)));
            c.commit();
        }
    }

    @Test
    void aSelectOrAskStoppedAtTheDepthCapSaysSoOverRestAndMcp() throws Exception {
        chain();
        JsonNode select = F.read(F.query(mvc, "priya", F.body("SELECT ?x WHERE { <urn:t:c0> <urn:t:next>+ ?x }")).andExpect(status().isOk()));
        assertTrue(select.path("truncated").asBoolean(), select.toString());
        assertEquals("DEPTH", select.path("truncatedBy").asText());
        JsonNode far = F.read(F.query(mvc, "priya", F.body("ASK { <urn:t:c0> <urn:t:next>+ <urn:t:c12> }")).andExpect(status().isOk()));
        assertFalse(far.path("boolean").asBoolean());
        assertTrue(far.path("truncated").asBoolean(), "a no that may lie beyond the cap is cut: " + far);
        assertEquals("DEPTH", far.path("truncatedBy").asText());
        JsonNode near = F.read(F.query(mvc, "priya", F.body("ASK { <urn:t:c0> <urn:t:next>+ <urn:t:c3> }")).andExpect(status().isOk()));
        assertTrue(near.path("boolean").asBoolean());
        assertFalse(near.path("truncated").asBoolean(), "a yes is never cut");
        assertTrue(near.path("truncatedBy").isNull());
        assertEquals(List.of("ALLOWED true"), F.sql("SELECT outcome || ' ' || (detail->>'truncated') FROM suci.audit_log WHERE detail->>'queryId' = '"
                + far.path("queryId").asText() + "'"));
        try (var c = mcp("priya")) {
            JsonNode s = F.json.readTree(text(c.callTool(new McpSchema.CallToolRequest("query_graph",
                    Map.of("sparql", "SELECT ?x WHERE { <urn:t:c0> <urn:t:next>+ ?x }")))));
            assertEquals("DEPTH", s.path("truncatedBy").asText(), s.toString());
            JsonNode a = F.json.readTree(text(c.callTool(new McpSchema.CallToolRequest("query_graph",
                    Map.of("sparql", "ASK { <urn:t:c0> <urn:t:next>+ <urn:t:c12> }")))));
            assertFalse(a.path("boolean").asBoolean(), a.toString());
            assertEquals("DEPTH", a.path("truncatedBy").asText(), a.toString());
        }
    }

    @Test
    void theKgListNamesOnlyRoutesBoundWhereTheReaderMayRead() throws Exception {
        published();
        byte[] bundle = getClass().getResourceAsStream("/ontology/suci-test-bundle.json").readAllBytes();
        mvc.perform(post("/api/v1/ontologies").header("Authorization", F.bearer("sysadm")).contentType(MediaType.APPLICATION_JSON).content(bundle))
                .andExpect(status().isCreated());
        mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", F.bearer("sysadm")).contentType(MediaType.APPLICATION_JSON)
                .content(F.json.writeValueAsString(Map.of("at", TREASURY, "ontologyIri", ONT, "versionIri", V1)))).andExpect(status().isOk());
        // one KG at the Bank with a slice of each Volume, routing the test ontology (bound at Treasury only) and one bound nowhere
        F.kg("wide", "Bank domain", BANK, ONT);
        F.sqlRun("INSERT INTO suci.domain_routes (kg_id, ontology_iri) SELECT kg_id, 'https://ns.test.example/unbound' FROM suci.domain_kgs WHERE slug = 'wide'");
        for (JsonNode e : List.of(policy, desk)) {
            F.slice(ds, stores, "wide", e.path("cardId").asText(), e.path("graph").asText(),
                    List.<String[]>of(new String[] {"", ONT + "#limit", "WIDE-SLICE"}));
        }
        JsonNode p = read("priya", "/api/v1/graph/kgs");
        JsonNode wideForPriya = null;
        for (JsonNode k : p.path("kgs")) {
            if (k.path("slug").asText().equals("wide")) {
                wideForPriya = k;
            }
        }
        assertTrue(wideForPriya != null, p.toString());
        assertEquals("[]", wideForPriya.path("routes").toString(), "the ontology is bound only at Treasury, which Priya cannot see: " + p);
        JsonNode s = read("sysadm", "/api/v1/graph/kgs");
        for (JsonNode k : s.path("kgs")) {
            if (k.path("slug").asText().equals("wide")) {
                assertEquals("[\"" + ONT + "\"]", k.path("routes").toString(), "bound at Treasury, in scope; the other bound nowhere: " + s);
            }
        }
    }

    io.modelcontextprotocol.client.McpSyncClient mcp(String who) {
        var transport = io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport.builder("http://localhost:" + port)
                .endpoint("/api/v1/mcp").requestBuilder(java.net.http.HttpRequest.newBuilder().header("Authorization", F.bearer(who))).build();
        var client = io.modelcontextprotocol.client.McpClient.sync(transport).requestTimeout(java.time.Duration.ofSeconds(60)).build();
        client.initialize();
        return client;
    }

    static String text(McpSchema.CallToolResult r) {
        return ((McpSchema.TextContent) r.content().get(0)).text();
    }
}
