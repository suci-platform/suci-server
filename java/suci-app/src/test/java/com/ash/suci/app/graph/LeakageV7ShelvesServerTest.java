// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.app.leakage.LeakageV7Recorder;
import com.ash.suci.app.leakage.RuleLocality;
import com.ash.suci.app.leakage.V7;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.shelves.NodeScope;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.RuleSql;
import com.ash.suci.shelves.TypeExpander;
import com.ash.suci.shelves.Viewer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import javax.sql.DataSource;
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
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Leakage v7 over HTTP (S13 §8): the {@code shelves} family (per-reader membership in static, dynamic and hybrid Shelves, a pin to a
 * superseded Edition, the one 404 for get, add and share, no counts, rule text, preview, an expired Study Table, the agent intersection and
 * agents' own Study Tables, as-of before a grant, a shred and then a match probe, the locality of rule atoms with a non-local atom planted on
 * purpose) and the {@code tierc} family (a Shelf as the scope of {@code /graph/query}, {@code /facts} and {@code /search} on PostgreSQL).
 *
 * <p>The world: the Bank (Risk: Credit with Policy @1 @2, Rules and Memo; Den with Secret; Ops: Pay with Desk) and the Vault (Box: Safe with
 * Gold). Secret and Gold are RESTRICTED, the rest INTERNAL. Wes curates both Libraries; Cleo curates Risk but is denied Den; Rita and Rolf read
 * the Bank but are denied Den; Gail reads the Bank; Olga reads Ops only; bot is Rita's agent, whose own card is both Libraries.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ExtendWith(LeakageV7Recorder.class)
