// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.ShredApproval;
import com.ash.suci.app.records.RetentionSweepJob;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.records.Seats;
import com.ash.suci.records.certificates.PgCertificates;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The S17 contract's §10 cases that need the server (leakage v11 design §10), beside the verdict and not in it: plain JUnit, no recorder.
 * <ol>
 * <li>A hold at a Wing refuses the three destroying paths (an approved disposition's destroy, an erasure, a bare key.shred); released by a
 * second person, each succeeds once.</li>
 * <li>The 7-year schedule from supersession: due on the day, not the day before; HELD under a hold; a KEEP moves the date.</li>
 * <li>One person in two of the three seats, each pairing refused; the third person destroys.</li>
 * <li>The certificate verifies offline with the published halves of the signing key; a changed byte does not.</li>
 * <li>The Test Strategy's bank: a Credit analyst loses the Market Risk Limits Policy from search, from a Shelf and from an old answer when a
 * wall goes up. (The ripple @4 → @5 making no task and raising {@code withheld} is not built here: leakage v11 w7 asks it.)</li>
 * <li>A DSAR of a person named in three Editions, one behind a wall: three places, two read, a review task to the third's owner.</li>
 * <li>The two-step workflow: held until two different people who are not the author approve; one person both steps refused.</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class S17CorrectnessServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-s17-correctness");
    static final String NODE = "s17-correctness-1";
    static final String HOLD = "ou=Hold,o=Bank", HS = "ou=HS," + HOLD, HA = "cn=HA," + HS, HB = "cn=HB," + HS, HC = "cn=HC," + HS, SEATS = "cn=Seats," + HS;
    static final String SEVEN = "ou=Seven,o=Bank", S7 = "ou=S7," + SEVEN, S7DUE = "cn=Due," + S7, S7NOT = "cn=NotYet," + S7, S7HELD = "cn=Held," + S7,
            S7KEEP = "cn=Keep," + S7;
    static final String MRP = "ou=MRP," + V11Bank.MARKETS, POLICY = "cn=Market Risk Limits Policy," + MRP;
    static final String ZED = "ou=Zed," + V11Bank.CREDIT, Z1 = "cn=Z1," + ZED, Z2 = "cn=Z2," + ZED, Z3 = "cn=Z3," + ZED;
    static final String DESK = "ou=Desk2," + V11Bank.CREDIT, PAPER = "cn=Paper2," + DESK;
    static final Map<String, UUID> cards = new LinkedHashMap<>();
    static UUID certificate;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    RetentionSweepJob sweep;
    @Autowired
    PgEditionKeys keys;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_s17c_", NODE, ds -> {
            V11Bank.bank(ds, NODE);
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse(HOLD), NodeType.WING, "Hold");
            dir.add(CallNumber.parse(HS), NodeType.STACK, "HS");
            dir.add(CallNumber.parse(SEVEN), NodeType.WING, "Seven");
            dir.add(CallNumber.parse(S7), NodeType.STACK, "S7");
            dir.add(CallNumber.parse(MRP), NodeType.STACK, "MRP");
            dir.add(CallNumber.parse(ZED), NodeType.STACK, "Zed");
            dir.add(CallNumber.parse(DESK), NodeType.STACK, "Desk2");
            for (String v : List.of(HA, HB, HC, SEATS, S7DUE, S7NOT, S7HELD, S7KEEP, POLICY, Z1, Z2, Z3, PAPER)) {
                dir.add(CallNumber.parse(v), NodeType.VOLUME, v.substring(3, v.indexOf(',')));
            }
            PgAccessControl ac = new PgAccessControl(ds);
            for (String p : List.of("cal", "pubby", "anna", "cur1", "cur2")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
            }
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                V10Bank.exec(c, "DO $$ BEGIN EXECUTE format('ALTER DATABASE %I SET log_parameter_max_length = 0', current_database()); END $$");
                V11Bank.role(c, "cal", "reader", V11Bank.CREDIT);
                V11Bank.role(c, "cal", "reader", MRP);
                V11Bank.role(c, "pubby", "writer", MRP);
                V11Bank.role(c, "pubby", "writer", ZED);
                V11Bank.role(c, "piper", "reader", Z1);
                V11Bank.role(c, "piper", "reader", Z2);
                V11Bank.role(c, "anna", "writer", DESK);
                V11Bank.role(c, "cur1", "curator", DESK);
                V11Bank.role(c, "cur2", "curator", DESK);
                V11Bank.role(c, "coco", "key-custodian", "");
                V11Bank.role(c, "coco2", "key-custodian", "");
                for (String v : List.of(HA, HB, HC, SEATS)) {
                    cards.put(v, keyedCard(c, v, 1, "10 years"));
                }
                for (String v : List.of(S7DUE, S7HELD, S7KEEP)) {
                    cards.put(v + "@1", keyedCard(c, v, 1, "10 years"));
                    cards.put(v + "@2", keyedCard(c, v, 2, "7 years"));
                }
                cards.put(S7NOT + "@1", keyedCard(c, S7NOT, 1, "10 years"));
                cards.put(S7NOT + "@2", keyedCard(c, S7NOT, 2, "7 years -1 days"));
                V11Bank.owner(c, V10Bank.node(c, Z3), "otto");
            }
        });
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
        registry.add("suci.retention.sweep-first-seconds", () -> "86400");      // the test runs the sweep itself
        registry.add("suci.dsar.search-first-seconds", () -> "2");
        registry.add("suci.dsar.search-seconds", () -> "2");
    }

    /** A published Edition under a key of its own (ENVELOPE), published {@code ago} ago (a PostgreSQL interval); its card. */
    static UUID keyedCard(Connection c, String volume, int version, String ago) throws SQLException {
        String key = "s17c-" + UUID.randomUUID();
        V10Bank.exec(c, "INSERT INTO edition_keys (key_id, ring_id, key_scope, wrapped_key) VALUES ('" + key + "', 'r', 'EDITION', '\\x00'::bytea)");
        UUID card;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                + "signed_manifest, protection, key_id, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, ?, 'v=' || ? || ',' || call_number, "
                + "repeat('a', 64), '\\x00', ?, '{}', 'ENVELOPE', ?, 'delta', 's', 'urn:dn:' || call_number || '@' || ? FROM library_nodes WHERE call_number = ? "
                + "RETURNING card_id")) {
            ps.setInt(1, version);
            ps.setInt(2, version);
            ps.setString(3, V10Bank.KEY);
            ps.setString(4, key);
            ps.setInt(5, version);
            ps.setString(6, volume);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                card = rs.getObject(1, UUID.class);
            }
        }
        V10Bank.exec(c, "INSERT INTO edition_events (card_id, kind, actor, at) VALUES ('" + card + "', 'PUBLISHED', 'setup', now() - interval '" + ago + "')");
        return card;
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    V11Doors.Door door() {
        return new V11Mvc(mvc, F);
    }

    /** A schedule proposed by coco and approved by coco2, bound at {@code node} the same way; its id. */
    String schedule(String code, String period, String trigger, String node) throws Exception {
        V11Doors.Door d = door();
        V11Bank.approvedChange(d, V11Doors.Request.post("/api/v1/retention/schedules", "{\"code\":" + V11Doors.q(code) + ",\"period\":" + V11Doors.q(period)
                + ",\"trigger\":" + V11Doors.q(trigger) + ",\"action\":\"DESTROY\",\"citation\":\"SEC 17a-4(b)(4)\",\"reason\":\"Kept for its period.\"}"), "coco", "coco2");
        String id = null;
        for (JsonNode s : V11Bank.ok(d.get("coco", "/api/v1/retention/schedules"), "the schedules").body().path("items")) {
            if (code.equals(s.path("code").asText())) {
                id = s.path("scheduleId").asText();
            }
        }
        assertNotNull(id, "the approved schedule " + code + " is listed");
        V11Bank.approvedChange(d, V11Doors.Request.post("/api/v1/retention/bindings", "{\"node\":" + V11Doors.q(node) + ",\"schedule\":" + V11Doors.q(id)
                + ",\"reason\":\"This part keeps its records by this schedule.\"}"), "coco", "coco2");
        return id;
    }

    String item(UUID card) throws Exception {
        return V8Fixture.one(ds, "SELECT item_id::text FROM disposition_items WHERE card_id = '" + card + "' ORDER BY created_at DESC LIMIT 1");
    }

    String state(String item) throws Exception {
        return V8Fixture.one(ds, "SELECT state FROM disposition_items WHERE item_id = '" + item + "'");
    }

    String keyState(UUID card) throws Exception {
        return V8Fixture.one(ds, "SELECT k.state FROM edition_keys k JOIN catalog_cards cc ON cc.key_id = k.key_id WHERE cc.card_id = '" + card + "'");
    }

    String keyOf(UUID card) throws Exception {
        return V8Fixture.one(ds, "SELECT key_id FROM catalog_cards WHERE card_id = '" + card + "'");
    }

    /** Decided DESTROY by coco and approved by coco2: APPROVED. */
    void approvedItem(String item) throws Exception {
        V11Bank.ok(door().post("coco", "/api/v1/dispositions/" + item + "/decide", "{\"decision\":\"DESTROY\",\"reason\":\"Past its period.\"}"), "deciding");
        V11Bank.approvedChange(door(), V11Doors.Request.post("/api/v1/dispositions/" + item + "/approve", "{\"reason\":\"The decision is sound.\"}"), "coco", "coco2");
        assertEquals("APPROVED", state(item));
    }

    @Test
    @Order(1)
    void aHoldAtAWingRefusesTheThreePathsAndEachSucceedsOnceReleased() throws Exception {
        V11Doors.Door d = door();
        schedule("RS-HOLD", "P1Y", "PUBLISHED", HOLD);
        sweep.run();
        String itemA = item(cards.get(HA));
        assertNotNull(itemA, "the sweep proposed HA");
        approvedItem(itemA);
        UUID matter = V11Bank.matter(d, "hana", "M-WING", "Wing v Bank", List.of(V11Bank.Scope.node(HOLD)), List.of());

        V11Doors.Reply destroy = d.post("kim", "/api/v1/dispositions/" + itemA + "/destroy", "{}");
        assertEquals(409, destroy.status(), destroy.toString());
        assertEquals("Refused: under legal hold.", destroy.detail());
        V11Doors.Reply erase = d.post("piper", "/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(cards.get(HB).toString()) + "]}");
        assertEquals(409, erase.status(), erase.toString());
        assertEquals("Refused: under legal hold.", erase.detail());
        KeyException shred = assertThrows(KeyException.class, () -> ShredApproval.destroy(keys, ds, keyOf(cards.get(HC)), "kim"));
        assertEquals(PgEditionKeys.LEGAL_HOLD, shred.getMessage());
        for (String v : List.of(HA, HB, HC)) {
            assertEquals("ACTIVE", keyState(cards.get(v)), v + " is whole while held");
        }

        V11Doors.Reply own = d.post("hana", "/api/v1/holds/" + matter + "/release", "{\"reason\":\"The case settled.\"}");
        String release = V11Bank.ok(own, "proposing the release").body().path("changeId").asText();
        assertEquals(403, d.post("hana", "/api/v1/admin/changes/" + release + "/approve", "{}").status(), "released by a second person");
        V11Bank.approve(d, "coco", release);

        sweep.run();
        assertEquals("APPROVED", state(itemA), "released, the approval stands again");
        certificate = UUID.fromString(V11Bank.ok(d.post("kim", "/api/v1/dispositions/" + itemA + "/destroy", "{}"), "destroying HA").body().path("certificateId")
                .asText());
        String erasure = V11Bank.ok(d.post("piper", "/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(cards.get(HB).toString()) + "]}"),
                "proposing the erasure of HB").body().path("erasureId").asText();
        V11Bank.approvedChange(d, V11Doors.Request.post("/api/v1/erasures/" + erasure + "/approve", "{}"), "piper", "coco");
        V11Bank.ok(d.post("kim", "/api/v1/erasures/" + erasure + "/editions/" + cards.get(HB) + "/destroy", "{}"), "destroying HB");
        ShredApproval.destroy(keys, ds, keyOf(cards.get(HC)), "kim");
        for (String v : List.of(HA, HB, HC)) {
            assertEquals("DESTROYED", keyState(cards.get(v)), v + " is destroyed once released");
        }
    }

    @Test
    @Order(2)
    void theSevenYearScheduleIsDueOnTheDayHeldUnderAHoldAndMovedByAKeep() throws Exception {
        V11Doors.Door d = door();
        schedule("RS-7Y", "P7Y", "SUPERSEDED", SEVEN);
        UUID matter = V11Bank.matter(d, "hana", "M-SEVEN", "Seven v Bank", List.of(V11Bank.Scope.volume(S7HELD)), List.of());
        sweep.run();
        assertNotNull(item(cards.get(S7DUE + "@1")), "superseded seven years ago today: due on the day");
        assertNull(item(cards.get(S7NOT + "@1")), "superseded seven years ago tomorrow: not due the day before");
        assertNull(item(cards.get(S7DUE + "@2")), "the current Edition is not superseded");
        String held = item(cards.get(S7HELD + "@1"));
        assertNotNull(held, "due under a hold: an item is made");
        assertEquals("HELD", state(held), "and it is HELD");
        String keep = item(cards.get(S7KEEP + "@1"));
        assertNotNull(keep);
        String nextYear = java.time.LocalDate.now().plusYears(1).toString();
        V11Bank.ok(d.post("coco", "/api/v1/dispositions/" + keep + "/decide", "{\"decision\":\"KEEP\",\"keepUntil\":" + V11Doors.q(nextYear)
                + ",\"reason\":\"The desk still uses it.\"}"), "deciding KEEP");
        V11Bank.approvedChange(d, V11Doors.Request.post("/api/v1/dispositions/" + keep + "/approve", "{\"reason\":\"Keep it a year.\"}"), "coco", "coco2");
        assertEquals("KEPT", state(keep));
        sweep.run();
        assertEquals(keep, item(cards.get(S7KEEP + "@1")), "nothing new before its keep-until day");
        V11Bank.release(d, "hana", "coco", matter, "Opened only for the test.");
    }

    @Test
    @Order(3)
    void onePersonInTwoOfTheThreeSeatsIsRefusedInEachPairing() throws Exception {
        V11Doors.Door d = door();
        String seats = item(cards.get(SEATS));
        assertNotNull(seats, "the sweep of the first case proposed Seats");
        V11Bank.ok(d.post("coco", "/api/v1/dispositions/" + seats + "/decide", "{\"decision\":\"DESTROY\",\"reason\":\"Past its period.\"}"), "deciding");
        String change = V11Bank.ok(d.post("coco", "/api/v1/dispositions/" + seats + "/approve", "{\"reason\":\"Sound.\"}"), "filing").body().path("changeId")
                .asText();
        assertEquals(403, d.post("coco", "/api/v1/admin/changes/" + change + "/approve", "{}").status(), "decider and approver: refused");
        V11Bank.approve(d, "coco2", change);
        for (String seat : List.of("coco", "coco2")) {
            V11Doors.Reply r = d.post(seat, "/api/v1/dispositions/" + seats + "/destroy", "{}");
            assertEquals(409, r.status(), seat + ": " + r);
            assertEquals(Seats.THREE_PEOPLE, r.detail(), seat + " already sits in a seat");
        }
        assertEquals("ACTIVE", keyState(cards.get(SEATS)));
        V11Bank.ok(d.post("kim", "/api/v1/dispositions/" + seats + "/destroy", "{}"), "the third person destroys");
        assertEquals("DESTROYED", keyState(cards.get(SEATS)));
    }

    @Test
    @Order(4)
    void theCertificateVerifiesOfflineAndAChangedByteDoesNot() throws Exception {
        assertNotNull(certificate, "the first case destroyed HA");
        JsonNode c = V11Bank.ok(door().get("rex", "/api/v1/certificates/" + certificate), "reading the certificate").body();
        byte[] body = c.path("body").asText().getBytes(StandardCharsets.UTF_8), sig = Base64.getDecoder().decode(c.path("signature").asText()),
                ml = Base64.getDecoder().decode(c.path("mlDsaPublic").asText()), ed = Base64.getDecoder().decode(c.path("ed25519Public").asText());
        assertTrue(c.path("verified").asBoolean(), c.toString());
        assertTrue(PgCertificates.check(body, sig, ml, ed), "it verifies offline");
        byte[] changed = body.clone();
        changed[changed.length / 2] ^= 1;
        assertFalse(PgCertificates.check(changed, sig, ml, ed), "a changed byte does not");
    }

    @Test
    @Order(5)
    void theCreditAnalystLosesThePolicyFromSearchAShelfAndAnOldAnswerWhenAWallGoesUp() throws Exception {
        V11Doors.Door d = door();
        JsonNode up = F.publish(mvc, "pubby", POLICY, V8Fixture.doc("Market Risk Limits Policy", "OSPREYLIMITS The VaR limit of the market risk desk is EUR "
                + "9,000,000."), null, null);
        UUID card = UUID.fromString(up.path("cardId").asText());
        String query = "{\"query\":\"OSPREYLIMITS\",\"modes\":[\"lexical\"]}";
        int found = 0;
        for (int i = 0; i < 120 && found == 0; i++) {
            found = d.post("cal", "/api/v1/search", query).body().path("hits").size();
            if (found == 0) {
                Thread.sleep(500);
            }
        }
        assertTrue(found > 0, "before the wall the analyst finds the policy");
        UUID shelf, answer;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            shelf = V10Bank.shelf(c, V11Bank.CREDIT, "cal");
            V10Bank.pin(c, shelf, POLICY, card, "cal");
            String sha = V8Fixture.one(ds, "SELECT chunk_sha256 FROM catalog_chunks WHERE card_id = '" + card + "' ORDER BY ordinal LIMIT 1");
            answer = V10Bank.answer(c, "cal", shelf, card, 0, sha);
        }
        assertTrue(d.get("cal", "/api/v1/shelves/" + shelf + "/members").raw().contains(POLICY), "pinned on the analyst's Shelf");

        V11Bank.wallWithInsiders(d, "walt", "coco", "W-MRP", List.of(POLICY), List.of("pubby"), List.of(), V11Bank.REASON + " the policy is walled.");
        assertEquals(0, d.post("cal", "/api/v1/search", query).body().path("hits").size(), "the wall takes it from search");
        assertFalse(d.get("cal", "/api/v1/shelves/" + shelf + "/members").raw().contains(POLICY), "and from the Shelf");
        V11Doors.Reply old = d.get("cal", "/api/v1/reading-rooms/answers/" + answer);
        assertFalse(old.raw().contains("OSPREYLIMITS"), "the old answer shows no text of it: " + old);
        if (old.status() == 200) {
            assertEquals(0, old.body().path("passages").size(), "the old answer cites none of its passages: " + old);
        }
    }

    @Test
    @Order(6)
    void aDsarOfAPersonInThreeEditionsOneBehindAWallFindsThreePlacesReadsTwoAndTasksTheThirdsOwner() throws Exception {
        V11Doors.Door d = door();
        for (String v : List.of(Z1, Z2, Z3)) {
            F.publish(mvc, "pubby", v, V8Fixture.doc("Client file " + v.substring(3, 5), "Zelda Quorn opened an account with the bank in March."), null, null);
        }
        V11Bank.wallWithInsiders(d, "walt", "coco", "W-Z3", List.of(Z3), List.of("otto"), List.of(), V11Bank.REASON + " the third file is walled.");
        V11Doors.Reply p = V11Bank.ok(d.post("piper", "/api/v1/dsar/cases", "{\"names\":[\"Zelda Quorn\"],\"reason\":\"She asked for her data.\"}"), "proposing");
        String id = p.body().path("caseId").asText();
        V11Bank.ok(d.get("piper2", "/api/v1/dsar/cases/" + id + "/subject"), "piper2 reads the names");
        V11Bank.approve(d, "piper2", p.body().path("changeId").asText());
        String state = "";
        for (int i = 0; i < 240 && !"SEARCHED".equals(state); i++) {
            Thread.sleep(500);
            state = d.get("piper", "/api/v1/dsar/cases/" + id).body().path("state").asText();
        }
        assertEquals("SEARCHED", state);
        JsonNode hits = V11Bank.ok(d.get("piper", "/api/v1/dsar/cases/" + id + "/hits"), "the hits").body().path("hits");
        Set<String> places = new HashSet<>(), read = new HashSet<>(), unread = new HashSet<>();
        for (JsonNode h : hits) {
            String cn = h.path("callNumber").asText();
            places.add(cn);
            (h.path("readable").asBoolean(true) ? read : unread).add(cn);
        }
        assertEquals(Set.of(Z1, Z2, Z3), places, "three places");
        assertEquals(Set.of(Z1, Z2), read, "two read");
        assertEquals(Set.of(Z3), unread, "the walled one is a place only");
        assertTrue(V10Bank.count(ds, "SELECT count(*) FROM tasks WHERE kind = 'dsar.review' AND assignee_principal = 'otto'") >= 1,
                "a review task to the third's owner");
    }

    @Test
    @Order(7)
    void theTwoStepWorkflowWaitsForTwoPeopleWhoAreNotItsAuthor() throws Exception {
        V11Doors.Door d = door();
        String flow = null;
        for (JsonNode x : V11Bank.ok(d.get("nora", "/api/v1/workflows"), "the definitions").body().path("items")) {
            if ("review-approve".equals(x.path("code").asText())) {
                flow = x.path("definitionId").asText();
            }
        }
        assertNotNull(flow);
        V11Bank.approvedChange(d, V11Doors.Request.post("/api/v1/workflows/bindings", "{\"node\":" + V11Doors.q(DESK) + ",\"definition\":" + V11Doors.q(flow)
                + ",\"reason\":\"Desk papers are reviewed.\"}"), "nora", "coco");
        JsonNode up = F.publish(mvc, "anna", PAPER, V8Fixture.doc("Desk Paper", "The desk paper caps the limit at EUR 3,000,000."), null, null, "HELD");
        String card = up.path("cardId").asText();
        String run = V8Fixture.one(ds, "SELECT run_id::text FROM workflow_runs WHERE card_id = '" + card + "'");
        assertNotNull(run);
        assertFalse(d.get("rita", "/api/v1/editions?volume=" + V11Doors.enc(PAPER)).raw().contains(card), "held: readers see nothing");
        assertEquals(409, d.post("anna", "/api/v1/workflows/runs/" + run + "/approve", "{}").status(), "the author may not approve");
        V11Bank.ok(d.post("cur1", "/api/v1/workflows/runs/" + run + "/approve", "{}"), "the first step");
        assertFalse(d.get("rita", "/api/v1/editions?volume=" + V11Doors.enc(PAPER)).raw().contains(card), "one step of two: still held");
        assertEquals(409, d.post("cur1", "/api/v1/workflows/runs/" + run + "/approve", "{}").status(), "one person both steps: refused");
        V11Bank.ok(d.post("cur2", "/api/v1/workflows/runs/" + run + "/approve", "{}"), "the second step, by another person");
        assertTrue(d.get("rita", "/api/v1/editions?volume=" + V11Doors.enc(PAPER)).raw().contains(card), "approved: published");
    }
}
