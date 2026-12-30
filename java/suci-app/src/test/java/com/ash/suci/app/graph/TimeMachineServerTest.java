// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.shelves.NodeScope;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.TypeExpander;
import com.ash.suci.shelves.Viewer;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The Time Machine end to end (S14 §5): the two-instant scope, the as-of Edition rule (still readable now), the explorer's {@code shelf},
 * {@code validAt} and {@code knownAt}, ticks, the Edition door as of a time and Shelf members as of a time.
 *
 * <p>Risk holds Pol (Edition 1, then Edition 2), Gone (one Edition, quarantined after the Shelf was made) and Rules (not on the Shelf). The
 * Shelf, homed at Risk, holds Pol and Gone. Priya reads Risk throughout; Lena is granted Risk only after everything was published; Rex read Risk
 * and is revoked at the end. A node hidden at either instant is the 404 of a node that does not exist.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class TimeMachineServerTest {

    static final GraphFixture F = new GraphFixture("test-token-secret-0123456789abcdef-asof14");
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", CREDIT = "ou=Credit,ou=Risk,o=Bank";
    static final String POL = "cn=Pol,ou=Credit,ou=Risk,o=Bank", GONE = "cn=Gone,ou=Credit,ou=Risk,o=Bank", RULES = "cn=Rules,ou=Credit,ou=Risk,o=Bank";
    static final String GHOST = "cn=Ghost,ou=Credit,ou=Risk,o=Bank";
    static final String ALL = "SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }";

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;

    static UUID rexRole;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_asof14_", "asof14-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(CREDIT), NodeType.STACK, "Credit");
            dir.add(CallNumber.parse(POL), NodeType.VOLUME, "Pol");
            dir.add(CallNumber.parse(GONE), NodeType.VOLUME, "Gone");
            dir.add(CallNumber.parse(RULES), NodeType.VOLUME, "Rules");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"wes", "writer", BANK}, new String[] {"cara", "curator", BANK}, new String[] {"priya", "reader", RISK},
                    new String[] {"lena", null, null})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                if (p[1] != null) {
                    ac.assignRole(p[0], p[1], CallNumber.parse(p[2]), before, "setup");
                }
            }
            ac.addPrincipal("rex", PrincipalKind.USER, "rex");
            rexRole = ac.assignRole("rex", "reader", CallNumber.parse(RISK), before, "setup").id();
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    static JsonNode p1, p2, g1, r1;
    static UUID shelf;
    /** After Pol @1, after Pol @2, after Gone @1 and the Shelf (before Gone's quarantine). */
    static String t1, t2, t3;

    String dbNow() throws Exception {
        // the database's own clock, which stamps every event: no skew between this JVM and PostgreSQL
        return F.sql("SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')").getFirst();
    }

    synchronized void world() throws Exception {
        if (shelf != null) {
            return;
        }
        p1 = F.publish(mvc, "wes", POL, GraphFixture.text("Pol", "POLCANARY1"), null, "DONE");
        Thread.sleep(5);
        t1 = dbNow();
        Thread.sleep(5);
        p2 = F.publish(mvc, "wes", POL, GraphFixture.text("Pol", "POLCANARY2"), null, "DONE");
        Thread.sleep(5);
        t2 = dbNow();
        Thread.sleep(5);
        g1 = F.publish(mvc, "wes", GONE, GraphFixture.text("Gone", "GONECANARY"), null, "DONE");
        r1 = F.publish(mvc, "wes", RULES, GraphFixture.text("Rules", "RULESCANARY"), null, "DONE");
        NodeScope bank = NodeScope.of(List.of(CallNumber.parse(BANK)), List.of());
        Viewer cara = Viewer.person("cara", bank, bank, false, (perm, node) -> true);
        PgShelves shelves = new PgShelves(ds, "asof14-1", TypeExpander.NONE);
        UUID made = shelves.create(cara, new PgShelves.Draft("SHELF", CallNumber.parse(RISK), "Time machine", null, "STATIC", null, null)).id();
        shelves.addMembers(cara, made, List.of(new PgShelves.MemberSpec(CallNumber.parse(POL), "INCLUDE", null),
                new PgShelves.MemberSpec(CallNumber.parse(GONE), "INCLUDE", null)));
        Thread.sleep(5);
        t3 = dbNow();
        Thread.sleep(5);
        // Gone's only Edition is withdrawn since: quarantined, never released
        F.sqlRun("INSERT INTO suci.edition_events (card_id, kind, actor) VALUES ('" + g1.path("cardId").asText() + "', 'QUARANTINED', 'test')");
        PgAccessControl ac = new PgAccessControl(ds);
        ac.assignRole("lena", "reader", CallNumber.parse(RISK), Instant.now(), "setup");
        ac.endRole(rexRole, null, "setup");
        shelf = made;
    }

    static String graph(JsonNode published) {
        return published.path("graph").asText();
    }

    MockHttpServletRequestBuilder as(String who, MockHttpServletRequestBuilder req) {
        return req.header("Authorization", F.bearer(who));
    }

    /** GET a path as {@code who} with params in pairs: the status and the body. */
    record Answer(int status, JsonNode body) {
    }

    Answer call(String who, String path, String... params) throws Exception {
        MockHttpServletRequestBuilder req = get(path);
        for (int i = 0; i + 1 < params.length; i += 2) {
            if (params[i + 1] != null) {
                req = req.param(params[i], params[i + 1]);
            }
        }
        var r = mvc.perform(as(who, req)).andReturn().getResponse();
        String text = r.getContentAsString();
        return new Answer(r.getStatus(), text.isEmpty() || !text.startsWith("{") && !text.startsWith("[") ? F.json.nullNode() : F.json.readTree(text));
    }

    Answer node(String who, String iri, String at, String shelfId) throws Exception {
        return call(who, "/api/v1/graph/node", "iri", iri, "validAt", at, "knownAt", at, "shelf", shelfId);
    }

    Answer neighbourhood(String who, String iri, String at, String shelfId) throws Exception {
        return call(who, "/api/v1/graph/neighbourhood", "iri", iri, "hops", "2", "validAt", at, "knownAt", at, "shelf", shelfId);
    }

    Answer expand(String who, String iri, String at, String shelfId) throws Exception {
        return call(who, "/api/v1/graph/expand", "iri", iri, "group", "untyped", "validAt", at, "knownAt", at, "shelf", shelfId);
    }

    /** The 404 a node that does not exist gives, with its name taken out, to compare a hidden node's with. */
    String ghostDetail(String who, String door, String at) throws Exception {
        String ghost = "urn:dn:" + GHOST + "@1";
        Answer a = switch (door) {
            case "node" -> node(who, ghost, at, null);
            case "neighbourhood" -> neighbourhood(who, ghost, at, null);
            default -> expand(who, ghost, at, null);
        };
        assertEquals(404, a.status());
        return a.body().path("detail").asText().replace(ghost, "X");
    }

    /** A node hidden from {@code who} at {@code at} answers on all three explorer doors exactly as a missing one. */
    void hiddenAtEveryDoor(String who, String iri, String at, String why) throws Exception {
        for (String door : List.of("node", "neighbourhood", "expand")) {
            Answer a = switch (door) {
                case "node" -> node(who, iri, at, null);
                case "neighbourhood" -> neighbourhood(who, iri, at, null);
                default -> expand(who, iri, at, null);
            };
            assertEquals(404, a.status(), door + ": " + why + ": " + a.body());
            assertEquals(ghostDetail(who, door, at), a.body().path("detail").asText().replace(iri, "X"), door + ": " + why);
        }
    }

    static List<Integer> versions(JsonNode ticks) {
        List<Integer> out = new ArrayList<>();
        ticks.path("marks").forEach(m -> out.add(m.path("version").asInt()));
        return out;
    }

    // --------------------------------------------------------------------------------------------------------------------------- tests

    @Test
    void theSupersededEditionShowsAsOfItsTimeAndNotNow() throws Exception {
        world();
        Answer then = node("priya", graph(p1), t1, null);
        assertEquals(200, then.status(), then.body().toString());
        assertEquals(Instant.parse(t1), Instant.parse(then.body().path("validAt").asText()), then.body().toString());
        assertEquals(Instant.parse(t1), Instant.parse(then.body().path("knownAt").asText()), "an as-of answer names its pair");
        assertEquals(200, neighbourhood("priya", graph(p1), t1, null).status());
        hiddenAtEveryDoor("priya", graph(p1), null, "superseded now");
        hiddenAtEveryDoor("priya", graph(p2), t1, "its successor did not exist then");
        Answer now = node("priya", graph(p2), null, null);
        assertEquals(200, now.status());
        assertFalse(now.body().has("knownAt"), "an answer of now is as before S14");
    }

    static final String WAS_REVISION_OF = "http://www.w3.org/ns/prov#wasRevisionOf";

    @Test
    void theSuccessorStillNamesTheSupersededEditionAsABareIri() throws Exception {
        world();
        // (a) the node door of @2 now still lists the wasRevisionOf edge to @1's graph (s14-batch graph door ruling)
        Answer now = node("priya", graph(p2), null, null);
        assertEquals(200, now.status(), now.body().toString());
        boolean edge = false;
        for (JsonNode e : now.body().path("edges")) {
            edge |= WAS_REVISION_OF.equals(e.path("predicate").asText()) && graph(p1).equals(e.path("other").path("value").asText());
        }
        assertTrue(edge, "the successor's statement stays: " + now.body());
        // (b) in the neighbourhood @1 is a bare IRI: no label, no types (its own graph is not read now)
        Answer around = neighbourhood("priya", graph(p2), null, null);
        assertEquals(200, around.status(), around.body().toString());
        JsonNode bare = null;
        for (JsonNode n : around.body().path("nodes")) {
            if (graph(p1).equals(n.path("iri").asText())) {
                bare = n;
            }
        }
        assertTrue(bare != null, "the named predecessor is a node of the neighbourhood: " + around.body());
        assertTrue(bare.path("label").isNull() || bare.path("label").isMissingNode() || bare.path("label").asText().isEmpty(), bare.toString());
        assertEquals(0, bare.path("types").size(), bare.toString());
        // (c) the SPARQL door now returns that triple and no other quad of @1's graph
        JsonNode q = F.read(F.query(mvc, "priya", F.body(ALL)).andExpect(status().isOk()));
        List<String> naming = new ArrayList<>();
        for (JsonNode b : q.path("results").path("bindings")) {
            String g = b.path("g").path("value").asText(), sub = b.path("s").path("value").asText(), obj = b.path("o").path("value").asText();
            if (g.equals(graph(p1)) || sub.equals(graph(p1)) || obj.equals(graph(p1))) {
                naming.add(g + " " + sub + " " + b.path("p").path("value").asText() + " " + obj);
            }
        }
        assertEquals(List.of(graph(p2) + " " + graph(p2) + " " + WAS_REVISION_OF + " " + graph(p1)), naming, q.toString());
    }

    @Test
    void anEditionWithdrawnSinceIsHiddenAtEveryInstant() throws Exception {
        world();
        hiddenAtEveryDoor("priya", graph(g1), t3, "visible then, quarantined since");
        hiddenAtEveryDoor("priya", graph(g1), null, "quarantined now");
        JsonNode q = F.read(F.query(mvc, "priya", F.body(ALL).put("validAt", t3).put("knownAt", t3)).andExpect(status().isOk()));
        assertFalse(q.toString().contains(graph(g1)), "the SPARQL door as of then: " + q);
        assertTrue(q.toString().contains(graph(p2)), q.toString());
    }

    @Test
    void aReaderGrantedSinceDoesNotReadThePast() throws Exception {
        world();
        assertEquals(200, node("lena", graph(p2), null, null).status(), "granted now");
        hiddenAtEveryDoor("lena", graph(p1), t1, "not granted then");
        hiddenAtEveryDoor("lena", graph(p2), t2, "not granted then");
        JsonNode q = F.read(F.query(mvc, "lena", F.body(ALL).put("validAt", t2).put("knownAt", t2)).andExpect(status().isOk()));
        assertFalse(q.toString().contains("urn:dn:"), "the SPARQL door as of then reads no Edition: " + q);
        // known now, valid then: the card now is the whole of it. Neither Edition names an effective time, so as known now @2 was in force
        // at t1 as well (it is effective from always), and @1 is superseded at every valid time
        assertEquals(200, call("lena", "/api/v1/graph/node", "iri", graph(p2), "validAt", t1).status());
        assertEquals(404, call("lena", "/api/v1/graph/node", "iri", graph(p1), "validAt", t1).status());
    }

    @Test
    void aReaderRevokedSinceDoesNotReadAgainByScrubbingBack() throws Exception {
        world();
        hiddenAtEveryDoor("rex", graph(p1), t1, "revoked since");
        hiddenAtEveryDoor("rex", graph(p2), null, "revoked now");
        assertEquals(404, call("rex", "/api/v1/stacks/" + POL + "/ticks").status());
        assertEquals(404, call("rex", "/api/v1/editions/" + p1.path("cardId").asText() + "/content", "validAt", t1, "knownAt", t1).status());
    }

    @Test
    void neitherInstantMayBeLaterThanNow() throws Exception {
        world();
        String later = Instant.now().plusSeconds(3600).toString();
        for (String path : List.of("/api/v1/graph/node", "/api/v1/graph/neighbourhood", "/api/v1/graph/expand")) {
            Answer a = call("priya", path, "iri", graph(p2), "group", "untyped", "knownAt", later);
            assertEquals(400, a.status(), path);
            assertEquals("knownAt may not be later than now.", a.body().path("detail").asText());
        }
        assertEquals(400, call("priya", "/api/v1/editions", "volume", POL, "validAt", later).status());
        assertEquals(400, call("priya", "/api/v1/shelves/" + shelf + "/members", "knownAt", later).status());
    }

    @Test
    void ticksMarkOnlyTheEditionsThisReaderWouldHaveSeenThen() throws Exception {
        world();
        Answer pol = call("priya", "/api/v1/stacks/" + POL + "/ticks");
        assertEquals(200, pol.status(), pol.body().toString());
        assertEquals(List.of(1, 2), versions(pol.body()));
        Instant first = Instant.parse(pol.body().path("marks").path(0).path("at").asText()), second = Instant.parse(pol.body().path("marks").path(1).path("at").asText());
        assertTrue(!first.isAfter(Instant.parse(t1)) && second.isAfter(Instant.parse(t1)) && !second.isAfter(Instant.parse(t2)), pol.body().toString());
        assertFalse(pol.body().path("truncated").asBoolean());
        assertEquals(List.of(), versions(call("priya", "/api/v1/stacks/" + GONE + "/ticks").body()), "quarantined since: no mark at any instant");
        assertEquals(List.of(), versions(call("lena", "/api/v1/stacks/" + POL + "/ticks").body()), "granted since: no mark for the grant either");
        Answer hidden = call("rex", "/api/v1/stacks/" + POL + "/ticks"), missing = call("priya", "/api/v1/stacks/" + GHOST + "/ticks");
        assertEquals(404, hidden.status());
        assertEquals(404, missing.status());
        assertEquals(missing.body().path("detail").asText().replace(GHOST, "X"), hidden.body().path("detail").asText().replace(POL, "X"));
        assertEquals(404, call("priya", "/api/v1/stacks/" + CREDIT + "/ticks").status(), "a node that is no Volume");
        assertEquals(400, call("priya", "/api/v1/stacks/not a dn/ticks").status());
    }

    @Test
    void theEditionDoorReadsTheEditionThenWhereTheReaderCouldThen() throws Exception {
        world();
        String c1 = p1.path("cardId").asText(), c2 = p2.path("cardId").asText(), cg = g1.path("cardId").asText();
        assertEquals(404, call("priya", "/api/v1/editions/" + c1 + "/content").status(), "superseded now");
        assertEquals(200, call("priya", "/api/v1/editions/" + c1 + "/content", "validAt", t1, "knownAt", t1).status(), "the Edition then");
        assertEquals(404, call("priya", "/api/v1/editions/" + c2 + "/content", "validAt", t1, "knownAt", t1).status(), "not yet then");
        assertEquals(404, call("priya", "/api/v1/editions/" + cg + "/content", "validAt", t3, "knownAt", t3).status(), "withdrawn since");
        assertEquals(404, call("lena", "/api/v1/editions/" + c1 + "/content", "validAt", t1, "knownAt", t1).status(), "not granted then");
        assertEquals(200, call("priya", "/api/v1/editions/" + c1 + "/extracts", "validAt", t1, "knownAt", t1).status());
        JsonNode list = call("priya", "/api/v1/editions", "volume", POL, "validAt", t1, "knownAt", t1).body();
        assertEquals(1, list.size(), list.toString());
        assertEquals(c1, list.path(0).path("cardId").asText());
        assertEquals(0, call("lena", "/api/v1/editions", "volume", POL, "validAt", t1, "knownAt", t1).body().size());
        assertEquals(2, call("cara", "/api/v1/editions", "volume", POL, "validAt", t1, "knownAt", t1).body().size(), "a curator sees what they see now");
    }

    @Test
    void shelfMembersAsOfAreTheReadersThenAndStillReadableNow() throws Exception {
        world();
        String at = "/api/v1/shelves/" + shelf + "/members";
        List<String> now = members(call("priya", at).body());
        assertEquals(List.of(POL + "@2"), now, "Gone is quarantined");
        assertEquals(List.of(POL + "@2"), members(call("priya", at, "validAt", t3, "knownAt", t3).body()), "visible then, withdrawn since: hidden");
        assertEquals(List.of(), members(call("lena", at, "validAt", t3, "knownAt", t3).body()), "not granted then");
        assertEquals(List.of(POL + "@2"), members(call("lena", at).body()));
        Answer rex = call("rex", at, "validAt", t3, "knownAt", t3);
        assertEquals(404, rex.status(), "the Shelf must be visible now");
    }

    static List<String> members(JsonNode page) {
        List<String> out = new ArrayList<>();
        page.path("members").forEach(m -> out.add(m.path("callNumber").asText() + "@" + m.path("editionNo").asInt()));
        return out;
    }

    @Test
    void theExplorerNeverWalksOffTheShelf() throws Exception {
        world();
        String id = shelf.toString();
        assertEquals(200, node("priya", graph(p2), null, id).status());
        assertEquals(200, neighbourhood("priya", graph(p2), null, "urn:focus:" + id).status());
        for (String door : List.of("node", "neighbourhood", "expand")) {
            Answer off = switch (door) {
                case "node" -> node("priya", graph(r1), null, id);
                case "neighbourhood" -> neighbourhood("priya", graph(r1), null, id);
                default -> expand("priya", graph(r1), null, id);
            };
            assertEquals(404, off.status(), door + ": Rules is not on the Shelf");
        }
        assertEquals(200, node("priya", graph(r1), null, null).status(), "but is in the reader's scope");
        // a Shelf the reader cannot see and one that does not exist: one 404, word for word
        UUID missing = UUID.randomUUID();
        Answer hidden = node("rex", graph(p2), null, id), absent = node("rex", graph(p2), null, missing.toString());
        assertEquals(404, hidden.status());
        assertEquals(404, absent.status());
        assertEquals(absent.body().path("detail").asText().replace(missing.toString(), id), hidden.body().path("detail").asText());
        assertEquals(400, node("priya", graph(p2), null, "not-a-shelf").status());
        // as of then, on the Shelf: the withdrawn member stays hidden
        hiddenOnShelf("priya", graph(g1), t3, id);
    }

    void hiddenOnShelf(String who, String iri, String at, String id) throws Exception {
        Answer a = node(who, iri, at, id);
        assertEquals(404, a.status(), a.body().toString());
    }
}