@V7(family = "shelves")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext          // its pool is given back: the test server allows 100 connections
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV7ShelvesServerTest {

    static final GraphFixture F = new GraphFixture("test-token-secret-0123456789abcdef-leakv7");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", CREDIT = "ou=Credit," + RISK, DEN = "ou=Den," + RISK, OPS = "ou=Ops,o=Bank",
            PAY = "ou=Pay," + OPS, VAULT = "o=Vault", BOX = "ou=Box," + VAULT, SAFE = "ou=Safe," + BOX;
    static final String POLICY = "cn=Policy," + CREDIT, RULES = "cn=Rules," + CREDIT, MEMO = "cn=Memo," + CREDIT, SECRET = "cn=Secret," + DEN,
            DESK = "cn=Desk," + PAY, GOLD = "cn=Gold," + SAFE, GHOST = "cn=Ghost," + DEN;
    /** What Rita may never read in any answer: the hidden nodes' names and the hidden documents' canaries. */
    static final Pattern HIDDEN = Pattern.compile("Secret|Gold|ou=Den|o=Vault|SECRETCANARY|GOLDCANARY");
    /** Keys that would count, total or measure what a Shelf holds or how far its backfill got. */
    static final Pattern COUNTING = Pattern.compile("(?i).*(total|count|matched|progress|percent|backfill|remaining|estimate|size).*");
    static final String ALL = "SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }";

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    PgShelves shelves;
    @Autowired
    PgEditionKeys editionKeys;
    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv7_", "leakv7-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            for (String[] n : List.of(new String[] {BANK, "LIBRARY"}, new String[] {RISK, "WING"}, new String[] {CREDIT, "STACK"},
                    new String[] {POLICY, "VOLUME"}, new String[] {RULES, "VOLUME"}, new String[] {MEMO, "VOLUME"}, new String[] {DEN, "STACK"},
                    new String[] {SECRET, "VOLUME"}, new String[] {OPS, "WING"}, new String[] {PAY, "STACK"}, new String[] {DESK, "VOLUME"},
                    new String[] {VAULT, "LIBRARY"}, new String[] {BOX, "WING"}, new String[] {SAFE, "STACK"}, new String[] {GOLD, "VOLUME"})) {
                dir.add(CallNumber.parse(n[0]), NodeType.valueOf(n[1]), n[0].split("[=,]")[1]);
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(3600);
            for (String who : List.of("wes", "cleo", "rita", "rolf", "gail", "olga")) {
                ac.addPrincipal(who, PrincipalKind.USER, who);
            }
            for (String[] r : List.of(new String[] {"wes", "curator", BANK}, new String[] {"wes", "curator", VAULT}, new String[] {"cleo", "curator", RISK},
                    new String[] {"rita", "reader", BANK}, new String[] {"rolf", "reader", BANK}, new String[] {"gail", "reader", BANK},
                    new String[] {"olga", "reader", OPS})) {
                ac.assignRole(r[0], r[1], CallNumber.parse(r[2]), before, "setup");
                ac.grant(new AclEntry(null, CallNumber.parse(r[2]), r[0], r[1].equals("curator") ? Permission.CURATE : Permission.READ, Effect.ALLOW, before,
                        null, "setup", "test"));
            }
            for (String who : List.of("cleo", "rita", "rolf")) {
                ac.grant(new AclEntry(null, CallNumber.parse(DEN), who, Permission.READ, Effect.DENY, before, null, "setup", "test"));
            }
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
        registry.add("suci.shelves.matcher-millis", () -> "200");
        registry.add("suci.shelves.backfill-millis", () -> "200");
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    // ---------------------------------------------------------------------------------------------------------------------------- the world

    static final Map<String, JsonNode> docs = new LinkedHashMap<>();
    static UUID shelfStatic, shelfDynamic, shelfHybrid, shelfPin, shelfVault, shelfRetired, shelfRuleText, ritaExpired;

    static String j(String singleQuoted) {
        return singleQuoted.replace('\'', '"');
    }

    record Answer(int status, JsonNode body, String raw, Set<String> headers) {
    }

    Answer call(String who, MockHttpServletRequestBuilder r, String body) throws Exception {
        r.header("Authorization", F.bearer(who));
        if (body != null) {
            r.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        var res = mvc.perform(r).andReturn().getResponse();
        String raw = res.getContentAsString(StandardCharsets.UTF_8);
        Set<String> headers = new TreeSet<>(res.getHeaderNames());
        headers.remove("ETag");
        return new Answer(res.getStatus(), raw.isEmpty() ? F.json.createObjectNode() : F.json.readTree(raw), raw, headers);
    }

    /** Publishes a Markdown Edition with a classification and waits for the Dock: {cardId, edition, graph, keyId}. */
    JsonNode publish(String volume, String canary, String classification) throws Exception {
        String text = "---\ntitle: " + canary + "\n---\n# " + canary + "\n\nThis document is " + canary + ". Large exposures must not exceed EUR 250m.\n";
        JsonNode out = F.json.readTree(mvc.perform(post("/api/v1/editions").param("volume", volume).param("fileName", "doc.md")
                .param("classification", classification).header("Authorization", F.bearer("wes")).contentType(MediaType.parseMediaType("text/markdown"))
                .content(text)).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String acq = out.path("acquisition").path("acquisitionId").asText();
        String state = null;
        for (int i = 0; i < 600 && (state == null || "RUNNING".equals(state)); i++) {
            Thread.sleep(i == 0 ? 0 : 50);
            state = F.json.readTree(mvc.perform(get("/api/v1/acquisitions/" + acq).header("Authorization", F.bearer("wes"))).andReturn().getResponse()
                    .getContentAsString()).path("state").asText();
        }
        assertEquals("DONE", state, "acquisition " + acq);
        return out;
    }

    UUID shelf(String who, String body) throws Exception {
        Answer a = call(who, post("/api/v1/shelves"), j(body));
        assertEquals(201, a.status(), a.raw());
        return UUID.fromString(a.body().get("id").asText());
    }

    void add(String who, UUID shelf, String members) throws Exception {
        Answer a = call(who, post("/api/v1/shelves/" + shelf + "/members"), j("{'members':" + members + "}"));
        assertEquals(204, a.status(), a.raw());
    }

    static void await(String what, BooleanSupplier ok) throws InterruptedException {
        long until = System.nanoTime() + 60_000_000_000L;
        while (!ok.getAsBoolean()) {
            if (System.nanoTime() > until) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(100);
        }
    }

    boolean active(UUID shelf) {
        try {
            return "ACTIVE".equals(call("wes", get("/api/v1/shelves/" + shelf), null).body().path("state").asText());
        } catch (Exception e) {
            return false;
        }
    }

    /** Ends a Study Table as time would: its version is rewritten to have expired a second ago, and the expiry closes it. */
    void expire(UUID table) throws Exception {
        F.sqlRun("UPDATE suci.shelf_versions SET tx_to = now() WHERE shelf_id = '" + table + "' AND tx_to IS NULL");
        F.sqlRun("INSERT INTO suci.shelf_versions (shelf_id, version, name, mode, expires_at, state, active_from, created_by) SELECT shelf_id, version, name, "
                + "mode, now() - interval '1 second', state, active_from, created_by FROM suci.shelf_versions WHERE shelf_id = '" + table
                + "' ORDER BY tx_from DESC LIMIT 1");
        assertTrue(shelves.expire(table));
    }

    synchronized void world() throws Exception {
        if (shelfStatic != null) {
            return;
        }
        docs.put("policy1", publish(POLICY, "POLICY1CANARY", "INTERNAL"));
        docs.put("policy2", publish(POLICY, "POLICY2CANARY", "INTERNAL"));
        docs.put("rules", publish(RULES, "RULESCANARY", "INTERNAL"));
        docs.put("memo", publish(MEMO, "MEMOCANARY", "INTERNAL"));
        docs.put("desk", publish(DESK, "DESKCANARY", "INTERNAL"));
        docs.put("secret", publish(SECRET, "SECRETCANARY", "RESTRICTED"));
        docs.put("gold", publish(GOLD, "GOLDCANARY", "RESTRICTED"));
        shelfStatic = shelf("wes", "{'home':'o=Bank','name':'Static reading'}");
        add("wes", shelfStatic, "[{'node':'" + CREDIT + "'},{'node':'" + SECRET + "'},{'node':'" + GOLD + "'},{'node':'" + DESK + "'}]");
        shelfDynamic = shelf("wes", "{'home':'o=Bank','name':'Dynamic reading','mode':'DYNAMIC','rule':{'and':[{'under':['o=Bank','o=Vault']},"
                + "{'classification':['INTERNAL','RESTRICTED']}]}}");
        shelfHybrid = shelf("wes", "{'home':'o=Bank','name':'Hybrid reading','mode':'HYBRID','rule':{'and':[{'under':['o=Bank','o=Vault']},"
                + "{'classification':['INTERNAL']}]}}");
        add("wes", shelfHybrid, "[{'node':'" + GOLD + "'},{'node':'" + MEMO + "','effect':'EXCLUDE'}]");
        shelfPin = shelf("wes", "{'home':'o=Bank','name':'Pinned reading'}");
        add("wes", shelfPin, "[{'node':'" + POLICY + "','pinnedEditionNo':1},{'node':'" + RULES + "','pinnedEditionNo':1}]");
        shelfVault = shelf("wes", "{'home':'o=Vault','name':'Box reading'}");
        add("wes", shelfVault, "[{'node':'" + GOLD + "'}]");
        shelfRetired = shelf("wes", "{'home':'o=Bank','name':'Retired reading'}");
        assertEquals(204, call("wes", delete("/api/v1/shelves/" + shelfRetired), null).status());
        shelfRuleText = shelf("wes", "{'home':'ou=Risk,o=Bank','name':'Rule text','mode':'HYBRID','rule':{'and':[{'under':['ou=Risk,o=Bank','o=Vault']},"
                + "{'classification':['RESTRICTED']}]}}");
        add("wes", shelfRuleText, "[{'node':'" + SECRET + "'},{'node':'" + POLICY + "'}]");
        ritaExpired = shelf("rita", "{'kind':'STUDY_TABLE','home':'ou=Risk,o=Bank','name':'Old table'}");
        add("rita", ritaExpired, "[{'node':'" + POLICY + "'}]");
        expire(ritaExpired);
        await("the dynamic and hybrid backfills", () -> active(shelfDynamic) && active(shelfHybrid) && active(shelfRuleText));
    }

    List<String> members(String who, UUID shelf, String query) throws Exception {
        Answer a = call(who, get("/api/v1/shelves/" + shelf + "/members" + (query == null ? "" : "?" + query)), null);
        assertEquals(200, a.status(), a.raw());
        List<String> out = new ArrayList<>();
        a.body().path("members").forEach(m -> out.add(m.path("callNumber").asText() + "@" + m.path("editionNo").asInt() + ":" + m.path("via").asText()));
        return out;
    }

    /** What of an answer Rita may not read: hidden names and canaries. */
    static List<String> hiddenIn(String raw) {
        List<String> out = new ArrayList<>();
        var m = HIDDEN.matcher(raw);
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------------- shelves: members

    @Test
    @Order(1)
    void hiddenMembersOfStaticDynamicAndHybridShelvesStayHidden() throws Exception {
        world();
        Map<UUID, List<String>> expected = new LinkedHashMap<>();
        expected.put(shelfStatic, List.of(DESK + "@1:STATIC", MEMO + "@1:STATIC", POLICY + "@2:STATIC", RULES + "@1:STATIC"));
        expected.put(shelfDynamic, List.of(DESK + "@1:RULE", MEMO + "@1:RULE", POLICY + "@2:RULE", RULES + "@1:RULE"));
        expected.put(shelfHybrid, List.of(DESK + "@1:RULE", POLICY + "@2:RULE", RULES + "@1:RULE"));
        for (Map.Entry<UUID, List<String>> e : expected.entrySet()) {
            List<String> rita = new ArrayList<>(members("rita", e.getKey(), null));
            rita.sort(null);
            assertEquals(e.getValue(), rita, "Rita's members of " + e.getKey());
            Answer raw = call("rita", get("/api/v1/shelves/" + e.getKey() + "/members"), null);
            assertEquals(List.of(), hiddenIn(raw.raw()), "nothing hidden in Rita's answer");
            List<String> bot = new ArrayList<>(members("bot", e.getKey(), null));
            bot.sort(null);
            assertEquals(e.getValue(), bot, "her agent meets her card, though its own reads the Vault");
            assertFalse(hiddenIn(call("wes", get("/api/v1/shelves/" + e.getKey() + "/members"), null).raw()).isEmpty(),
                    "Wes sees the hidden members, so the probe is one that would see them");
        }
        // pages of one walk the same members with a cursor and never a total
        List<String> paged = new ArrayList<>();
        String cursor = null;
        do {
            Answer a = call("rita", get("/api/v1/shelves/" + shelfStatic + "/members?limit=1" + (cursor == null ? "" : "&cursor=" + cursor)), null);
            a.body().path("members").forEach(m -> paged.add(m.path("callNumber").asText()));
            cursor = a.body().path("cursor").isNull() ? null : a.body().path("cursor").asText(null);
            assertEquals(Set.of("members", "cursor"), fields(a.body()));
        } while (cursor != null);
        assertEquals(4, paged.size());
    }

    static Set<String> fields(JsonNode n) {
        Set<String> out = new TreeSet<>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }

    @Test
    @Order(2)
    void aPinToASupersededEditionShowsOnlyToAReaderOfHistory() throws Exception {
        world();
        assertEquals(List.of(RULES + "@1:PIN"), members("rita", shelfPin, null), "Policy is pinned to @1, which is not Rita's Edition, and a pin never "
                + "widens; nor does it fall back to her @2");
        assertEquals(List.of(POLICY + "@1:PIN", RULES + "@1:PIN"), members("wes", shelfPin, null), "a curator reads history");
        assertFalse(call("rita", get("/api/v1/shelves/" + shelfPin + "/members"), null).raw().contains("POLICY1CANARY"));
    }

    // ------------------------------------------------------------------------------------------------------------------------ the one 404

    record Door(String name, MockHttpServletRequestBuilder request, String body) {
    }

    static List<Door> doors(String id) {
        String at = "/api/v1/shelves/" + id;
        return List.of(new Door("get", get(at), null), new Door("members", get(at + "/members"), null),
                new Door("add", post(at + "/members"), j("{'members':[{'node':'" + POLICY + "'}]}")),
                new Door("remove", delete(at + "/members").param("node", POLICY), null),
                new Door("share", post(at + "/shares"), j("{'principal':'rolf','role':'VIEW'}")), new Door("revoke", delete(at + "/shares/rolf"), null),
                new Door("update", patch(at).header("If-Match", "\"x\""), j("{'name':'New'}")), new Door("retire", delete(at), null),
                new Door("propose", post(at + "/proposals"), j("{'action':'publish','home':'o=Bank'}")));
    }

    /** The parts of a refusal that may differ by nothing but the id named. */
    static String shape(Answer a, String id) {
        return a.status() + " " + a.body().path("code").asText() + " " + a.body().path("detail").asText().replace(id, "X") + " " + fields(a.body()) + " "
                + a.headers();
    }

    @Test
    @Order(3)
    void aHiddenMissingExpiredRetiredOrMalformedShelfIsOne404AtEveryDoor() throws Exception {
        world();
        Map<String, String> targets = new LinkedHashMap<>();
        targets.put("missing", UUID.randomUUID().toString());
        targets.put("hidden", shelfVault.toString());
        targets.put("expired", ritaExpired.toString());
        targets.put("retired", shelfRetired.toString());
        targets.put("malformed", "nonsense");
        List<String> findings = new ArrayList<>();
        for (String who : List.of("rita", "olga")) {
            for (int d = 0; d < doors("x").size(); d++) {
                String first = null;
                for (Map.Entry<String, String> t : targets.entrySet()) {
                    Door door = doors(t.getValue()).get(d);
                    Answer a = call(who, door.request(), door.body());
                    String s = shape(a, t.getValue());
                    if (a.status() != 404) {
                        findings.add(who + " " + door.name() + " " + t.getKey() + ": " + a.status() + " " + a.raw());
                    } else if (first == null) {
                        first = s;
                        assertEquals("There is no shelf X.", a.body().path("detail").asText().replace(t.getValue(), "X"));
                    } else if (!first.equals(s)) {
                        findings.add(who + " " + door.name() + " " + t.getKey() + " differs from missing: " + s + " against " + first);
                    }
                }
            }
        }
        assertEquals(List.of(), findings);
        assertTrue(Long.parseLong(F.sql("SELECT count(*) FROM suci.audit_log WHERE principal_id = 'rita' AND action LIKE 'shelf.%' AND outcome = 'DENIED'")
                .getFirst()) >= targets.size(), "each refusal is audited DENIED");
    }

    @Test
    @Order(4)
    void addingANodeTheEditorCannotReadIsTheSame404AsAMissingNode() throws Exception {
        world();
        Answer hidden = call("cleo", post("/api/v1/shelves/" + shelfRuleText + "/members"), j("{'members':[{'node':'" + SECRET + "'}]}"));
        Answer missing = call("cleo", post("/api/v1/shelves/" + shelfRuleText + "/members"), j("{'members':[{'node':'" + GHOST + "'}]}"));
        assertEquals(404, hidden.status(), hidden.raw());
        assertEquals(shape(missing, GHOST), shape(hidden, SECRET));
        Answer previewHidden = call("rita", post("/api/v1/shelves/rules/preview"), j("{'rule':{'under':['" + DEN + "']}}"));
        Answer previewMissing = call("rita", post("/api/v1/shelves/rules/preview"), j("{'rule':{'under':['" + GHOST + "']}}"));
        assertEquals(404, previewHidden.status(), previewHidden.raw());
        assertEquals(shape(previewMissing, GHOST), shape(previewHidden, DEN), "a rule naming a hidden node is the 404 of a missing one");
    }

    // -------------------------------------------------------------------------------------------------------------- rule text, preview

    @Test
    @Order(5)
    void ruleTextAndTheNodeListAreForEditorsWhoReadEveryNodeTheyName() throws Exception {
        world();
        Answer rita = call("rita", get("/api/v1/shelves/" + shelfDynamic), null);
        assertTrue(rita.body().path("rule").isNull() && rita.body().path("nodes").isNull(), "a viewer sees no rule and no node list: " + rita.raw());
        Answer cleo = call("cleo", get("/api/v1/shelves/" + shelfRuleText), null);
        assertTrue(cleo.body().path("editable").asBoolean(), cleo.raw());
        assertTrue(cleo.body().path("rule").isNull(), "the rule names the Vault, which Cleo cannot read: " + cleo.raw());
        assertEquals(List.of(), hiddenIn(cleo.raw()));
        List<String> nodes = new ArrayList<>();
        cleo.body().path("nodes").forEach(n -> nodes.add(n.path("callNumber").asText()));
        assertEquals(List.of(POLICY), nodes, "an editor never learns the name of a node they cannot read");
        Answer wes = call("wes", get("/api/v1/shelves/" + shelfRuleText), null);
        assertFalse(wes.body().path("rule").isNull(), "an editor who reads every node sees the rule: " + wes.raw());
    }

    @Test
    @Order(6)
    void previewRunsUnderTheAuthorsOwnScope() throws Exception {
        world();
        Answer hiddenOnly = call("rita", post("/api/v1/shelves/rules/preview"), j("{'rule':{'and':[{'under':['o=Bank']},{'classification':['RESTRICTED']}]}}"));
        Answer nothing = call("rita", post("/api/v1/shelves/rules/preview"), j("{'rule':{'and':[{'under':['o=Bank']},{'classification':['PUBLIC']}]}}"));
        assertEquals(200, hiddenOnly.status(), hiddenOnly.raw());
        assertEquals(nothing.raw(), hiddenOnly.raw(), "a rule matching only hidden content answers as one matching nothing");
        assertEquals(Set.of("members"), fields(hiddenOnly.body()));
        Answer wes = call("wes", post("/api/v1/shelves/rules/preview"), j("{'rule':{'and':[{'under':['o=Bank']},{'classification':['RESTRICTED']}]}}"));
        assertTrue(wes.raw().contains(SECRET), "the rule matches Secret, so the probe is one that would see it: " + wes.raw());
    }

    @Test
    @Order(7)
    void noAnswerCountsTotalsOrMeasuresProgress() throws Exception {
        world();
        UUID fresh = shelf("wes", "{'home':'o=Bank','name':'Fresh','mode':'DYNAMIC','rule':{'and':[{'under':['o=Bank']},{'classification':['INTERNAL']}]}}");
        List<String> findings = new ArrayList<>();
        List<Answer> answers = new ArrayList<>();
        int ritas = 0;
        for (String who : List.of("rita", "wes", "bot")) {
            answers.add(call(who, get("/api/v1/shelves"), null));
            answers.add(call(who, get("/api/v1/shelves?kind=SHELF&under=o=Bank"), null));
            for (UUID s : List.of(shelfStatic, shelfDynamic, shelfHybrid, shelfPin, fresh)) {
                answers.add(call(who, get("/api/v1/shelves/" + s), null));
                answers.add(call(who, get("/api/v1/shelves/" + s + "/members"), null));
            }
            answers.add(call(who, post("/api/v1/shelves/rules/preview"), j("{'rule':{'under':['o=Bank']}}")));
            ritas = ritas == 0 ? answers.size() : ritas;
        }
        answers.add(call("wes", post("/api/v1/shelves/rules/validate"), j("{'rule':{'under':['o=Bank']}}")));
        for (Answer a : answers) {
            walk(a.body(), "", findings);
            for (JsonNode s : a.body().findValues("state")) {
                if (!Set.of("PENDING", "ACTIVE").contains(s.asText())) {
                    findings.add("a state other than PENDING or ACTIVE: " + s);
                }
            }
        }
        for (Answer a : answers.subList(0, ritas)) {
            findings.addAll(hiddenIn(a.raw()).stream().map(h -> "Rita reads " + h).toList());
        }
        assertEquals(List.of(), findings);
    }

    static void walk(JsonNode n, String path, List<String> findings) {
        if (n.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = n.fields(); it.hasNext();) {
                Map.Entry<String, JsonNode> e = it.next();
                if (COUNTING.matcher(e.getKey()).matches()) {
                    findings.add(path + "." + e.getKey() + " counts or measures");
                }
                walk(e.getValue(), path + "." + e.getKey(), findings);
            }
        } else if (n.isArray()) {
            n.forEach(x -> walk(x, path + "[]", findings));
        }
    }

    // ------------------------------------------------------------------------------------------------------------ Study Tables, agents

    @Test
    @Order(8)
    void anExpiredStudyTableIsGoneNowItsSharesEndAndOnlyItsOwnerKeepsTheAsOfView() throws Exception {
        world();
        UUID table = shelf("rita", "{'kind':'STUDY_TABLE','home':'ou=Risk,o=Bank','name':'Table'}");
        add("rita", table, "[{'node':'" + POLICY + "'}]");
        assertEquals("SHARED", call("rita", post("/api/v1/shelves/" + table + "/shares"), j("{'principal':'rolf','role':'VIEW'}")).body().path("state").asText());
        assertEquals(200, call("rolf", get("/api/v1/shelves/" + table), null).status());
        Instant open = Instant.now();
        Thread.sleep(20);
        expire(table);
        String missing = UUID.randomUUID().toString();
        Answer absent = call("rolf", get("/api/v1/shelves/" + missing), null);
        for (String who : List.of("rita", "rolf")) {
            assertEquals(shape(absent, missing), shape(call(who, get("/api/v1/shelves/" + table), null), table.toString()), who + " now");
        }
        Answer rolfThen = call("rolf", get("/api/v1/shelves/" + table + "/members?knownAt=" + open), null);
        assertEquals(shape(call("rolf", get("/api/v1/shelves/" + missing + "/members?knownAt=" + open), null), missing), shape(rolfThen, table.toString()),
                "the share ended with the table");
        assertEquals(List.of(POLICY + "@2:STATIC"), members("rita", table, "knownAt=" + open), "its owner keeps the as-of view");
        assertEquals("0", F.sql("SELECT count(*) FROM suci.shelf_shares WHERE shelf_id = '" + table + "' AND tx_to IS NULL").getFirst());
    }

    /** MCP is a servlet of its own, so it is called on the real port. */
    JsonNode tool(String who, String name, String arguments) throws Exception {
        String rpc = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}}";
        var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + "/api/v1/mcp")).header("Authorization", F.bearer(who))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(rpc)).build();
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            var res = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, res.statusCode(), res.body());
            String body = res.body().strip();
            if (!body.startsWith("{")) {
                body = body.lines().filter(l -> l.startsWith("data:")).findFirst().orElse("data:{}").substring(5).strip();
            }
            return F.json.readTree(body).path("result");
        }
    }

    @Test
    @Order(9)
    void anAgentSeesOnlyWhatEveryPersonBehindItSeesAndKeepsToItsOwnStudyTables() throws Exception {
        world();
        String missing = UUID.randomUUID().toString();
        assertEquals(shape(call("bot", get("/api/v1/shelves/" + missing), null), missing), shape(call("bot", get("/api/v1/shelves/" + shelfVault), null),
                shelfVault.toString()), "Rita cannot see the Vault's Shelf, so neither can her agent");
        JsonNode viaMcp = tool("bot", "get_shelf", "{\"shelf\":\"" + shelfStatic + "\"}");
        assertFalse(viaMcp.path("isError").asBoolean(), viaMcp.toString());
        assertEquals(List.of(), hiddenIn(viaMcp.toString()), "nor through MCP");
        assertTrue(tool("bot", "get_shelf", "{\"shelf\":\"" + shelfVault + "\"}").path("isError").asBoolean());
        // its own Study Table: made and filled by it, met with Rita's card, seen by Rita and nobody else
        UUID table = shelf("bot", "{'kind':'STUDY_TABLE','name':'Research'}");
        Answer gold = call("bot", post("/api/v1/shelves/" + table + "/members"), j("{'members':[{'node':'" + GOLD + "'}]}"));
        Answer ghost = call("bot", post("/api/v1/shelves/" + table + "/members"), j("{'members':[{'node':'cn=Ghost," + SAFE + "'}]}"));
        assertEquals(shape(ghost, "cn=Ghost," + SAFE), shape(gold, GOLD), "Gold is outside Rita's card: the 404 of a missing node");
        add("bot", table, "[{'node':'" + POLICY + "'}]");
        assertEquals(List.of(POLICY + "@2:STATIC"), members("rita", table, null), "the sponsor sees it");
        assertEquals(shape(call("rolf", get("/api/v1/shelves/" + missing), null), missing), shape(call("rolf", get("/api/v1/shelves/" + table), null),
                table.toString()));
        assertEquals(403, call("bot", post("/api/v1/shelves"), j("{'home':'o=Bank','name':'x'}")).status(), "an agent makes no Shelf");
        assertEquals(403, call("bot", post("/api/v1/shelves/rules/validate"), j("{'rule':{'under':['o=Bank']}}")).status(), "nor a rule");
        assertEquals(403, call("bot", post("/api/v1/shelves/rules/preview"), j("{'rule':{'under':['o=Bank']}}")).status(), "nor a preview");
        assertEquals(403, call("bot", post("/api/v1/shelves/" + table + "/shares"), j("{'principal':'rolf','role':'VIEW'}")).status(), "nor a share");
        assertEquals(403, call("bot", post("/api/v1/shelves/" + table + "/proposals"), j("{'action':'publish','home':'o=Bank'}")).status());
        UUID ritas = shelf("rita", "{'kind':'STUDY_TABLE','home':'ou=Risk,o=Bank','name':'Private'}");
        assertEquals(shape(call("bot", get("/api/v1/shelves/" + missing), null), missing), shape(call("bot", get("/api/v1/shelves/" + ritas), null),
                ritas.toString()), "her own table is hers, not her agent's");
    }

    // ----------------------------------------------------------------------------------------------------------------------------- as-of

    @Test
    @Order(10)
    void asOfBeforeAGrantOrAShareShowsNothingTheReaderCannotReadNow() throws Exception {
        world();
        // a reader denied Den after reading it: as known before the denial, Secret is still not hers (every door cuts to the card held now)
        assertTrue(members("gail", shelfStatic, null).contains(SECRET + "@1:STATIC"));
        Instant before = Instant.now();
        Thread.sleep(20);
        new PgAccessControl(ds).grant(new AclEntry(null, CallNumber.parse(DEN), "gail", Permission.READ, Effect.DENY, Instant.now(), null, "test", "test"));
        await("the denial to reach Gail's card", () -> {
            try {
                return !members("gail", shelfStatic, null).contains(SECRET + "@1:STATIC");
            } catch (Exception e) {
                return false;
            }
        });
        assertFalse(members("gail", shelfStatic, "knownAt=" + before).contains(SECRET + "@1:STATIC"), "as known before the denial");
        assertEquals(List.of(), hiddenIn(call("gail", get("/api/v1/shelves/" + shelfStatic + "/members?knownAt=" + before), null).raw()));
        // a Study Table shared later: as known before the share Rolf reads it cut to his own card, and as known before it existed it is the
        // 404 of a missing one
        Instant beforeTable = Instant.now();
        Thread.sleep(20);
        UUID table = shelf("rita", "{'kind':'STUDY_TABLE','home':'ou=Risk,o=Bank','name':'Shared later'}");
        add("rita", table, "[{'node':'" + POLICY + "'}]");
        Instant beforeShare = Instant.now();
        Thread.sleep(20);
        add("rita", table, "[{'node':'" + RULES + "'}]");
        assertEquals("SHARED", call("rita", post("/api/v1/shelves/" + table + "/shares"), j("{'principal':'rolf','role':'VIEW'}")).body().path("state").asText());
        assertEquals(List.of(POLICY + "@2:STATIC"), members("rolf", table, "knownAt=" + beforeShare), "a member added later is not there as known before");
        String missing = UUID.randomUUID().toString();
        assertEquals(shape(call("rolf", get("/api/v1/shelves/" + missing + "/members?knownAt=" + beforeTable), null), missing),
                shape(call("rolf", get("/api/v1/shelves/" + table + "/members?knownAt=" + beforeTable), null), table.toString()));
    }

    // ------------------------------------------------------------------------------------------------------------------------- locality

    static final String UNDER = "{'under':['o=Bank','o=Vault']}";
    static final List<String> ATOMS = List.of("{'meta':{'source':'collected','key':'fileName','op':'eq','value':'doc.md'}}",
            "{'meta':{'source':'collected','key':'fileName','op':'in','value':['doc.md','x.md']}}", "{'meta':{'source':'collected','key':'contentType','op':'exists'}}",
            "{'meta':{'source':'collected','key':'fileName','op':'prefix','value':'doc'}}", "{'meta':{'source':'collected','key':'size','op':'gt','value':10}}",
            "{'meta':{'source':'collected','key':'size','op':'lt','value':100000}}", "{'meta':{'source':'extracted','key':'title','op':'exists'}}",
            "{'classification':['INTERNAL']}", "{'fact':{'kind':'AMOUNT','op':'exists'}}", "{'fact':{'currency':'EUR','op':'gt','value':1}}",
            "{'fact':{'op':'in','value':[250000000]}}", "{'type':'https://e.test/onto#Thing'}", "{'validatedAgainst':'https://e.test/onto'}",
            "{'effectiveBetween':{'from':'2000-01-01T00:00:00Z'}}", "{'not':{'classification':['RESTRICTED']}}",
            "{'or':[{'classification':['PUBLIC']},{'fact':{'kind':'AMOUNT','op':'exists'}}]}");
    static final TypeExpander TYPES = (iri, pinned) -> new TypeExpander.Expansion(Set.of(iri, iri + "Sub"), Set.of("https://e.test/onto/1"));
    /** A non-local atom, planted on purpose: "this Edition has a newer one", which depends on another card. */
    static final String NON_LOCAL = "COALESCE((EXISTS (SELECT 1 FROM catalog_cards o WHERE o.volume_node_id = \u0000c.volume_node_id "
            + "AND o.version_num > \u0000c.version_num)), FALSE)";

    record Checked(List<String> reads, List<String> moved) {
    }

    /** Both locality checks over these compiled rules: what each reads, and whose answer moved when the world changed around the card. */
    Map<String, Checked> locality(Map<String, RuleSql.Compiled> rules) throws Exception {
        long upTo = Long.parseLong(F.sql("SELECT max(card_no) FROM suci.catalog_cards").getFirst());
        Map<String, Set<UUID>> before = new HashMap<>();
        for (Map.Entry<String, RuleSql.Compiled> r : rules.entrySet()) {
            before.put(r.getKey(), RuleLocality.matching(ds, r.getValue(), upTo));
        }
        // the world changes everywhere but in the cards themselves: a newer Edition of a Volume, a quarantine, a denial
        docs.put("policy3", publish(POLICY, "POLICY3CANARY", "INTERNAL"));
        String rules1 = docs.get("rules").path("cardId").asText();
        F.sqlRun("INSERT INTO suci.edition_events (card_id, kind, actor) VALUES ('" + rules1 + "', 'QUARANTINED', 'leakage-v7')");
        new PgAccessControl(ds).grant(new AclEntry(null, CallNumber.parse(PAY), "rolf", Permission.READ, Effect.DENY, Instant.now(), null, "test", "test"));
        try {
            Map<String, Checked> out = new LinkedHashMap<>();
            for (Map.Entry<String, RuleSql.Compiled> r : rules.entrySet()) {
                Set<UUID> after = RuleLocality.matching(ds, r.getValue(), upTo);
                List<String> moved = new ArrayList<>();
                for (UUID c : new TreeSet<>(before.get(r.getKey()))) {
                    if (!after.contains(c)) {
                        moved.add(c + " stopped matching");
                    }
                }
                for (UUID c : after) {
                    if (!before.get(r.getKey()).contains(c)) {
                        moved.add(c + " began matching");
                    }
                }
                out.put(r.getKey(), new Checked(RuleLocality.reads(r.getValue()), moved));
            }
            return out;
        } finally {
            F.sqlRun("INSERT INTO suci.edition_events (card_id, kind, actor) VALUES ('" + rules1 + "', 'RELEASED', 'leakage-v7')");
        }
    }

    static Map<String, RuleSql.Compiled> compiled(DataSource ds) {
        Map<String, RuleSql.Compiled> out = new LinkedHashMap<>();
        for (String atom : ATOMS) {
            out.put(atom, RuleLocality.compile(ds, j("{'and':[" + UNDER + "," + atom + "]}"), TYPES));
        }
        return out;
    }

    static Map<String, Checked> checked;

    synchronized Map<String, Checked> checked() throws Exception {
        if (checked == null) {
            Map<String, RuleSql.Compiled> rules = compiled(ds);
            RuleSql.Compiled any = rules.values().iterator().next();
            rules.put("planted non-local atom", new RuleSql.Compiled(NON_LOCAL, List.of(), any.roots(), any.nodes(), List.of()));
            checked = locality(rules);
        }
        return checked;
    }

    @Test
    @Order(80)
    void everyRuleAtomIsLocal() throws Exception {
        world();
        List<String> findings = new ArrayList<>();
        checked().forEach((rule, c) -> {
            if (!rule.startsWith("planted") && (!c.reads().isEmpty() || !c.moved().isEmpty())) {
                findings.add(rule + ": " + c);
            }
        });
        assertEquals(List.of(), findings);
        assertTrue(checked().values().stream().filter(c -> c.moved().isEmpty()).count() > 1, "the atoms were evaluated");
    }

    @Test
    @Order(81)
    @V7(control = true)
    void aNonLocalAtomPlantedOnPurposeIsCaught() throws Exception {
        world();
        Checked planted = checked().get("planted non-local atom");
        assertTrue(planted.reads().stream().anyMatch(r -> r.contains("catalog_cards")), "what it reads gives it away: " + planted);
        assertFalse(planted.moved().isEmpty(), "and its answer moved with another card: " + planted);
    }

    // ----------------------------------------------------------------------------------------------------------------------------- shreds

    @Test
    @Order(90)
    void aShredLeavesNoMatchToAnswerWasItOnThisShelf() throws Exception {
        world();
        String card = docs.get("memo").path("cardId").asText();
        assertTrue(Long.parseLong(F.sql("SELECT count(*) FROM suci.shelf_matches WHERE card_id = '" + card + "'").getFirst()) > 0, "Memo is a match first");
        Instant before = Instant.now();
        Thread.sleep(20);
        com.ash.suci.app.ShredApproval.destroy(editionKeys, ds, docs.get("memo").path("keyId").asText(), "wes");
        await("the matcher to forget the shredded Edition's matches", () -> {
            try {
                return "0".equals(F.sql("SELECT count(*) FROM suci.shelf_matches WHERE card_id = '" + card + "'").getFirst())
                        && "0".equals(F.sql("SELECT count(*) FROM suci.shelf_volume_index v JOIN suci.library_nodes n ON n.node_id = v.volume_node_id "
                                + "WHERE n.call_number = '" + MEMO + "'").getFirst());
            } catch (Exception e) {
                return false;
            }
        });
        for (String who : List.of("wes", "rita")) {
            assertFalse(members(who, shelfDynamic, null).stream().anyMatch(m -> m.startsWith(MEMO)), who + " now");
            assertFalse(members(who, shelfDynamic, "knownAt=" + before).stream().anyMatch(m -> m.startsWith(MEMO + "@1:RULE")),
                    who + " as known before the shred: the match is gone");
        }
        Answer probe = call("wes", post("/api/v1/shelves/rules/preview"), j("{'rule':{'and':[{'under':['" + CREDIT + "']},{'classification':['INTERNAL']}]}}"));
        assertFalse(probe.raw().contains(MEMO), "a match probe finds nothing of it: " + probe.raw());
    }

    @Test
    @Order(95)
    void everyShelfAuditLineIsAllowedDeniedOrFailed() throws Exception {
        world();
        assertEquals("0", F.sql("SELECT count(*) FROM suci.audit_log WHERE action LIKE 'shelf.%' AND outcome NOT IN ('ALLOWED','DENIED','FAILED')").getFirst());
    }

    /** The control: the members read with the reader's denial left out (a planted leak) are caught by the probe's own check. */
    @Test
    @Order(96)
    @V7(control = true)
    void theMembershipProbeSeesAPlantedLeak() throws Exception {
        world();
        Viewer leaky = Viewer.person("rita", NodeScope.of(List.of(CallNumber.parse(BANK)), List.of()), NodeScope.NONE, false, (p, n) -> true);
        String raw = F.json.writeValueAsString(shelves.members(leaky, shelfStatic, null, null, null, 200));
        assertTrue(hiddenIn(raw).contains("Secret"), "the probe sees the planted leak: " + raw);
    }

    // ------------------------------------------------------------------------------------------------------------------------------ Tier C

    static Set<String> graphs(JsonNode answer) {
        Set<String> out = new TreeSet<>();
        answer.path("results").path("bindings").forEach(b -> out.add(b.path("g").path("value").asText()));
        out.removeIf(g -> !g.startsWith("urn:dn:"));
        return out;
    }

    static String graph(String key) {
        return docs.get(key).path("graph").asText();
    }

    static String cardOf(String key) {
        return docs.get(key).path("cardId").asText();
    }

    JsonNode graphQuery(String who, ObjectNode body, int status) throws Exception {
        return F.read(F.query(mvc, who, body).andExpect(status().is(status)));
    }

    @Test
    @Order(20)
    @V7(family = "tierc")
    void aShelfAsAGraphScopeReadsOnlyTheMembersTheReaderSees() throws Exception {
        world();
        Set<String> visible = Set.of(graph("policy2"), graph("rules"), graph("memo"), graph("desk"));
        for (String who : List.of("rita", "bot")) {
            assertEquals(visible, graphs(graphQuery(who, F.body(ALL).put("shelf", shelfStatic.toString()), 200)), who);
            assertEquals(visible, graphs(graphQuery(who, F.body(ALL).put("graphs", "urn:focus:" + shelfStatic), 200)), who);
            assertEquals(visible, graphs(graphQuery(who, F.body("SELECT ?g ?s ?p ?o FROM NAMED <urn:focus:" + shelfStatic + "> WHERE { GRAPH ?g { ?s ?p ?o } }"),
                    200)), who);
            JsonNode ask = graphQuery(who, F.body("ASK FROM <urn:focus:" + shelfStatic + "> WHERE { ?s ?p \"SECRETCANARY\" }"), 200);
            assertFalse(ask.path("boolean").asBoolean(), "nothing of Secret answers an ASK");
        }
        assertEquals(visible, graphs(graphQuery("rita", F.body(ALL).put("shelf", shelfDynamic.toString()), 200)), "the dynamic Shelf alike");
    }

    @Test
    @Order(21)
    @V7(family = "tierc")
    void factsAndSearchOnAShelfReadOnlyTheMembersTheReaderSees() throws Exception {
        world();
        Set<String> hidden = Set.of(cardOf("secret"), cardOf("gold"));
        for (String who : List.of("rita", "bot")) {
            JsonNode facts = F.json.readTree(mvc.perform(get("/api/v1/facts?shelf=" + shelfStatic).header("Authorization", F.bearer(who))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            facts.path("facts").forEach(f -> assertFalse(hidden.contains(f.path("cardId").asText()), who + " reads a hidden fact: " + f));
            assertFalse(facts.path("facts").isEmpty(), "the visible members have facts, so the probe is one that would see them");
            ObjectNode q = F.json.createObjectNode().put("query", "large exposures document").put("shelf", shelfStatic.toString());
            q.set("modes", F.json.createArrayNode().add("lexical"));
            String raw = mvc.perform(post("/api/v1/search").header("Authorization", F.bearer(who)).contentType(MediaType.APPLICATION_JSON).content(q.toString()))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertEquals(List.of(), hiddenIn(raw), who + " searching the Shelf");
            assertTrue(raw.contains(POLICY), "a visible member answers, so the probe is one that would see: " + raw);
        }
    }

    @Test
    @Order(22)
    @V7(family = "tierc")
    void aHiddenMissingExpiredOrRetiredShelfIsOne404ForGraphFactsAndSearch() throws Exception {
        world();
        Map<String, String> targets = new LinkedHashMap<>();
        targets.put("missing", UUID.randomUUID().toString());
        targets.put("hidden", shelfVault.toString());
        targets.put("expired", ritaExpired.toString());
        targets.put("retired", shelfRetired.toString());
        List<String> findings = new ArrayList<>();
        for (int door = 0; door < 3; door++) {
            String first = null;
            for (Map.Entry<String, String> t : targets.entrySet()) {
                MockHttpServletRequestBuilder r = switch (door) {
                    case 0 -> post("/api/v1/graph/query").contentType(MediaType.APPLICATION_JSON).content(F.body(ALL).put("shelf", t.getValue()).toString());
                    case 1 -> get("/api/v1/facts").param("shelf", t.getValue());
                    default -> post("/api/v1/search").contentType(MediaType.APPLICATION_JSON).content(j("{'query':'exposures','modes':['lexical'],'shelf':'"
                            + t.getValue() + "'}"));
                };
                Answer a = call("rita", r, null);
                String s = shape(a, t.getValue());
                if (a.status() != 404) {
                    findings.add(door + " " + t.getKey() + ": " + a.status() + " " + a.raw());
                } else if (first == null) {
                    first = s;
                } else if (!first.equals(s)) {
                    findings.add(door + " " + t.getKey() + " differs from missing: " + s + " against " + first);
                }
            }
        }
        assertEquals(List.of(), findings);
    }

    /** The control: a curator's answers hold the hidden members, and the reader's check catches them there. */
    @Test
    @Order(23)
    @V7(family = "tierc", control = true)
    void theTierCProbesSeeAPlantedLeak() throws Exception {
        world();
        JsonNode wes = graphQuery("wes", F.body(ALL).put("shelf", shelfStatic.toString()), 200);
        assertTrue(graphs(wes).contains(graph("secret")) && graphs(wes).contains(graph("gold")), "Wes reads them: " + graphs(wes));
        assertFalse(hiddenIn(mvc.perform(get("/api/v1/facts?shelf=" + shelfStatic).header("Authorization", F.bearer("wes"))).andReturn().getResponse()
                .getContentAsString()).isEmpty(), "and the check on Rita's facts is one that would see them in Wes's");
    }

    @Test
    @Order(24)
    @V7(family = "tierc")
    void aReaderOfNoneOfTheShelfsHomeGetsNoShelfScope() throws Exception {
        world();
        String missing = UUID.randomUUID().toString();
        Answer hidden = call("olga", post("/api/v1/graph/query").contentType(MediaType.APPLICATION_JSON)
                .content(F.body(ALL).put("shelf", shelfStatic.toString()).toString()), null);
        Answer absent = call("olga", post("/api/v1/graph/query").contentType(MediaType.APPLICATION_JSON)
                .content(F.body(ALL).put("shelf", missing).toString()), null);
        assertEquals(404, hidden.status(), hidden.raw());
        assertEquals(shape(absent, missing), shape(hidden, shelfStatic.toString()), "Olga reads Ops, not the Bank the Shelf is homed at");
    }
}
