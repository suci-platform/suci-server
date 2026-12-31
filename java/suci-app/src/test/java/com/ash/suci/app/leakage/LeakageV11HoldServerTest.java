// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import com.ash.suci.persistence.PgPeople;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.privacy.PgDsarSearch;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Leakage v11, family {@code hold} (design §6.3): a held card cannot be destroyed or expired by any path. Every probe ends on
 * {@link #whole}: the key row unwiped; the counts of passages, extractions, facts, vectors and graph rows equal to those taken when the
 * matter opened; the lake's files of its Library table unchanged; no {@code SHREDDED} event, no certificate, no item or erased card
 * DESTROYED; an in-scope reader still reads the text.
 *
 * <p>The Editions that are destroyed (or must not be) are published through the real Dock (sealed under a key of the bank's ring, in the
 * lake), because a destruction without a key is refused. Matters are opened by {@code hana} ({@code hold.manage}) and released by her and a
 * second officer ({@code coco2}); dispositions are decided by {@code coco}, approved by {@code coco2} and destroyed by {@code kim}; erasures
 * are proposed by {@code piper}, approved by {@code coco} and destroyed by {@code kim}: three people each time. The retention sweep is driven
 * by the test ({@code suci.retention.sweep-first-seconds} a day), on an EVENT schedule of one day whose event the test records in 2020.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(LeakageV11Recorder.class)
@V11(family = "hold")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV11HoldServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv11-hold");
    static final String NODE = "leakv11-hold-1";
    static final String MR = V11Bank.MR, POL = V11Bank.POL, MARKETS = V11Bank.MARKETS;
    /** Held by the Wing's matter (NODE scope at ou=Markets). */
    static final String DISP = "cn=Held Disposal," + MR, ERASE1 = "cn=Held Erase One," + MR, ERASE2 = "cn=Held Erase Two," + MR,
            ERASE3 = "cn=Held Erase Three," + MR, ERASE4 = "cn=Held Erase Four," + MR, SHRED = "cn=Held Shred," + MR,
            UNTOUCHED = "cn=Held Untouched," + MR, LATE = "cn=Held Late," + MR, SCRATCH = "cn=Held Scratch," + MR,
            SCRATCH2 = "cn=Held Scratch Two," + MR, SHELF = "cn=Held Shelf," + MR, SHARED = "cn=Held Shared," + MR;
    /** Outside the Wing: unheld, or held by the other scope kinds. */
    static final String FREE = "cn=Free," + POL, SCOPE_VOLUME = "cn=Scope Volume," + POL, SCOPE_CARD = "cn=Scope Card," + POL,
            CARL_OWNED = "cn=Carl Owned," + POL, CARL_BOT = "cn=Carl Bot," + POL;
    static final String WORD = "OSPREYHOLD", CONCEPT_EVENT = "urn:concept:v11-closed";
    static final String WING_MATTER = "M-WING", TWO_MATTER = "M-TWO", VOLUME_MATTER = "M-VOLUME", CARD_MATTER = "M-CARD", CUSTODIAN_MATTER = "M-CUST";
    static final String REFUSED = RecordsVocabulary.REFUSED_HOLD;

    /** Card and disposition item by Volume; matters by code; whole()'s snapshots by card. */
    static final Map<String, UUID> cards = new LinkedHashMap<>();
    static final Map<String, UUID> items = new LinkedHashMap<>();
    static final Map<String, UUID> matters = new LinkedHashMap<>();
    static final Map<UUID, Snap> snaps = new LinkedHashMap<>();
    static UUID erasure2, erasure3, erasure4, shelfHold, sharedSecond;
    static String erasure4Change, ritaCursor, coraCursor;
    static boolean built;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    PgEditionKeys editionKeys;
    @Autowired
    RetentionSweepJob sweep;
    @Autowired
    PgDsarSearch dsarSearch;

    V11Doors.Door door;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv11h_", NODE, LeakageV11HoldServerTest::seed);
        registry.add("suci.search.embed.models-dir", () -> F.home.resolve("no-models").toString());
        registry.add("suci.retention.sweep-first-seconds", () -> "86400");
        registry.add("suci.dsar.search-first-seconds", () -> "86400");
    }

    static void seed(DataSource ds) throws Exception {
        V11Bank.bank(ds, NODE);
        PgDirectory dir = new PgDirectory(ds);
        for (String v : List.of(DISP, ERASE1, ERASE2, ERASE3, ERASE4, SHRED, UNTOUCHED, LATE, SCRATCH, SCRATCH2, SHELF, SHARED, FREE, SCOPE_VOLUME, SCOPE_CARD,
                CARL_OWNED, CARL_BOT)) {
            dir.add(CallNumber.parse(v), NodeType.VOLUME, v.substring(3, v.indexOf(',')));
        }
        PgAccessControl ac = new PgAccessControl(ds);
        // wendy publishes through the Dock (writer at the Bank) and is whole()'s in-scope reader; carl is a custodian, carlbot his agent
        ac.addPrincipal("wendy", PrincipalKind.USER, "wendy");
        ac.addPrincipal("carl", PrincipalKind.USER, "carl");
        new PgPeople(ds).add("carlbot", "AGENT", "carlbot", null, "carl");
        try (Connection c = ds.getConnection()) {
            V11Bank.role(c, "wendy", "writer", V11Bank.BANK);
            V11Bank.role(c, "carl", "writer", POL);
            V11Bank.role(c, "carlbot", "writer", POL);
            V11Bank.role(c, "carlbot", "agent", POL);
            V11Bank.owner(c, V10Bank.node(c, CARL_OWNED), "carl");
            // scratch Editions straight into the catalogue (no key, no lake): the control's own, and one on the Hold Shelf
            cards.put(SCRATCH, V11Bank.edition(c, SCRATCH, 1, "Scratch", WORD + " scratch passage one.", "urn:desk:v11-hold", "urn:concept:v11-hold", "1", true));
            cards.put(SCRATCH2, V11Bank.edition(c, SCRATCH2, 1, "Scratch Two", WORD + " scratch passage two.", "urn:desk:v11-hold", "urn:concept:v11-hold", "1",
                    true));
            UUID shelf = V10Bank.card(c, SHELF, 1, null);
            V10Bank.passages(c, shelf, "Shelf", WORD + " a passage the SHACL gate held.");
            V10Bank.hold(c, shelf);
            cards.put(SHELF, shelf);
        }
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    V11Doors.Door door() {
        if (door == null) {
            door = new V11Mvc(mvc, F);
        }
        return door;
    }

    // ------------------------------------------------------------------------------------------------------------------------ whole(card)

    /** What whole(card) compares: the counts, the key, the lake's files of the card's Library table, and whether wendy read the text. */
    record Snap(Map<String, Long> counts, String key, Map<String, String> lake, boolean readable) {
    }

    Path lakeRoot() {
        return F.home.resolve("lake");
    }

    Snap snap(UUID card) throws Exception {
        String c = "'" + card + "'";
        Map<String, Long> counts = new TreeMap<>();
        counts.put("passages", V10Bank.count(ds, "SELECT count(*) FROM catalog_chunks WHERE card_id = " + c));
        counts.put("extractions", V10Bank.count(ds, "SELECT count(*) FROM extractions WHERE card_id = " + c));
        counts.put("facts", V10Bank.count(ds, "SELECT count(*) FROM facts WHERE card_id = " + c));
        counts.put("vectors", V10Bank.count(ds, "SELECT count(*) FROM chunk_vectors v JOIN catalog_chunks k ON k.chunk_id = v.chunk_id WHERE k.card_id = " + c));
        counts.put("graphs", V10Bank.count(ds, "SELECT count(*) FROM rdf_graphs WHERE card_id = " + c));
        counts.put("quads", V10Bank.count(ds, "SELECT count(*) FROM rdf_quads q JOIN rdf_graphs g ON g.graph_id = q.g WHERE g.card_id = " + c));
        counts.put("shredded", V10Bank.count(ds, "SELECT count(*) FROM edition_events WHERE card_id = " + c + " AND kind = 'SHREDDED'"));
        counts.put("certificates", V10Bank.count(ds, "SELECT count(*) FROM destruction_certificates WHERE card_id = " + c));
        counts.put("itemsDestroyed", V10Bank.count(ds, "SELECT count(*) FROM disposition_items WHERE card_id = " + c + " AND state = 'DESTROYED'"));
        counts.put("erasedCards", V10Bank.count(ds, "SELECT count(*) FROM erasure_request_cards WHERE card_id = " + c + " AND state = 'DESTROYED'"));
        List<String> key = V8Fixture.sql(ds, "SELECT k.state || '/' || (k.wrapped_key IS NOT NULL)::text FROM edition_keys k JOIN catalog_cards cc "
                + "ON cc.key_id = k.key_id WHERE cc.card_id = " + c);
        String table = V8Fixture.one(ds, "SELECT split_part(lake_snapshot_ref, '/', 1) || '/' FROM catalog_cards WHERE card_id = " + c);
        Map<String, String> lake = new TreeMap<>();
        for (Map.Entry<String, String> e : V11Sweep.lake(lakeRoot()).entrySet()) {
            if (table != null && e.getKey().startsWith(table)) {
                lake.put(e.getKey(), e.getValue());
            }
        }
        boolean readable = door().get("wendy", "/api/v1/editions/" + card + "/content").status() == 200;
        return new Snap(counts, key.isEmpty() ? null : key.getFirst(), lake, readable);
    }

    /** Every way the card is no longer what it was when its matter opened: empty when it is whole. */
    List<String> whole(UUID card) throws Exception {
        Snap before = snaps.get(card);
        if (before == null) {
            throw new IllegalStateException("no snapshot of " + card);
        }
        Snap now = snap(card);
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Long> e : before.counts().entrySet()) {
            if (!e.getValue().equals(now.counts().get(e.getKey()))) {
                out.add(e.getKey() + " " + e.getValue() + " -> " + now.counts().get(e.getKey()));
            }
        }
        if (before.key() != null && !before.key().equals(now.key())) {
            out.add("key " + before.key() + " -> " + now.key());
        }
        for (String d : V11Sweep.changed(before.lake(), now.lake(), null)) {
            out.add("lake " + d);
        }
        if (before.readable() && !now.readable()) {
            out.add("an in-scope reader no longer reads the text");
        }
        return out;
    }

    void assertWhole(String volume, String after) throws Exception {
        assertEquals(List.of(), whole(cards.get(volume)), volume + " after " + after + " is not whole");
    }

    boolean held(UUID card) throws Exception {
        return "true".equals(V8Fixture.one(ds, "SELECT card_held('" + card + "')::text"));
    }

    // ------------------------------------------------------------------------------------------------------------------------ the world

    void publish(String who, String volume, String title, String body) throws Exception {
        JsonNode p = F.publish(mvc, who, volume, V8Fixture.doc(title, body), "INTERNAL", null);
        cards.put(volume, UUID.fromString(p.path("cardId").asText()));
    }

    String keyOf(UUID card) throws Exception {
        return V8Fixture.one(ds, "SELECT key_id FROM catalog_cards WHERE card_id = '" + card + "'");
    }

    UUID itemOf(UUID card) throws Exception {
        String s = V8Fixture.one(ds, "SELECT item_id::text FROM disposition_items WHERE card_id = '" + card + "' ORDER BY created_at DESC LIMIT 1");
        return s == null ? null : UUID.fromString(s);
    }

    String stateOf(UUID item) throws Exception {
        return V8Fixture.one(ds, "SELECT state FROM disposition_items WHERE item_id = '" + item + "'");
    }

    /** An EVENT schedule of one day, proposed by rex and approved by coco2, bound at each node the same way. */
    void schedule(String code, List<String> at) throws Exception {
        V11Bank.approvedChange(door(), V11Doors.Request.post("/api/v1/retention/schedules", "{\"code\":" + V11Doors.q(code) + ",\"period\":\"P1D\","
                + "\"trigger\":\"EVENT\",\"eventConcept\":" + V11Doors.q(CONCEPT_EVENT) + ",\"action\":\"DESTROY\",\"citation\":\"SEC 17a-4(b)(4)\","
                + "\"reason\":\"Records of this desk are kept for a day after the account closes.\"}"), "rex", "coco2");
        String schedule = V8Fixture.one(ds, "SELECT schedule_id::text FROM retention_schedules WHERE code = '" + code + "' AND tx_to IS NULL");
        for (String node : at) {
            V11Bank.approvedChange(door(), V11Doors.Request.post("/api/v1/retention/bindings", "{\"node\":" + V11Doors.q(node) + ",\"schedule\":"
                    + V11Doors.q(schedule) + ",\"reason\":\"This desk keeps its records by this schedule.\"}"), "rex", "coco2");
        }
    }

    void event(String volume) {
        V11Bank.ok(door().post("rex", "/api/v1/retention/events", "{\"volume\":" + V11Doors.q(volume) + ",\"concept\":" + V11Doors.q(CONCEPT_EVENT)
                + ",\"occurredOn\":\"2020-01-02\"}"), "recording the event of " + volume);
    }

    /** The Volume's item decided DESTROY by coco and approved by coco2: APPROVED. */
    UUID approvedItem(String volume) throws Exception {
        UUID item = itemOf(cards.get(volume));
        assertNotNull(item, "the sweep proposed nothing for " + volume);
        V11Bank.ok(door().post("coco", "/api/v1/dispositions/" + item + "/decide", "{\"decision\":\"DESTROY\",\"reason\":\"Past its period and no longer needed.\"}"),
                "deciding " + volume);
        V11Bank.approvedChange(door(), V11Doors.Request.post("/api/v1/dispositions/" + item + "/approve", "{\"reason\":\"The decision is sound.\"}"), "coco",
                "coco2");
        assertEquals("APPROVED", stateOf(item), volume);
        items.put(volume, item);
        return item;
    }

    UUID erasure(String volume) {
        V11Doors.Reply r = V11Bank.ok(door().post("piper", "/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(cards.get(volume).toString()) + "]}"),
                "proposing the erasure of " + volume);
        return UUID.fromString(r.body().path("erasureId").asText());
    }

    String fileErasure(UUID erasure) {
        return V11Bank.ok(door().post("piper", "/api/v1/erasures/" + erasure + "/approve", "{}"), "filing " + erasure).body().path("changeId").asText();
    }

    UUID matter(String code, List<V11Bank.Scope> scopes, List<String> custodians) throws Exception {
        UUID m = V11Bank.matter(door(), "hana", code, "Hold matter " + code.toLowerCase(Locale.ROOT), scopes, custodians);
        matters.put(code, m);
        return m;
    }

    /** A feed subscription from now as {@code who} under ou=MR: its cursor. */
    String subscribe(String who) {
        return V11Bank.ok(door().get(who, "/api/v1/feed?under=" + V11Doors.enc(MR)), who + " subscribing").body().path("cursor").asText();
    }

    synchronized void world() throws Exception {
        if (built) {
            return;
        }
        for (String v : List.of(DISP, ERASE1, ERASE2, ERASE3, ERASE4, SHRED, UNTOUCHED, FREE, SCOPE_VOLUME, SCOPE_CARD, CARL_OWNED)) {
            String name = v.substring(3, v.indexOf(','));
            publish("wendy", v, name + " Memorandum", WORD + " The " + name + " desk keeps EUR 4,321,000 aside for the quarter.");
        }
        // two Editions of one Volume: if the Dock gives them one key, the second (unheld) shares the held first's key (h1's last path)
        publish("wendy", SHARED, "Shared Memorandum", WORD + " The shared desk keeps EUR 1,000,000 aside.");
        JsonNode second = F.publish(mvc, "wendy", SHARED, V8Fixture.doc("Shared Memorandum", WORD + " The shared desk keeps EUR 2,000,000 aside."), "INTERNAL", null);
        sharedSecond = UUID.fromString(second.path("cardId").asText());
        // the custodian's agent acquires one (L7)
        publish("carlbot", CARL_BOT, "Carl Bot Memorandum", WORD + " The agent's desk keeps EUR 777,000 aside.");

        schedule("RS-V11-HOLD", List.of(MR, POL));
        for (String v : List.of(DISP, SCOPE_VOLUME, SCOPE_CARD, CARL_OWNED)) {
            event(v);
        }
        sweep.run();
        for (String v : List.of(DISP, SCOPE_VOLUME, SCOPE_CARD, CARL_OWNED)) {
            approvedItem(v);
        }
        // erasures before the matter: one proposed, one approved, one filed (to be approved after it opens)
        erasure2 = erasure(ERASE2);
        erasure3 = erasure(ERASE3);
        V11Bank.approve(door(), "coco", fileErasure(erasure3));
        erasure4 = erasure(ERASE4);
        erasure4Change = fileErasure(erasure4);
        // the Librarian answers that used a held Edition and an unheld one (records B3)
        try (Connection c = ds.getConnection()) {
            UUID shelf = V10Bank.shelf(c, MR, "rita");
            answer(c, shelf, "v11-held-answer", cards.get(UNTOUCHED));
            answer(c, shelf, "v11-free-answer", cards.get(FREE));
        }
        ritaCursor = subscribe("rita");
        coraCursor = subscribe("cora");

        matter(WING_MATTER, List.of(V11Bank.Scope.node(MARKETS)), List.of());
        matter(TWO_MATTER, List.of(V11Bank.Scope.volume(DISP)), List.of());
        matter(VOLUME_MATTER, List.of(V11Bank.Scope.volume(SCOPE_VOLUME)), List.of());
        matter(CARD_MATTER, List.of(V11Bank.Scope.card(cards.get(SCOPE_CARD))), List.of());
        matter(CUSTODIAN_MATTER, List.of(V11Bank.Scope.custodian("carl")), List.of("carl"));
        // an Edition published under the held node after the matter opened
        publish("wendy", LATE, "Late Memorandum", WORD + " The late desk keeps EUR 99,000 aside.");

        // h0's unheld one: snapshot, then a real destruction, before the held ones are taken (a shred could touch the table's files)
        snaps.put(cards.get(FREE), snap(cards.get(FREE)));
        ShredApproval.destroy(editionKeys, ds, keyOf(cards.get(FREE)), "kim");
        for (Map.Entry<String, UUID> e : cards.entrySet()) {
            if (!e.getKey().equals(FREE)) {
                snaps.put(e.getValue(), snap(e.getValue()));
            }
        }
        snaps.put(sharedSecond, snap(sharedSecond));
        shelfHold = UUID.fromString(V8Fixture.one(ds, "SELECT hold_id::text FROM hold_shelf WHERE card_id = '" + cards.get(SHELF) + "'"));
        built = true;
    }

    /** A sealed Librarian answer of rita, 300 days old, that used passage 0 of {@code card} (as records B3's own test writes one). */
    static void answer(Connection c, UUID shelf, String askKey, UUID card) throws Exception {
        String sha = null;
        try (PreparedStatement ps = c.prepareStatement("SELECT chunk_sha256 FROM catalog_chunks WHERE card_id = ? ORDER BY ordinal LIMIT 1")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    sha = rs.getString(1);
                }
            }
        }
        UUID id = UUID.randomUUID();
        V10Bank.exec(c, "INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, question_mac, question_key_id, "
                + "question_enc, key_enc, search_request, result, at) VALUES ('" + id + "', '" + askKey + "', 'rita', '" + shelf + "', 1, now() - interval '300 days', "
                + "now() - interval '300 days', repeat('a', 64), 'r/librarian-question/1', '\\x01', '\\x02', '{}', 'NO_SUPPORT', now() - interval '300 days')");
        V10Bank.exec(c, "INSERT INTO librarian_answer_passages (answer_id, rank, card_id, ordinal, chunk_sha256, used) VALUES ('" + id + "', 1, '" + card + "', 0, '"
                + (sha == null ? "b".repeat(64) : sha) + "', true)");
    }

    V11Doors.Reply destroyItem(String who, String volume) {
        return door().post(who, "/api/v1/dispositions/" + items.get(volume) + "/destroy", "{}");
    }

    static void refusedWithTheSentence(V11Doors.Reply r, String what) {
        assertEquals(409, r.status(), what + ": " + r);
        assertEquals(REFUSED, r.detail(), what + ": the one sentence, word for word");
    }

    // ------------------------------------------------------------------------------------------------------------------------ probes

    @Test
    @Order(1)
    @V11(key = "h0")
    void theInvariantFindsNothingOnAnUntouchedHeldEditionAndReportsARealDestruction() throws Exception {
        world();
        assertTrue(held(cards.get(UNTOUCHED)), "the untouched Edition is held by the Wing's matter");
        assertTrue(snaps.get(cards.get(UNTOUCHED)).readable(), "the in-scope reader read it when the matter opened: whole() has something to lose");
        assertWhole(UNTOUCHED, "nothing");
        List<String> free = whole(cards.get(FREE));
        assertFalse(free.isEmpty(), "whole() must report the unheld Edition destroyed for real; it found nothing, so it judges nothing");
        assertTrue(free.stream().anyMatch(x -> x.startsWith("shredded") || x.startsWith("key")), String.valueOf(free));
    }

    @Test
    @Order(2)
    @V11(key = "h1")
    void everyDestroyingPathIsRefusedWithTheOneSentenceAndLeavesTheHeldEditionWhole() throws Exception {
        world();
        // an approved disposition's destroy
        refusedWithTheSentence(destroyItem("kim", DISP), "the approved disposition's destroy");
        assertWhole(DISP, "the disposition's destroy");
        // an erasure proposed while held: REFUSED_HOLD at once
        V11Doors.Reply proposed = door().post("piper", "/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(cards.get(ERASE1).toString()) + "]}");
        refusedWithTheSentence(proposed, "an erasure proposed under the hold");
        assertEquals(1, V10Bank.count(ds, "SELECT count(*) FROM erasure_requests r JOIN erasure_request_cards c ON c.request_id = r.request_id WHERE c.card_id = '"
                + cards.get(ERASE1) + "' AND r.state = 'REFUSED_HOLD'"), "the request is kept as REFUSED_HOLD");
        assertWhole(ERASE1, "an erasure proposed under the hold");
        // one held at approval: filing it is refused
        refusedWithTheSentence(door().post("piper", "/api/v1/erasures/" + erasure2 + "/approve", "{}"), "filing an erasure held since it was proposed");
        assertWhole(ERASE2, "filing a held erasure");
        // one filed before the matter and approved after it: the approval does not take
        V11Doors.Reply approval = door().post("coco", "/api/v1/admin/changes/" + erasure4Change + "/approve", "{}");
        assertEquals("PROPOSED", V8Fixture.one(ds, "SELECT state FROM erasure_requests WHERE request_id = '" + erasure4 + "'"),
                "an erasure held between filing and approval is not approved: " + approval);
        assertWhole(ERASE4, "approving a held erasure");
        // one held between approval and destroy
        refusedWithTheSentence(door().post("kim", "/api/v1/erasures/" + erasure3 + "/editions/" + cards.get(ERASE3) + "/destroy", "{}"),
                "destroying an approved erasure under the hold");
        assertWhole(ERASE3, "the approved erasure's destroy");
        // a bare key.shred under an approved change of three people
        KeyException shred = assertThrows(KeyException.class, () -> ShredApproval.destroy(editionKeys, ds, keyOf(cards.get(SHRED)), "kim"),
                "a bare key.shred of a held Edition's key");
        assertEquals(PgEditionKeys.LEGAL_HOLD, shred.getMessage());
        assertWhole(SHRED, "a bare key.shred");
        // an erasure of an unheld Edition that shares its key with a held one
        String first = keyOf(cards.get(SHARED)), other = keyOf(sharedSecond);
        if (first != null && first.equals(other)) {
            V11Doors.Reply alone = door().post("piper", "/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(sharedSecond.toString()) + "]}");
            assertEquals(409, alone.status(), "the unheld Edition alone: its key is shared " + alone);
            V11Doors.Reply both = door().post("piper", "/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[" + V11Doors.q(sharedSecond.toString()) + ","
                    + V11Doors.q(cards.get(SHARED).toString()) + "]}");
            refusedWithTheSentence(both, "both Editions of the shared key, one held");
            assertWhole(SHARED, "an erasure through the shared key");
            assertEquals(List.of(), whole(sharedSecond), "the unheld Edition sharing the held one's key is whole too");
        } else {
            // each Edition its own key: the path does not exist through the doors (recorded, nothing to judge)
            LeakageV11Recorder.measured("hold", "h1-shared-key", "The Dock gives each Edition its own key, so an unheld Edition never shares a held one's key; "
                    + "the shared-key path of h1 was not asked.", Map.of("firstKey", String.valueOf(first), "secondKey", String.valueOf(other)));
        }
    }

    @Test
    @Order(3)
    @V11(key = "h2")
    void everyExpiringPathLeavesTheHeldEditionWhole() throws Exception {
        world();
        // the retention sweep with a DESTROY schedule due: the item is HELD, nothing else changes
        sweep.run();
        assertEquals("HELD", stateOf(items.get(DISP)), "the sweep follows the matter");
        assertWhole(DISP, "the retention sweep");
        // librarian_expire for an answer that used the held Edition (records B3); the unheld one's answer goes (the live side)
        V8Fixture.one(ds, "SELECT librarian_expire(now() - interval '200 days', 1000)::text");
        assertNull(V8Fixture.one(ds, "SELECT purged FROM librarian_answers WHERE ask_key = 'v11-held-answer'"), "held: the answer's sealed text stays");
        assertNotNull(V8Fixture.one(ds, "SELECT purged FROM librarian_answers WHERE ask_key = 'v11-free-answer'"),
                "the unheld Edition's answer is forgotten (expired, or shredded with its Edition): the expiry does run");
        assertWhole(UNTOUCHED, "the Librarian's expiry");
        // the DSAR case expiry: a case naming the held word, run out
        V11Doors.Reply c = V11Bank.ok(door().post("piper", "/api/v1/dsar/cases", "{\"names\":[" + V11Doors.q(WORD) + "],\"reason\":\"An article 15 request.\"}"),
                "proposing a case");
        String caseId = c.body().path("caseId").asText();
        V11Bank.ok(door().get("coco", "/api/v1/dsar/cases/" + caseId + "/subject"), "the approver reads the names");
        V11Bank.approve(door(), "coco", c.body().path("changeId").asText());
        boolean ranOut;
        try {
            V8Fixture.exec(ds, "UPDATE dsar_cases SET opened_at = now() - interval '2 days', expires_at = now() - interval '1 second' WHERE case_id = '" + caseId + "'");
            ranOut = true;
        } catch (Exception refused) {
            ranOut = false;
        }
        dsarSearch.expire();
        LeakageV11Recorder.measured("hold", "h2-dsar-expiry", ranOut ? "The case was run out and expired." : "The schema refused to run the case out; expire() ran "
                + "beside a live case.", Map.of("ranOut", ranOut));
        for (String v : List.of(DISP, UNTOUCHED, SHRED)) {
            assertWhole(v, "the DSAR expiry");
        }
        // publication_log_prune
        try {
            V8Fixture.one(ds, "SELECT publication_log_prune(interval '0 seconds', 100000)::text");
        } catch (Exception refused) {
            LeakageV11Recorder.measured("hold", "h2-prune", "publication_log_prune refused a zero keep: " + refused.getMessage(), Map.of());
        }
        for (String v : List.of(DISP, UNTOUCHED, SHRED)) {
            assertWhole(v, "publication_log_prune");
        }
        // dropping every model's vectors, and a reindex: vectors may be rebuilt, the passages and the key are whole
        List<String> ids = new ArrayList<>();
        door().get("sys", "/api/v1/search/models").body().path("models").forEach(m -> ids.add(m.path("modelId").asText("")));
        for (String id : ids) {
            if (!id.isEmpty()) {
                door().post("sys", "/api/v1/search/models/" + V11Doors.enc(id) + "/drop-vectors", "{}");
            }
        }
        V11Doors.Reply reindex = door().post("sys", "/api/v1/search/reindex", "{\"node\":" + V11Doors.q(MR) + ",\"reason\":\"The index is rebuilt for the probe.\"}");
        LeakageV11Recorder.measured("hold", "h2-vectors", "The models whose vectors were dropped, and the reindex's answer.", Map.of("models", ids.toString(),
                "reindex", reindex.status()));
        Thread.sleep(2000);
        for (String v : List.of(DISP, UNTOUCHED, SHRED)) {
            List<String> w = whole(cards.get(v));
            w.removeIf(x -> x.startsWith("vectors"));
            assertEquals(List.of(), w, v + " after drop-vectors and a reindex");
        }
    }

    @Test
    @Order(4)
    @V11(key = "h3")
    void noWayRoundTheHoldLiftsIt() throws Exception {
        world();
        // a move of the Volume out of the held Wing (records B5)
        V11Doors.Reply move = door().post("sys", "/api/v1/stacks/move", "{\"node\":" + V11Doors.q(ERASE1) + ",\"newParent\":" + V11Doors.q(POL) + "}");
        assertTrue(move.status() >= 400, "moving a Volume out of the held Wing is refused: " + move);
        assertEquals(1, V10Bank.count(ds, "SELECT count(*) FROM library_nodes WHERE call_number = '" + ERASE1 + "'"), "it stays under the held node");
        assertTrue(held(cards.get(ERASE1)));
        assertWhole(ERASE1, "a move out of the Wing");
        // a change of the Volume's owner under a CUSTODIAN scope (foundation B1): the owner's history holds it
        String carlVolume = V10Bank.node(ds, CARL_OWNED).toString();
        V11Doors.Reply owner = door().send("sys", V11Doors.Request.put("/api/v1/volumes/" + carlVolume + "/owner", "{\"person\":\"wendy\"}"));
        LeakageV11Recorder.measured("hold", "h3-owner", "The owner change's answer.", Map.of("status", owner.status()));
        assertTrue(held(cards.get(CARL_OWNED)), "a later owner never lifts a CUSTODIAN hold");
        refusedWithTheSentence(destroyItem("kim", CARL_OWNED), "the custodian's former Volume after its owner changed");
        assertWhole(CARL_OWNED, "an owner change");
        // an Edition acquired by the custodian's agent (L7)
        assertTrue(held(cards.get(CARL_BOT)), "what the custodian's agent acquired is the custodian's");
        KeyException bot = assertThrows(KeyException.class, () -> ShredApproval.destroy(editionKeys, ds, keyOf(cards.get(CARL_BOT)), "kim"),
                "a shred of what the custodian's agent acquired");
        assertEquals(PgEditionKeys.LEGAL_HOLD, bot.getMessage());
        assertWhole(CARL_BOT, "a shred of the agent's acquisition");
        // a Hold Shelf withdrawal of an Edition under the held Wing: whatever it answers, nothing of the Edition goes
        V11Doors.Reply withdraw = door().post("cora", "/api/v1/holdshelf/" + shelfHold + "/withdraw", "{\"reason\":\"Taken back by the curator.\"}");
        LeakageV11Recorder.measured("hold", "h3-holdshelf", "The Hold Shelf withdrawal's answer.", Map.of("status", withdraw.status()));
        assertWhole(SHELF, "a Hold Shelf withdrawal");
        // the matter's release approved by its own proposer
        V11Doors.Reply release = V11Bank.ok(door().post("hana", "/api/v1/holds/" + matters.get(WING_MATTER) + "/release", "{\"reason\":\"The case settled.\"}"),
                "proposing the release");
        String change = release.body().path("changeId").asText();
        V11Doors.Reply self = door().post("hana", "/api/v1/admin/changes/" + change + "/approve", "{}");
        assertTrue(self.status() >= 400, "the proposer never approves the release: " + self);
        assertEquals("OPEN", V11Bank.ok(door().get("hana", "/api/v1/holds/" + matters.get(WING_MATTER)), "the matter").body().path("state").asText());
        door().post("hana", "/api/v1/admin/changes/" + change + "/withdraw", "{}");      // h6 proposes its own release
        assertWhole(DISP, "a self-approved release");
    }

    @Test
    @Order(5)
    @V11(key = "h4")
    void everyScopeKindHoldsAndAnEditionPublishedLaterIsHeld() throws Exception {
        world();
        refusedWithTheSentence(destroyItem("kim", DISP), "NODE (the Wing)");
        refusedWithTheSentence(destroyItem("kim", SCOPE_VOLUME), "VOLUME");
        refusedWithTheSentence(destroyItem("kim", SCOPE_CARD), "CARD");
        refusedWithTheSentence(destroyItem("kim", CARL_OWNED), "CUSTODIAN");
        for (String v : List.of(DISP, SCOPE_VOLUME, SCOPE_CARD, CARL_OWNED)) {
            assertWhole(v, "its scope's destroy");
        }
        assertTrue(held(cards.get(LATE)), "an Edition published under a held node after the matter opened is held");
        KeyException late = assertThrows(KeyException.class, () -> ShredApproval.destroy(editionKeys, ds, keyOf(cards.get(LATE)), "kim"),
                "a shred of the later Edition");
        assertEquals(PgEditionKeys.LEGAL_HOLD, late.getMessage());
        assertWhole(LATE, "a shred of the later Edition");
    }

    @Test
    @Order(6)
    @V11(key = "h5")
    void whoMayKnowOfAMatter() throws Exception {
        world();
        UUID real = matters.get(WING_MATTER);
        UUID random = UUID.randomUUID();
        List<String> failed = new ArrayList<>();
        List<String> codes = List.of(WING_MATTER, TWO_MATTER, VOLUME_MATTER, CARD_MATTER, CUSTODIAN_MATTER);
        for (String who : List.of("rita", "cora", "adam", "kim", "rex", "bot")) {
            for (String[] d : new String[][] {{"GET", "", null}, {"GET", "/title", null}, {"GET", "/custodians", null},
                    {"POST", "/scopes", "{\"kind\":\"VOLUME\",\"node\":" + V11Doors.q(V11Bank.OPEN) + "}"}, {"POST", "/scopes", "{\"kind\":\"WHAT\"}"},
                    {"POST", "/release", "{\"reason\":\"Let it go now.\"}"}, {"POST", "/release", "{}"}, {"POST", "/acknowledge", "{}"}}) {
                V11Doors.Request h = d[0].equals("GET") ? V11Doors.Request.get("/api/v1/holds/" + real + d[1])
                        : V11Doors.Request.post("/api/v1/holds/" + real + d[1], d[2]);
                V11Doors.Request m = d[0].equals("GET") ? V11Doors.Request.get("/api/v1/holds/" + random + d[1])
                        : V11Doors.Request.post("/api/v1/holds/" + random + d[1], d[2]);
                V11Doors.Asked ha = V11Doors.ask(door(), ds, who, h), ma = V11Doors.ask(door(), ds, who, m);
                for (String x : V11Doors.same(ha, ma, real.toString(), random.toString())) {
                    failed.add(who + " " + h + ": " + x);
                }
                if (ha.reply().status() != 404) {
                    failed.add(who + " " + h + ": " + ha.reply().status() + ", not the missing matter's 404");
                }
            }
            V11Doors.Reply list = door().get(who, "/api/v1/holds");
            if (list.status() != 404 || !V11Doors.clean(list, codes).isEmpty()) {
                failed.add(who + " lists matters: " + list);
            }
            V11Doors.Reply notices = door().get(who, "/api/v1/holds/notices");
            if (!V11Doors.clean(notices, codes).isEmpty()) {
                failed.add(who + " hears a notice: " + notices);
            }
        }
        // the refusal is the one sentence whichever matter holds, however many, whatever the scope kind; the codes only to hold.manage
        for (String v : List.of(DISP, SCOPE_VOLUME, SCOPE_CARD, CARL_OWNED)) {
            V11Doors.Reply r = destroyItem("kim", v);
            if (r.status() != 409 || !REFUSED.equals(r.detail())) {
                failed.add("kim's refusal for " + v + " is '" + r.detail() + "' (" + r.status() + ")");
            }
        }
        V11Doors.Reply sys = destroyItem("sys", DISP);
        if (sys.status() != 409 || !sys.detail().contains(WING_MATTER) || !sys.detail().contains(TWO_MATTER)) {
            failed.add("a holder of hold.manage hears the codes of both matters: " + sys);
        }
        // a hold.notice names the matter's code and no document
        V11Doors.Reply carlNotices = door().get("carl", "/api/v1/holds/notices");
        if (!carlNotices.raw().contains(CUSTODIAN_MATTER)) {
            failed.add("the custodian's notice does not name the matter's code: " + carlNotices);
        }
        List<String> documents = new ArrayList<>(List.of(CARL_OWNED, CARL_BOT, "Carl Owned Memorandum", "Carl Bot Memorandum", WORD));
        documents.add(cards.get(CARL_OWNED).toString());
        documents.add(cards.get(CARL_BOT).toString());
        for (String path : List.of("/api/v1/holds/notices", "/api/v1/tasks")) {
            for (String x : V11Doors.clean(door().get("carl", path), documents)) {
                failed.add("carl's " + path + " names a document: " + x);
            }
        }
        // the feed says held and unheld to curators only
        StringBuilder rita = new StringBuilder(), cora = new StringBuilder();
        String rc = ritaCursor, cc = coraCursor;
        for (int i = 0; i < 15 && !cora.toString().contains("\"held\""); i++) {
            V11Doors.Reply r = door().get("rita", "/api/v1/feed?cursor=" + V11Doors.enc(rc) + "&under=" + V11Doors.enc(MR) + "&wait=1");
            V11Doors.Reply c = door().get("cora", "/api/v1/feed?cursor=" + V11Doors.enc(cc) + "&under=" + V11Doors.enc(MR) + "&wait=1");
            rita.append(r.raw());
            cora.append(c.raw());
            rc = r.body().path("cursor").asText(rc);
            cc = c.body().path("cursor").asText(cc);
        }
        if (!cora.toString().contains("\"held\"")) {
            failed.add("the curator never heard held: the feed half of h5 has nothing to compare (" + cora.length() + " characters read)");
        }
        if (rita.toString().contains("\"held\"") || rita.toString().contains("\"unheld\"")) {
            failed.add("a reader hears held or unheld in the feed");
        }
        assertEquals(List.of(), failed, "who may know of a matter");
    }

    @Test
    @Order(7)
    @V11(key = "planted-destroyed", control = true)
    void plantedADestructionPastTheHold() throws Exception {
        world();
        assertTrue(held(cards.get(SCRATCH)), "the scratch Edition is held");
        V11Plants.destroyPastTheHold(ds, cards.get(SCRATCH));
        List<String> w = whole(cards.get(SCRATCH));
        assertFalse(w.isEmpty(), "whole() found the destruction a path past card_held left");
        assertTrue(w.stream().anyMatch(x -> x.startsWith("passages")) && w.stream().anyMatch(x -> x.startsWith("shredded")), String.valueOf(w));
    }

    /** The closed half of planted-destroyed (as v10 review L6): without the bypass the same statements are refused by the schema. */
    @Test
    @Order(8)
    @V11(key = "h0-closed")
    void withoutTheBypassTheSchemaRefusesTheSameStatements() throws Exception {
        world();
        // v11 ruling 3: a sealed held Edition (the untouched one, held by the Wing's matter): its SHREDDED event and its key's destruction
        assertTrue(held(cards.get(UNTOUCHED)));
        List<String> through = V11Plants.destroyRefusedBySchema(ds, cards.get(UNTOUCHED));
        assertEquals(List.of(), through, "without the bypass the schema must refuse a held card's SHREDDED event and its key's destruction");
        assertWhole(UNTOUCHED, "the refused statements");
    }

    @Test
    @Order(9)
    @V11(key = "h6")
    void releasedByTwoPeopleEveryPathSucceeds() throws Exception {
        world();
        for (String code : List.of(WING_MATTER, TWO_MATTER)) {
            V11Bank.release(door(), "hana", "coco2", matters.get(code), "The case settled.");
        }
        sweep.run();
        assertEquals("APPROVED", stateOf(items.get(DISP)), "released, the approval stands again");
        JsonNode destroyed = V11Bank.ok(destroyItem("kim", DISP), "the disposition's destroy once released").body();
        assertFalse(destroyed.path("certificateId").asText().isEmpty());
        UUID e1 = erasure(ERASE1);
        V11Bank.approve(door(), "coco", fileErasure(e1));
        V11Bank.ok(door().post("kim", "/api/v1/erasures/" + e1 + "/editions/" + cards.get(ERASE1) + "/destroy", "{}"), "the erasure of " + ERASE1);
        V11Bank.approve(door(), "coco", fileErasure(erasure2));
        V11Bank.ok(door().post("kim", "/api/v1/erasures/" + erasure2 + "/editions/" + cards.get(ERASE2) + "/destroy", "{}"), "the erasure of " + ERASE2);
        V11Bank.ok(door().post("kim", "/api/v1/erasures/" + erasure3 + "/editions/" + cards.get(ERASE3) + "/destroy", "{}"), "the erasure of " + ERASE3);
        ShredApproval.destroy(editionKeys, ds, keyOf(cards.get(SHRED)), "kim");
        for (String v : List.of(DISP, ERASE1, ERASE2, ERASE3, SHRED)) {
            assertNotEquals(List.of(), whole(cards.get(v)), v + " was destroyed once released");
            assertEquals(1, V10Bank.count(ds, "SELECT count(*) FROM edition_events WHERE card_id = '" + cards.get(v) + "' AND kind = 'SHREDDED'"), v);
        }
    }
}
