// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import com.ash.suci.shelves.NodeScope;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.TypeExpander;
import com.ash.suci.shelves.Viewer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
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
 * Tier C end to end (S13 §4): a Shelf as a scope on {@code /graph/query} (the {@code shelf} field, {@code graphs=urn:focus:<id>} and
 * {@code FROM <urn:focus:<id>>}), on {@code GET /facts?shelf=} and on search's {@code shelf}. A Shelf is a selector, never a grant: each reader
 * gets their own scope cut to the members they see; a Shelf they cannot see answers the one 404 of a Shelf that does not exist.
 *
 * <p>The Bank holds Policy and Rules; the Vault holds Secret. The Shelf, homed at the Bank, holds Policy and Secret (not Rules). Bea reads the
 * Bank; Vic reads the Vault only (so not the Shelf's home); Bea's agent reads both Libraries but meets Bea's card.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class ShelfTierCServerTest {

    static final GraphFixture F = new GraphFixture("test-token-secret-0123456789abcdef-tierc");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", CREDIT = "ou=Credit,ou=Risk,o=Bank", POLICY = "cn=Policy,ou=Credit,ou=Risk,o=Bank",
            RULES = "cn=Rules,ou=Credit,ou=Risk,o=Bank";
    static final String VAULT = "o=Vault", BOX = "ou=Box,o=Vault", SAFE = "ou=Safe,ou=Box,o=Vault", SECRET = "cn=Secret,ou=Safe,ou=Box,o=Vault";
    static final String ALL = "SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }";

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_tierc_", "tierc-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(CREDIT), NodeType.STACK, "Credit");
            dir.add(CallNumber.parse(POLICY), NodeType.VOLUME, "Policy");
            dir.add(CallNumber.parse(RULES), NodeType.VOLUME, "Rules");
            dir.add(CallNumber.parse(VAULT), NodeType.LIBRARY, "Vault");
            dir.add(CallNumber.parse(BOX), NodeType.WING, "Box");
            dir.add(CallNumber.parse(SAFE), NodeType.STACK, "Safe");
            dir.add(CallNumber.parse(SECRET), NodeType.VOLUME, "Secret");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"wes", "curator", BANK}, new String[] {"wes", "curator", VAULT}, new String[] {"bea", "reader", BANK},
                    new String[] {"vic", "reader", VAULT})) {
                try {
                    ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                } catch (RuntimeException already) {
                    // wes holds two roles
                }
                ac.assignRole(p[0], p[1], CallNumber.parse(p[2]), before, "setup");
            }
            new PgPeople(ds).add("bea-bot", "AGENT", "Bea's assistant", null, "bea");
            ac.assignRole("bea-bot", "reader", CallNumber.parse(BANK), before, "setup");
            ac.assignRole("bea-bot", "reader", CallNumber.parse(VAULT), before, "setup");
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    static JsonNode policy, rules, secret;
    static UUID shelf;

    static String doc(String title, String canary) {
        return "---\ntitle: " + title + "\nreference: " + canary + "\n---\n# " + title + "\n\nThis document is " + canary
                + ". Large exposures must not exceed EUR 250m.\n";
    }

    synchronized void world() throws Exception {
        if (shelf != null) {
            return;
        }
        policy = F.publish(mvc, "wes", POLICY, doc("Policy", "POLICYCANARY"), null, "DONE");
        rules = F.publish(mvc, "wes", RULES, doc("Rules", "RULESCANARY"), null, "DONE");
        secret = F.publish(mvc, "wes", SECRET, doc("Secret", "SECRETCANARY"), null, "DONE");
        // the API lane builds the Viewer from Authority; here the curator's is written out, as the Shelves tests do
        NodeScope both = NodeScope.of(List.of(CallNumber.parse(BANK), CallNumber.parse(VAULT)), List.of());
        Viewer wes = Viewer.person("wes", both, both, false, (perm, node) -> true);
        PgShelves shelves = new PgShelves(ds, "tierc-1", TypeExpander.NONE);
        shelf = shelves.create(wes, new PgShelves.Draft("SHELF", CallNumber.parse(BANK), "Exposure reading", null, "STATIC", null, null)).id();
        shelves.addMembers(wes, shelf, List.of(new PgShelves.MemberSpec(CallNumber.parse(POLICY), "INCLUDE", null),
                new PgShelves.MemberSpec(CallNumber.parse(SECRET), "INCLUDE", null)));
    }

    static Set<String> editions(JsonNode answer) {
        Set<String> out = new HashSet<>();
        answer.path("results").path("bindings").forEach(b -> out.add(b.path("g").path("value").asText()));
        out.removeIf(g -> !g.startsWith("urn:dn:"));
        return out;
    }

    static String graph(JsonNode published) {
        return published.path("graph").asText();
    }

    JsonNode ok(String who, ObjectNode body) throws Exception {
        return F.read(F.query(mvc, who, body).andExpect(status().isOk()));
    }

    JsonNode refused(String who, ObjectNode body, int status) throws Exception {
        return F.read(F.query(mvc, who, body).andExpect(status().is(status)));
    }

    @Test
    void aShelfNarrowsTheReadersScopeToTheMembersTheySee() throws Exception {
        world();
        assertEquals(Set.of(graph(policy), graph(rules)), editions(ok("bea", F.body(ALL))), "without the Shelf, Bea's whole card");
        assertEquals(Set.of(graph(policy)), editions(ok("bea", F.body(ALL).put("shelf", shelf.toString()))),
                "Rules is not a member, Secret is a member Bea cannot see");
        assertEquals(Set.of(graph(policy), graph(secret)), editions(ok("wes", F.body(ALL).put("shelf", "urn:focus:" + shelf))));
        assertEquals(Set.of(graph(policy)), editions(ok("bea-bot", F.body(ALL).put("shelf", shelf.toString()))),
                "the agent meets Bea's card: the Vault member stays hidden");
    }

    @Test
    void theShelfMayBeNamedInGraphsAndInFrom() throws Exception {
        world();
        assertEquals(Set.of(graph(policy)), editions(ok("bea", F.body(ALL).put("graphs", "urn:focus:" + shelf))));
        assertEquals(Set.of(graph(policy)), editions(ok("bea", F.body("SELECT ?g ?s ?p ?o FROM NAMED <urn:focus:" + shelf + "> WHERE { GRAPH ?g { ?s ?p ?o } }"))));
        JsonNode ask = ok("bea", F.body("ASK FROM <urn:focus:" + shelf + "> WHERE { ?s ?p \"RULESCANARY\" }"));
        assertFalse(ask.path("boolean").asBoolean(), "a non-member's statements are not in the Shelf's default graph");
        assertEquals(Set.of(graph(policy)), editions(ok("bea", F.body("SELECT ?g ?s ?p ?o FROM NAMED <urn:focus:" + shelf
                + "> WHERE { GRAPH ?g { ?s ?p ?o } }").put("shelf", shelf.toString()))), "the same Shelf twice is the one Shelf");
        JsonNode two = refused("bea", F.body("SELECT ?s FROM <urn:focus:" + UUID.randomUUID() + "> WHERE { ?s ?p ?o }").put("shelf", shelf.toString()), 400);
        assertEquals("A query reads one shelf: name the same shelf in shelf, graphs and FROM.", two.path("detail").asText());
        JsonNode other = refused("bea", F.body("SELECT ?s FROM <urn:kg:x> WHERE { ?s ?p ?o }"), 400);
        assertEquals("FROM and FROM NAMED may name one shelf only, as urn:focus:<shelfId>: the scope decides the graphs.", other.path("detail").asText());
        refused("bea", F.body(ALL).put("shelf", "not-a-shelf"), 400);
    }

    @Test
    void aShelfTheReaderCannotSeeAnswersAsOneThatDoesNotExist() throws Exception {
        world();
        UUID missing = UUID.randomUUID();
        JsonNode hidden = refused("vic", F.body(ALL).put("shelf", shelf.toString()), 404);
        JsonNode absent = refused("vic", F.body(ALL).put("shelf", missing.toString()), 404);
        assertEquals("There is no shelf " + shelf + ".", hidden.path("detail").asText());
        assertEquals(absent.path("detail").asText().replace(missing.toString(), shelf.toString()), hidden.path("detail").asText());
        assertEquals(absent.path("code").asText(), hidden.path("code").asText());
        assertEquals("There is no shelf " + missing + ".", refused("bea", F.body(ALL).put("shelf", missing.toString()), 404).path("detail").asText());
        assertEquals(List.of("DENIED"), F.sql("SELECT DISTINCT outcome FROM suci.audit_log WHERE action = 'graph.query' AND principal_id = 'vic'"));
        assertTrue(Integer.parseInt(F.sql("SELECT count(*) FROM suci.audit_log WHERE action = 'shelf.resolve' AND principal_id = 'vic' AND outcome = 'DENIED'")
                .getFirst()) >= 2);
    }

    @Test
    void theGraphQueryAuditNamesTheShelf() throws Exception {
        world();
        ok("bea", F.body("SELECT ?s WHERE { ?s ?p ?o } LIMIT 1").put("shelf", shelf.toString()));
        assertTrue(F.sql("SELECT detail->>'shelf' FROM suci.audit_log WHERE action = 'graph.query' AND principal_id = 'bea' AND outcome = 'ALLOWED'")
                .contains(shelf.toString()));
    }

    // ---------------------------------------------------------------------------------------------------------------------------- facts

    JsonNode facts(String who, String query, int status) throws Exception {
        return F.json.readTree(mvc.perform(get("/api/v1/facts?" + query).header("Authorization", F.bearer(who))).andExpect(status().is(status))
                .andReturn().getResponse().getContentAsString());
    }

    static Set<String> cards(JsonNode answer) {
        Set<String> out = new HashSet<>();
        answer.path("facts").forEach(f -> out.add(f.path("cardId").asText()));
        return out;
    }

    @Test
    void factsOfAShelfAreTheFactsOfTheMembersTheReaderSees() throws Exception {
        world();
        String p = policy.path("cardId").asText(), r = rules.path("cardId").asText(), s = secret.path("cardId").asText();
        assertEquals(Set.of(p, r), cards(facts("bea", "limit=1000", 200)), "the facts read from every Edition published");
        assertEquals(Set.of(p), cards(facts("bea", "shelf=" + shelf, 200)));
        assertEquals(Set.of(p, s), cards(facts("wes", "shelf=urn:focus:" + shelf, 200)));
        assertEquals(Set.of(p), cards(facts("bea-bot", "shelf=" + shelf, 200)));
        UUID missing = UUID.randomUUID();
        JsonNode hidden = facts("vic", "shelf=" + shelf, 404), absent = facts("vic", "shelf=" + missing, 404);
        assertEquals(absent.path("detail").asText().replace(missing.toString(), shelf.toString()), hidden.path("detail").asText());
        facts("bea", "shelf=nope", 400);
    }

    // --------------------------------------------------------------------------------------------------------------------------- search

    JsonNode search(String who, ObjectNode body, int status) throws Exception {
        return F.json.readTree(mvc.perform(post("/api/v1/search").header("Authorization", F.bearer(who)).contentType(MediaType.APPLICATION_JSON)
                .content(body.toString())).andExpect(status().is(status)).andReturn().getResponse().getContentAsString());
    }

    static Set<String> volumes(JsonNode answer) {
        Set<String> out = new HashSet<>();
        answer.path("hits").forEach(h -> out.add(h.path("volume").asText()));
        return out;
    }

    @Test
    void searchOnAShelfReadsTheMembersTheReaderSees() throws Exception {
        world();
        ObjectNode q = F.json.createObjectNode().put("query", "large exposures document").set("modes", F.json.createArrayNode().add("lexical"));
        assertEquals(Set.of(POLICY, RULES), volumes(search("bea", q.deepCopy(), 200)));
        assertEquals(Set.of(POLICY), volumes(search("bea", q.deepCopy().put("shelf", shelf.toString()), 200)));
        assertEquals(Set.of(POLICY, SECRET), volumes(search("wes", q.deepCopy().put("shelf", "urn:focus:" + shelf), 200)));
        assertEquals(Set.of(POLICY), volumes(search("bea-bot", q.deepCopy().put("shelf", shelf.toString()), 200)));
        assertEquals(Set.of(), volumes(search("bea", q.deepCopy().put("shelf", shelf.toString()).put("under", RULES), 200)),
                "under and the Shelf both narrow");
        UUID missing = UUID.randomUUID();
        JsonNode hidden = search("vic", q.deepCopy().put("shelf", shelf.toString()), 404), absent = search("vic", q.deepCopy().put("shelf", missing.toString()), 404);
        assertEquals(absent.path("detail").asText().replace(missing.toString(), shelf.toString()), hidden.path("detail").asText());
        search("bea", q.deepCopy().put("shelf", "nope"), 400);
    }
}
