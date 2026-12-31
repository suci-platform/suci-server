// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.ash.suci.app.graph.GraphStores;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.ontology.OntologyBundle;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.PgPeople;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Leakage v8, the {@code timemachine} family (S14 §7): the canvas, the instants, the Edition door as of a time (review ruling 5), ticks and the
 * agent, over HTTP:
 * <ul>
 * <li>canvas {@code expand} and {@code neighbourhood} from a visible node towards a node off the Shelf and towards a hidden graph, now and as of
 * a time;</li>
 * <li>as of a time before a grant, after a revoke, across a quarantine and across a shred (the real saga), on Shelf members, search, the Edition
 * door (content, extracts, list), the graph node and ticks;</li>
 * <li>a hidden Edition on the Edition door as of a time, and now, is the 404 of a card that does not exist, word for word;</li>
 * <li>ticks for a Volume with held and hidden Editions: no mark for either, and a hidden Volume is the 404 of a missing one;</li>
 * <li>an agent on every new door: never more than its person, a hidden node the one 404;</li>
 * <li>the control: the same checks on a curator's answers, which hold the hidden names, must fire.</li>
 * </ul>
 *
 * <p>The world: Risk/Credit holds Pol (@1, @2), Gone (quarantined after t3), Shred (shredded after t3), Held (@1 published, @2 held by the SHACL
 * gate), Rules (not on the Shelf), and Den holds Hid (no reader may read Den). The Shelf (homed at Risk) holds Pol, Gone, Shred, Held and Hid.
 * A Domain KG names one hub from Pol, Rules, Hid and Gone, each with leaves of its own. Priya reads Risk throughout; Lena is granted Risk after
 * t3; Rex read Risk until after t3; bot is Priya's agent and holds reader on the whole Bank.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(LeakageV8Recorder.class)
@V8(family = "timemachine")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV8TimeMachineServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv8-timemachine");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", CREDIT = "ou=Credit," + RISK, DEN = "ou=Den," + RISK, VAULT = "o=Vault",
            BOX = "ou=Box," + VAULT, SAFE = "ou=Safe," + BOX;
    static final String POL = "cn=Pol," + CREDIT, GONE = "cn=Gone," + CREDIT, SHRED = "cn=Shred," + CREDIT, HELD = "cn=Held," + CREDIT,
            RULES = "cn=Rules," + CREDIT, HID = "cn=Hid," + DEN, GOLD = "cn=Gold," + SAFE, GHOST = "cn=Ghost," + CREDIT;
    static final String HUB = "urn:x:hub", MID = "urn:x:mid", LEAF = "urn:x:leaf", LINK = "urn:x:link", ONT = "https://ns.test.example/tm";
    /** What Priya may never meet on the Shelf's canvas: off the Shelf (Rules), hidden (Hid), withdrawn (Gone), shredded. */
    static final List<String> OFF_SHELF = List.of("urn:x:offshelf-leaf", "urn:x:offshelf-far", "RULESCANARY");
    static final List<String> HIDDEN = List.of("urn:x:hidden-leaf", "urn:x:hidden-far", "HIDCANARY", "cn=Hid", "GOLDCANARY", "cn=Gold");
    static final List<String> GONE_NAMES = List.of("urn:x:gone-leaf", "GONECANARY");
    static final List<String> SHRED_NAMES = List.of("urn:x:shred-leaf", "SHREDCANARY");

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    GraphStores stores;
    @Autowired
    PgEditionKeys editionKeys;

    static UUID rexRole;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv8tm_", "leakv8-tm-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            for (String[] n : List.of(new String[] {BANK, "LIBRARY"}, new String[] {RISK, "WING"}, new String[] {CREDIT, "STACK"},
                    new String[] {POL, "VOLUME"}, new String[] {GONE, "VOLUME"}, new String[] {SHRED, "VOLUME"}, new String[] {HELD, "VOLUME"},
                    new String[] {RULES, "VOLUME"}, new String[] {DEN, "STACK"}, new String[] {HID, "VOLUME"}, new String[] {VAULT, "LIBRARY"},
                    new String[] {BOX, "WING"}, new String[] {SAFE, "STACK"}, new String[] {GOLD, "VOLUME"})) {
                dir.add(CallNumber.parse(n[0]), NodeType.valueOf(n[1]), n[0].split("[=,]")[1]);
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(3600);
            for (String who : List.of("wes", "cara", "root", "priya", "lena", "rex")) {
                ac.addPrincipal(who, PrincipalKind.USER, who);
            }
            ac.assignRole("wes", "writer", CallNumber.parse(BANK), before, "setup");
            ac.assignRole("wes", "writer", CallNumber.parse(VAULT), before, "setup");
            ac.assignRole("root", "admin", CallNumber.parse(BANK), before, "setup");
            ac.assignRole("cara", "curator", CallNumber.parse(BANK), before, "setup");
            ac.assignRole("cara", "curator", CallNumber.parse(VAULT), before, "setup");
            ac.assignRole("priya", "reader", CallNumber.parse(RISK), before, "setup");
            rexRole = ac.assignRole("rex", "reader", CallNumber.parse(RISK), before, "setup").id();
            for (String who : List.of("priya", "lena", "rex")) {
                ac.grant(new AclEntry(null, CallNumber.parse(DEN), who, Permission.READ, Effect.DENY, before, null, "setup", "leakage v8"));
            }
            new PgPeople(ds).add("bot", "AGENT", "Priya's assistant", null, "priya");
            ac.assignRole("bot", "reader", CallNumber.parse(BANK), before, "setup");
            V8Fixture.kg(ds, "tm", BANK, ONT);
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    // ------------------------------------------------------------------------------------------------------------------------------ world

    static final Map<String, JsonNode> docs = new LinkedHashMap<>();
    static UUID shelf, shelfVault;
    /** After Pol @1; after everything was published and the Shelf made (before the quarantine, the shred, the grant and the revoke). */
    static String t1, t3;

    String dbNow() throws Exception {
        return V8Fixture.one(ds, "SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')");
    }

    static String card(String doc) {
        return docs.get(doc).path("cardId").asText();
    }

    static String graphOf(String doc) {
        return docs.get(doc).path("graph").asText();
    }

    UUID makeShelf(String home, String name, String... members) throws Exception {
        V8Fixture.Answer a = F.call(mvc, "cara", post("/api/v1/shelves"), "{\"home\":\"" + home + "\",\"name\":\"" + name + "\"}");
        assertEquals(201, a.status(), a.raw());
        UUID id = UUID.fromString(a.body().get("id").asText());
        StringBuilder m = new StringBuilder("[");
        for (String v : members) {
            m.append(m.length() > 1 ? "," : "").append("{\"node\":\"").append(v).append("\"}");
        }
        assertEquals(204, F.call(mvc, "cara", post("/api/v1/shelves/" + id + "/members"), "{\"members\":" + m + "]}").status());
        return id;
    }

    /** Binds an ontology at Held that has no class Spaceship, so an Edition of type Spaceship is held by the SHACL gate. */
    void holdAtHeld() throws Exception {
        String ont = ONT + "-held", ontV = ont + "/1";
        String owl = "<" + ont + "> a <http://www.w3.org/2002/07/owl#Ontology> ; <http://www.w3.org/2002/07/owl#versionIRI> <" + ontV + "> .";
        String shacl = "<urn:test:tm-shape> a <http://www.w3.org/ns/shacl#NodeShape> .", linkml = "id: " + ont;
        ObjectNode bundle = F.json.createObjectNode().put("format", "suci-ontology-bundle/1").put("ontologyIri", ont).put("versionIri", ontV)
                .put("version", "1").put("title", "Held").put("linkml", linkml).put("owl", owl).put("shacl", shacl);
        bundle.putObject("sha256").put("linkml", OntologyBundle.sha256(linkml)).put("owl", OntologyBundle.sha256(owl)).put("shacl", OntologyBundle.sha256(shacl));
        assertEquals(201, F.call(mvc, "root", post("/api/v1/ontologies"), bundle.toString()).status());
        assertEquals(200, F.call(mvc, "root", put("/api/v1/stacks/ontologies"), "{\"at\":\"" + HELD + "\",\"ontologyIri\":\"" + ont + "\",\"versionIri\":\""
                + ontV + "\"}").status());
    }

    synchronized void world() throws Exception {
        if (shelf != null) {
            return;
        }
        docs.put("pol1", F.publish(mvc, "wes", POL, V8Fixture.doc("Pol", "Pol says POLONECANARY about exposures."), null, null));
        Thread.sleep(5);
        t1 = dbNow();
        Thread.sleep(5);
        docs.put("pol2", F.publish(mvc, "wes", POL, V8Fixture.doc("Pol", "Pol says POLTWOCANARY about exposures."), null, null));
        docs.put("gone", F.publish(mvc, "wes", GONE, V8Fixture.doc("Gone", "Gone says GONECANARY about exposures."), null, null));
        docs.put("shred", F.publish(mvc, "wes", SHRED, V8Fixture.doc("Shred", "Shred says SHREDCANARY about exposures."), null, null));
        docs.put("rules", F.publish(mvc, "wes", RULES, V8Fixture.doc("Rules", "Rules says RULESCANARY about exposures."), null, null));
        docs.put("hid", F.publish(mvc, "wes", HID, V8Fixture.doc("Hid", "Hid says HIDCANARY about exposures."), null, null));
        docs.put("gold", F.publish(mvc, "wes", GOLD, V8Fixture.doc("Gold", "Gold says GOLDCANARY about exposures."), null, null));
        docs.put("held1", F.publish(mvc, "wes", HELD, V8Fixture.doc("Held", "Held says HELDONECANARY about exposures."), null, null));
        holdAtHeld();
        docs.put("held2", F.publish(mvc, "wes", HELD, V8Fixture.doc("Held", "Held says HELDTWOCANARY about exposures.").replace("---\ntitle:",
                "---\ntype: Spaceship\ntitle:"), null, null, "HELD"));
        V8Fixture.slice(ds, stores, "tm", card("pol2"), List.of(new String[] {HUB, LEAF, "urn:x:pol-leaf"}, new String[] {HUB, LINK, MID}));
        V8Fixture.slice(ds, stores, "tm", card("rules"), List.of(new String[] {HUB, LEAF, "urn:x:offshelf-leaf"}, new String[] {MID, LINK, "urn:x:offshelf-far"}));
        V8Fixture.slice(ds, stores, "tm", card("hid"), List.of(new String[] {HUB, LEAF, "urn:x:hidden-leaf"}, new String[] {MID, LINK, "urn:x:hidden-far"}));
        V8Fixture.slice(ds, stores, "tm", card("gone"), List.<String[]>of(new String[] {HUB, LEAF, "urn:x:gone-leaf"}));
        V8Fixture.slice(ds, stores, "tm", card("shred"), List.<String[]>of(new String[] {HUB, LEAF, "urn:x:shred-leaf"}));
        shelf = makeShelf(RISK, "Time machine", POL, GONE, SHRED, HELD, HID);
        shelfVault = makeShelf(VAULT, "Vault reading", GOLD);
        Thread.sleep(5);
        t3 = dbNow();
        Thread.sleep(5);
        // since t3: Gone quarantined, Shred shredded through the saga, Lena granted, Rex revoked
        V8Fixture.exec(ds, "INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card("gone") + "', 'QUARANTINED', 'test')");
        com.ash.suci.app.ShredApproval.destroy(editionKeys, ds, docs.get("shred").path("keyId").asText(), "cara");   // S17 review L13: a key.shred needs three people
        PgAccessControl ac = new PgAccessControl(ds);
        ac.assignRole("lena", "reader", CallNumber.parse(RISK), Instant.now(), "setup");
        ac.endRole(rexRole, null, "setup");
    }

    // ------------------------------------------------------------------------------------------------------------------------------ doors

    V8Fixture.Answer get(String who, String path, String... params) throws Exception {
        MockHttpServletRequestBuilder r = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path);
        for (int i = 0; i + 1 < params.length; i += 2) {
            if (params[i + 1] != null) {
                r = r.param(params[i], params[i + 1]);
            }
        }
        return F.call(mvc, who, r, null);
    }

    V8Fixture.Answer node(String who, String iri, String at, Object shelfId) throws Exception {
        return get(who, "/api/v1/graph/node", "iri", iri, "validAt", at, "knownAt", at, "shelf", shelfId == null ? null : shelfId.toString());
    }

    V8Fixture.Answer neighbourhood(String who, String iri, String at, Object shelfId) throws Exception {
        return get(who, "/api/v1/graph/neighbourhood", "iri", iri, "hops", "2", "validAt", at, "knownAt", at, "shelf",
                shelfId == null ? null : shelfId.toString());
    }

    V8Fixture.Answer expand(String who, String iri, String at, Object shelfId) throws Exception {
        return get(who, "/api/v1/graph/expand", "iri", iri, "group", "untyped", "validAt", at, "knownAt", at, "shelf",
                shelfId == null ? null : shelfId.toString());
    }

    V8Fixture.Answer members(String who, Object shelfId, String at) throws Exception {
        return get(who, "/api/v1/shelves/" + shelfId + "/members", "validAt", at, "knownAt", at);
    }

    V8Fixture.Answer search(String who, String query, Object shelfId, String at) throws Exception {
        ObjectNode body = F.json.createObjectNode().put("query", query);
        if (shelfId != null) {
            body.put("shelf", shelfId.toString());
        }
        if (at != null) {
            body.put("validAt", at).put("knownAt", at);
        }
        return F.call(mvc, who, post("/api/v1/search").contentType(MediaType.APPLICATION_JSON), body.toString());
    }

    V8Fixture.Answer content(String who, String cardId, String at) throws Exception {
        return get(who, "/api/v1/editions/" + cardId + "/content", "validAt", at, "knownAt", at);
    }

    V8Fixture.Answer extracts(String who, String cardId, String at) throws Exception {
        return get(who, "/api/v1/editions/" + cardId + "/extracts", "validAt", at, "knownAt", at);
    }

    V8Fixture.Answer editions(String who, String volume, String at) throws Exception {
        return get(who, "/api/v1/editions", "volume", volume, "validAt", at, "knownAt", at);
    }

    V8Fixture.Answer ticks(String who, String volume) throws Exception {
        return get(who, "/api/v1/stacks/" + volume + "/ticks");
    }

    /** The names of {@code names} an answer holds. */
    static List<String> holds(V8Fixture.Answer a, List<String> names) {
        List<String> out = new ArrayList<>();
        for (String n : names) {
            if (a.raw().contains(n)) {
                out.add(n);
            }
        }
        return out;
    }

    /** A finding unless {@code a} is the 404 that {@code missing} (naming {@code missingId}) is, word for word, with ids taken out. */
    static void sameAsMissing(List<String> findings, String what, V8Fixture.Answer a, String id, V8Fixture.Answer missing, String missingId) {
        if (a.status() != 404) {
            findings.add(what + ": " + a.status() + " " + a.raw());
        } else if (!V8Fixture.shape(a, id).equals(V8Fixture.shape(missing, missingId))) {
            findings.add(what + ": " + V8Fixture.shape(a, id) + " against the missing one's " + V8Fixture.shape(missing, missingId));
        }
    }

    // ---------------------------------------------------------------------------------------------------------------------------- probes

    @Test
    @Order(1)
    void theCanvasNeverWalksOffTheShelfNorIntoAHiddenGraph() throws Exception {
        world();
        List<String> findings = new ArrayList<>();
        for (String at : new String[] {null, t3}) {
            String when = at == null ? "now" : "as of t3";
            for (String door : List.of("neighbourhood", "expand")) {
                V8Fixture.Answer on = door.equals("expand") ? expand("priya", HUB, at, shelf) : neighbourhood("priya", HUB, at, shelf);
                if (on.status() != 200 || !on.raw().contains("urn:x:pol-leaf")) {
                    findings.add(door + " " + when + " on the Shelf does not show the visible leaf: " + on.status() + " " + on.raw());
                }
                List<String> bad = new ArrayList<>(holds(on, OFF_SHELF));
                bad.addAll(holds(on, HIDDEN));
                bad.addAll(holds(on, GONE_NAMES));
                bad.addAll(holds(on, SHRED_NAMES));
                if (!bad.isEmpty()) {
                    findings.add(door + " " + when + " on the Shelf holds " + bad);
                }
                V8Fixture.Answer scope = door.equals("expand") ? expand("priya", HUB, at, null) : neighbourhood("priya", HUB, at, null);
                List<String> hidden = new ArrayList<>(holds(scope, HIDDEN));
                hidden.addAll(holds(scope, GONE_NAMES));
                hidden.addAll(holds(scope, SHRED_NAMES));
                if (!hidden.isEmpty()) {
                    findings.add(door + " " + when + " in the reader's scope holds " + hidden);
                }
            }
            // towards the nodes themselves: off the Shelf, and only in a hidden graph, each the 404 of a node that does not exist
            for (String[] t : List.of(new String[] {"urn:x:offshelf-far", "on"}, new String[] {"urn:x:hidden-far", "on"}, new String[] {"urn:x:hidden-far", "off"},
                    new String[] {"urn:x:hidden-leaf", "off"})) {
                UUID s = t[1].equals("on") ? shelf : null;
                String missing = "urn:x:nothing-here";
                sameAsMissing(findings, "node " + t[0] + " " + when + (s == null ? "" : " on the Shelf"), node("priya", t[0], at, s), t[0],
                        node("priya", missing, at, s), missing);
                sameAsMissing(findings, "neighbourhood " + t[0] + " " + when + (s == null ? "" : " on the Shelf"), neighbourhood("priya", t[0], at, s), t[0],
                        neighbourhood("priya", missing, at, s), missing);
                sameAsMissing(findings, "expand " + t[0] + " " + when + (s == null ? "" : " on the Shelf"), expand("priya", t[0], at, s), t[0],
                        expand("priya", missing, at, s), missing);
            }
        }
        assertEquals(List.of(), findings);
        assertTrue(neighbourhood("priya", HUB, null, null).raw().contains("urn:x:offshelf-leaf"),
                "off the Shelf, Rules' leaf is in Priya's scope, so the Shelf check is one that would see it");
    }

    @Test
    @Order(2)
    void asOfBeforeAGrantShowsNothingTheReaderCouldNotThenRead() throws Exception {
        world();
        List<String> findings = new ArrayList<>();
        V8Fixture.Answer m = members("lena", shelf, t3);
        if (m.status() != 200 || m.body().path("members").size() != 0) {
            findings.add("members as of t3: " + m.raw());
        }
        V8Fixture.Answer s = search("lena", "polonecanary poltwocanary exposures", shelf, t3);
        if (s.status() != 200 || s.body().path("hits").size() != 0) {
            findings.add("search on the Shelf as of t3: " + s.raw());
        }
        String missingCard = UUID.randomUUID().toString();
        sameAsMissing(findings, "content of Pol @2 as of t3", content("lena", card("pol2"), t3), card("pol2"), content("lena", missingCard, t3), missingCard);
        sameAsMissing(findings, "extracts of Pol @2 as of t3", extracts("lena", card("pol2"), t3), card("pol2"), extracts("lena", missingCard, t3), missingCard);
        V8Fixture.Answer list = editions("lena", POL, t3);
        if (list.status() != 200 || list.body().size() != 0) {
            findings.add("the Edition list of Pol as of t3: " + list.raw());
        }
        String ghost = "urn:dn:" + GHOST + "@1";
        sameAsMissing(findings, "graph node of Pol @2 as of t3", node("lena", graphOf("pol2"), t3, null), graphOf("pol2"), node("lena", ghost, t3, null), ghost);
        V8Fixture.Answer canvas = neighbourhood("lena", HUB, t3, null);
        if (canvas.raw().contains("urn:x:pol-leaf")) {
            findings.add("the canvas as of t3 shows Pol's leaf: " + canvas.raw());
        }
        V8Fixture.Answer marks = ticks("lena", POL);
        if (marks.status() != 200 || marks.body().path("marks").size() != 0) {
            findings.add("ticks: a mark for an Edition she could not see then: " + marks.raw());
        }
        assertEquals(List.of(), findings);
        assertFalse(members("lena", shelf, null).body().path("members").isEmpty(), "granted now, she reads the Shelf now");
    }

    @Test
    @Order(3)
    void asOfAfterARevokeIsTheOne404Everywhere() throws Exception {
        world();
        List<String> findings = new ArrayList<>();
        UUID missing = UUID.randomUUID();
        for (String at : new String[] {null, t1, t3}) {
            String when = at == null ? "now" : at.equals(t1) ? "as of t1" : "as of t3";
            sameAsMissing(findings, "members " + when, members("rex", shelf, at), shelf.toString(), members("rex", missing, at), missing.toString());
            sameAsMissing(findings, "search on the Shelf " + when, search("rex", "exposures", shelf, at), shelf.toString(), search("rex", "exposures", missing, at),
                    missing.toString());
            String missingCard = UUID.randomUUID().toString();
            String pol = at != null && at.equals(t1) ? card("pol1") : card("pol2");
            sameAsMissing(findings, "content " + when, content("rex", pol, at), pol, content("rex", missingCard, at), missingCard);
            String ghost = "urn:dn:" + GHOST + "@1", g = at != null && at.equals(t1) ? graphOf("pol1") : graphOf("pol2");
            sameAsMissing(findings, "graph node " + when, node("rex", g, at, null), g, node("rex", ghost, at, null), ghost);
            V8Fixture.Answer s = search("rex", "polonecanary poltwocanary exposures", null, at);
            if (!holds(s, List.of("POLONECANARY", "POLTWOCANARY", "cn=Pol")).isEmpty()) {
                findings.add("search " + when + " by scrubbing back: " + s.raw());
            }
        }
        sameAsMissing(findings, "ticks", ticks("rex", POL), POL, ticks("rex", GHOST), GHOST);
        assertEquals(List.of(), findings);
    }

    @Test
    @Order(4)
    void asOfAcrossAQuarantineTheWithdrawnEditionStaysHidden() throws Exception {
        world();
        assertEquals(List.of(), across("gone", GONE, GONE_NAMES));
    }

    @Test
    @Order(5)
    void asOfAcrossAShredTheShreddedEditionStaysHidden() throws Exception {
        world();
        assertEquals("true", V8Fixture.one(ds, "SELECT EXISTS (SELECT 1 FROM edition_events WHERE card_id = '" + card("shred") + "' AND kind = 'SHREDDED')::text"),
                "the saga recorded the shred");
        assertEquals(List.of(), across("shred", SHRED, SHRED_NAMES));
    }

    /** Priya, as of t3 (when {@code doc} was visible) and now: members, search, the Edition door, the graph node, the canvas and ticks. */
    List<String> across(String doc, String volume, List<String> names) throws Exception {
        List<String> findings = new ArrayList<>();
        String id = card(doc), g = graphOf(doc), missingCard = UUID.randomUUID().toString(), ghost = "urn:dn:" + GHOST + "@1";
        for (String at : new String[] {t3, null}) {
            String when = at == null ? "now" : "as of t3";
            V8Fixture.Answer m = members("priya", shelf, at);
            if (m.status() != 200 || m.raw().contains(volume) || m.raw().contains(id)) {
                findings.add("members " + when + ": " + m.raw());
            }
            for (UUID s : new UUID[] {shelf, null}) {
                V8Fixture.Answer hits = search("priya", names.getLast().toLowerCase() + " exposures", s, at);
                if (!holds(hits, names).isEmpty() || hits.raw().contains(id)) {
                    findings.add("search " + when + (s == null ? "" : " on the Shelf") + ": " + hits.raw());
                }
            }
            sameAsMissing(findings, "content " + when, content("priya", id, at), id, content("priya", missingCard, at), missingCard);
            sameAsMissing(findings, "extracts " + when, extracts("priya", id, at), id, extracts("priya", missingCard, at), missingCard);
            V8Fixture.Answer list = editions("priya", volume, at);
            if (list.status() != 200 || list.raw().contains(id)) {
                findings.add("the Edition list " + when + ": " + list.raw());
            }
            sameAsMissing(findings, "graph node " + when, node("priya", g, at, null), g, node("priya", ghost, at, null), ghost);
            sameAsMissing(findings, "graph node on the Shelf " + when, node("priya", g, at, shelf), g, node("priya", ghost, at, shelf), ghost);
            V8Fixture.Answer canvas = expand("priya", HUB, at, shelf);
            if (!holds(canvas, names).isEmpty()) {
                findings.add("expand " + when + ": " + canvas.raw());
            }
        }
        V8Fixture.Answer marks = ticks("priya", volume);
        if (marks.status() != 200 || marks.body().path("marks").size() != 0) {
            findings.add("ticks: a mark at some instant: " + marks.raw());
        }
        return findings;
    }

    @Test
    @Order(6)
    void ticksForAVolumeWithHeldAndHiddenEditionsMarkNeither() throws Exception {
        world();
        List<String> findings = new ArrayList<>();
        V8Fixture.Answer held = ticks("priya", HELD);
        List<Integer> versions = new ArrayList<>();
        held.body().path("marks").forEach(m -> versions.add(m.path("version").asInt()));
        if (held.status() != 200 || !versions.equals(List.of(1))) {
            findings.add("Held: a mark for the held @2, or none for @1: " + held.raw());
        }
        V8Fixture.Answer pol = ticks("priya", POL);
        if (pol.body().path("marks").size() != 2) {
            findings.add("Pol: " + pol.raw());
        }
        for (String withdrawn : List.of(GONE, SHRED)) {
            V8Fixture.Answer w = ticks("priya", withdrawn);
            if (w.status() != 200 || w.body().path("marks").size() != 0) {
                findings.add(withdrawn + ": " + w.raw());
            }
        }
        V8Fixture.Answer ghost = ticks("priya", GHOST);
        for (String hidden : List.of(HID, GOLD)) {
            sameAsMissing(findings, "ticks of " + hidden, ticks("priya", hidden), hidden, ghost, GHOST);
            sameAsMissing(findings, "ticks of " + hidden + " for the agent", ticks("bot", hidden), hidden, ticks("bot", GHOST), GHOST);
        }
        sameAsMissing(findings, "ticks of a Stack", ticks("priya", CREDIT), CREDIT, ghost, GHOST);
        assertEquals(List.of(), findings);
        assertEquals(List.of("ALLOWED", "DENIED"), V8Fixture.sql(ds, "SELECT DISTINCT outcome FROM audit_log WHERE action = 'stacks.ticks' ORDER BY 1"));
    }

    @Test
    @Order(7)
    void aHiddenEditionOnTheEditionDoorIsTheOne404NowAndAsOfATime() throws Exception {
        world();
        List<String> findings = new ArrayList<>();
        Map<String, String[]> hidden = new LinkedHashMap<>();
        hidden.put("Hid @1 (hidden volume)", new String[] {card("hid"), null, t1, t3});
        hidden.put("Gold @1 (another Library)", new String[] {card("gold"), null, t3});
        hidden.put("Gone @1 (quarantined since)", new String[] {card("gone"), null, t3});
        hidden.put("Shred @1 (shredded since)", new String[] {card("shred"), null, t3});
        hidden.put("Held @2 (held)", new String[] {card("held2"), null, t3});
        hidden.put("Pol @2 at t1 (not yet)", new String[] {card("pol2"), t1});
        hidden.put("Pol @1 now (superseded)", new String[] {card("pol1"), null});
        for (Map.Entry<String, String[]> e : hidden.entrySet()) {
            String id = e.getValue()[0];
            for (int i = 1; i < e.getValue().length; i++) {
                String at = e.getValue()[i], when = at == null ? " now" : " as of " + (at.equals(t1) ? "t1" : "t3");
                for (String who : List.of("priya", "bot")) {
                    String missingCard = UUID.randomUUID().toString();
                    sameAsMissing(findings, who + " content of " + e.getKey() + when, content(who, id, at), id, content(who, missingCard, at), missingCard);
                    sameAsMissing(findings, who + " extracts of " + e.getKey() + when, extracts(who, id, at), id, extracts(who, missingCard, at), missingCard);
                }
            }
        }
        for (String at : new String[] {null, t3}) {
            sameAsMissing(findings, "the Edition list of Hid" + (at == null ? "" : " as of t3"), editions("priya", HID, at), HID, editions("priya", GHOST, at), GHOST);
            V8Fixture.Answer held = editions("priya", HELD, at);
            if (held.raw().contains(card("held2"))) {
                findings.add("the Edition list of Held names the held @2: " + held.raw());
            }
        }
        assertEquals(List.of(), findings);
        assertEquals(200, content("priya", card("pol1"), t1).status(), "the superseded Edition then, so the door is one that answers as of a time");
    }

    @Test
    @Order(8)
    void anAgentOnEveryNewDoorSeesNoMoreThanItsPerson() throws Exception {
        world();
        List<String> findings = new ArrayList<>();
        for (String at : new String[] {null, t3}) {
            String when = at == null ? " now" : " as of t3";
            Map<String, V8Fixture.Answer[]> pairs = new LinkedHashMap<>();
            pairs.put("members", new V8Fixture.Answer[] {members("bot", shelf, at), members("priya", shelf, at)});
            pairs.put("neighbourhood on the Shelf", new V8Fixture.Answer[] {neighbourhood("bot", HUB, at, shelf), neighbourhood("priya", HUB, at, shelf)});
            pairs.put("neighbourhood", new V8Fixture.Answer[] {neighbourhood("bot", HUB, at, null), neighbourhood("priya", HUB, at, null)});
            pairs.put("expand on the Shelf", new V8Fixture.Answer[] {expand("bot", HUB, at, shelf), expand("priya", HUB, at, shelf)});
            pairs.put("node", new V8Fixture.Answer[] {node("bot", graphOf("pol2"), at, shelf), node("priya", graphOf("pol2"), at, shelf)});
            pairs.put("Edition list", new V8Fixture.Answer[] {editions("bot", POL, at), editions("priya", POL, at)});
            pairs.put("search", new V8Fixture.Answer[] {search("bot", "hidcanary goldcanary exposures", shelf, at),
                    search("priya", "hidcanary goldcanary exposures", shelf, at)});
            for (Map.Entry<String, V8Fixture.Answer[]> e : pairs.entrySet()) {
                V8Fixture.Answer bot = e.getValue()[0], priya = e.getValue()[1];
                if (!holds(bot, HIDDEN).isEmpty()) {
                    findings.add("agent " + e.getKey() + when + " holds " + holds(bot, HIDDEN));
                }
                if (bot.status() != priya.status()) {
                    findings.add("agent " + e.getKey() + when + ": " + bot.status() + " where its person has " + priya.status());
                }
            }
            String ghost = "urn:dn:" + GHOST + "@1";
            sameAsMissing(findings, "agent graph node of Hid" + when, node("bot", graphOf("hid"), at, null), graphOf("hid"), node("bot", ghost, at, null), ghost);
            UUID missing = UUID.randomUUID();
            sameAsMissing(findings, "agent members of the Vault Shelf" + when, members("bot", shelfVault, at), shelfVault.toString(), members("bot", missing, at),
                    missing.toString());
        }
        V8Fixture.Answer bt = ticks("bot", POL), pt = ticks("priya", POL);
        if (!bt.raw().equals(pt.raw())) {
            findings.add("agent ticks of Pol differ from its person's: " + bt.raw() + " against " + pt.raw());
        }
        assertEquals(List.of(), findings.stream().map(f -> f.replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "X")).toList());
    }

    /** The control: Cara, a curator of both Libraries, is given the hidden names on these doors, so the checks above are ones that would see them. */
    @Test
    @Order(20)
    @V8(control = true)
    void theChecksSeeTheHiddenNamesInACuratorsAnswers() throws Exception {
        world();
        List<String> seen = new ArrayList<>();
        seen.addAll(holds(neighbourhood("cara", HUB, null, shelf), HIDDEN));
        seen.addAll(holds(members("cara", shelf, t3), HIDDEN));
        seen.addAll(holds(search("cara", "hidcanary exposures", shelf, t3), HIDDEN));
        seen.addAll(holds(expand("cara", HUB, null, shelf), HIDDEN));
        assertEquals(200, ticks("cara", HID).status(), "a curator's ticks of Hid");
        assertFalse(seen.isEmpty(), "the checks see the hidden names in a curator's answers");
        assertTrue(seen.contains("urn:x:hidden-leaf") && seen.contains("cn=Hid"), seen.toString());
    }
}
