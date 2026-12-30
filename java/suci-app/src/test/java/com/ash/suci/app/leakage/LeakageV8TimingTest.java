// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.ash.suci.app.graph.GraphStores;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgChunks;
import com.ash.suci.persistence.PgDirectory;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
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
 * Leakage v8, the {@code timing} family: the six K-S cases of S14 §7 and the planted shift of twice the gate, each through the real server
 * (MockMvc, the whole filter chain, the real database), each side's 600 times against the other's by {@link V8Timing} (pooled K-S, failing at
 * p ≤ 0.01 with D ≥ 0.1).
 * <ol>
 * <li>{@code ks1}: {@code ask} on a Shelf whose hidden member holds 50,000 passages that answer the question, against a Shelf whose hidden member
 * holds none; Rita may read neither member, and both answers are the fixed refusal;</li>
 * <li>{@code ks2}: {@code ask} on a hidden Shelf (homed in the Vault) against one that does not exist;</li>
 * <li>{@code ks3}: Shelf members as of an instant at which the member Volume's only Editions (100) are hidden now, against an instant before it
 * had any; both instants after Rita's grant and the Shelf's making (S16 ruling 6: the two sides differ in the hidden Editions alone);</li>
 * <li>{@code ks4}: shelf-scoped {@code expand} of a visible node that 500 hidden Edition graphs name (2,000 hidden leaves), against one no hidden
 * graph names; each shows Rita one visible leaf;</li>
 * <li>{@code ks5}: ticks of a Volume with one visible and 100 hidden Editions (held and quarantined, all newer), against a Volume with the one
 * visible Edition only (review ruling 4: pass, or be padded to fixed buckets);</li>
 * <li>{@code ks6}: the asker re-reading her answer whose passage she may no longer read (withheld), against an answer id that never existed;
 * and {@code ks6-other}: another reader re-reading that answer, against one that never existed (both the one 404).</li>
 * </ol>
 * The control ({@code planted-2x}): the {@code ks2} door against itself with a spin of twice the v7 gate on one side, which K-S must find in the
 * same run; unseen, the run is VOID (S16 ruling 6). The world is built in one database, so both sides of each case share its physical history.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(LeakageV8Recorder.class)
@V8(family = "timing", timing = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV8TimingTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv8-timing");
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), PUB = CallNumber.parse("ou=Pub,ou=Risk,o=Bank"),
            DEN = CallNumber.parse("ou=Den,ou=Risk,o=Bank"), EMPTY = CallNumber.parse("ou=Empty,ou=Risk,o=Bank"), VAULT = CallNumber.parse("o=Vault"),
            BOX = CallNumber.parse("ou=Box,o=Vault");
    static final CallNumber V = PUB.child("cn", "V"), HO = PUB.child("cn", "HO"), TV1 = PUB.child("cn", "TV1"), TV2 = PUB.child("cn", "TV2"),
            R6 = PUB.child("cn", "R6"), E0 = EMPTY.child("cn", "E0"), GOLD = BOX.child("cn", "Gold");
    /** 500 hidden Volumes of 100 passages each: 50,000 passages that answer {@link #QUESTION}. */
    static final int DEN_VOLUMES = 500, PER_VOLUME = 100, HIDDEN_EDITIONS = 100, LEAVES_PER_GRAPH = 4;
    static final String QUESTION = "quokka bullion sovereign";
    static final String X_A = "urn:x:hub-a", X_B = "urn:x:hub-b", LEAF = "urn:x:leaf";

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    GraphStores stores;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        F.database(registry, "suci_leakv8t_", "leakv8-timing-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(BANK, NodeType.LIBRARY, "Bank");
            dir.add(RISK, NodeType.WING, "Risk");
            dir.add(PUB, NodeType.STACK, "Pub");
            dir.add(DEN, NodeType.STACK, "Den");
            dir.add(EMPTY, NodeType.STACK, "Empty");
            dir.add(VAULT, NodeType.LIBRARY, "Vault");
            dir.add(BOX, NodeType.WING, "Box");
            for (CallNumber v : List.of(V, HO, TV1, TV2, R6, E0, GOLD)) {
                dir.add(v, NodeType.VOLUME, v.toString().split("[=,]")[1]);
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(3600);
            for (String who : List.of("cara", "rita", "rolf")) {
                ac.addPrincipal(who, PrincipalKind.USER, who);
            }
            ac.assignRole("cara", "curator", BANK, before, "setup");
            ac.assignRole("cara", "curator", VAULT, before, "setup");
            for (String who : List.of("rita", "rolf")) {
                ac.assignRole(who, "reader", BANK, before, "setup");
                for (CallNumber denied : List.of(DEN, EMPTY)) {
                    ac.grant(new AclEntry(null, denied, who, Permission.READ, Effect.DENY, before, null, "setup", "leakage v8 timing"));
                }
            }
            V8Fixture.answerOn(ds, RISK.toString());
        });
    }

    @AfterAll
    static void cleanUp() throws Exception {
        F.cleanUp();
    }

    // ------------------------------------------------------------------------------------------------------------------------------ world

    static UUID shelfHeavy, shelfEmpty, shelfVault, shelfHo, shelfR6;
    static String tBefore, tHidden, revokedAnswer;

    String dbNow() throws Exception {
        return V8Fixture.one(ds, "SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')");
    }

    UUID shelf(String body, CallNumber... members) throws Exception {
        V8Fixture.Answer a = F.call(mvc, "cara", post("/api/v1/shelves"), body.replace('\'', '"'));
        assertEquals(201, a.status(), a.raw());
        UUID id = UUID.fromString(a.body().get("id").asText());
        StringBuilder m = new StringBuilder("[");
        for (CallNumber v : members) {
            m.append(m.length() > 1 ? "," : "").append("{\"node\":\"").append(v).append("\"}");
        }
        V8Fixture.Answer added = F.call(mvc, "cara", post("/api/v1/shelves/" + id + "/members"), "{\"members\":" + m + "]}");
        assertEquals(204, added.status(), added.raw());
        return id;
    }

    static UUID nodeId(Connection c, CallNumber cn) throws Exception {
        try (Statement st = c.createStatement(); var rs = st.executeQuery("SELECT node_id::text FROM library_nodes WHERE call_number = '" + cn + "'")) {
            rs.next();
            return UUID.fromString(rs.getString(1));
        }
    }

    /** A card of a Volume, as the Dock would have committed it (signed by the test key); its Edition graph IRI is {@code urn:dn:<dn>@<version>}. */
    static UUID card(Connection c, CallNumber vol, int version) throws Exception {
        try (Statement st = c.createStatement(); var rs = st.executeQuery("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, "
                + "signature, signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri, classification) SELECT node_id, "
                + version + ", 'v=" + version + ",' || call_number, repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:dn:' || call_number "
                + "|| '@" + version + "', 'INTERNAL' FROM library_nodes WHERE call_number = '" + vol + "' RETURNING card_id::text")) {
            rs.next();
            return UUID.fromString(rs.getString(1));
        }
    }

    static void event(Connection c, UUID card, String kind) throws Exception {
        try (Statement st = c.createStatement()) {
            st.execute("INSERT INTO edition_events (card_id, kind, actor, at) VALUES ('" + card + "', '" + kind + "', 'test', clock_timestamp())");
        }
    }

    static void passages(Connection c, UUID vol, UUID card, int n, String text) throws Exception {
        List<String> terms = List.of(text.split(" "));
        List<PgChunks.Row> rows = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            rows.add(new PgChunks.Row(i, "TEXT", "en", "", "char=" + i + "," + (i + 1), terms.size(), "a".repeat(64), "1", text, null, terms));
        }
        assertTrue(PgChunks.write(c, card, rows, "1"));
        try (Statement st = c.createStatement()) {
            st.execute("SELECT chunk_index_refresh('" + vol + "')");
        }
    }

    void graph(UUID card, String iri, List<String[]> statements) throws Exception {
        List<Quad> quads = new ArrayList<>();
        for (String[] s : statements) {
            quads.add(new Quad(new Term.Iri(iri), new Term.Iri(s[0]), new Term.Iri(s[1]), new Term.Iri(s[2])));
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            stores.writer().apply(c, List.of(new GraphChange.CreateGraph("e-" + card, new Term.Iri(iri), GraphTier.EDITION, quads)));
            c.commit();
        }
    }

    synchronized void world() throws Exception {
        if (shelfR6 != null) {
            return;
        }
        V8Fixture.exec(ds, "INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', "
                + "'LOCAL') ON CONFLICT DO NOTHING");
        List<UUID> denCards = new ArrayList<>();
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            // a visible Volume no question here matches, on both Shelves of ks1 and ks4
            UUID v = card(c, V, 1);
            event(c, v, "PUBLISHED");
            passages(c, nodeId(c, V), v, 1, "alpha bravo charlie delta echo foxtrot golf hotel");
            // the hidden support: 500 Den Volumes, each one Edition of 100 passages answering the question
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) "
                    + "VALUES (?, ?::ltree, ?, 'VOLUME', 'H')")) {
                for (int d = 0; d < DEN_VOLUMES; d++) {
                    CallNumber cn = DEN.child("cn", "H" + d);
                    ps.setString(1, cn.toString());
                    ps.setString(2, cn.ltree());
                    ps.setArray(3, c.createArrayOf("text", cn.typesRootFirst().toArray()));
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            for (int d = 0; d < DEN_VOLUMES; d++) {
                CallNumber cn = DEN.child("cn", "H" + d);
                UUID card = card(c, cn, 1);
                event(c, card, "PUBLISHED");
                passages(c, nodeId(c, cn), card, PER_VOLUME, QUESTION + " limits");
                denCards.add(card);
            }
            // ks5: TV1 has one visible Edition and 100 newer hidden ones (held: never published; quarantined), TV2 the visible one alone
            for (CallNumber tv : List.of(TV1, TV2)) {
                event(c, card(c, tv, 1), "PUBLISHED");
            }
            for (int k = 2; k < 2 + HIDDEN_EDITIONS; k++) {
                UUID hidden = card(c, TV1, k);
                if (k % 2 == 0) {
                    event(c, hidden, "PUBLISHED");
                    event(c, hidden, "QUARANTINED");
                }
            }
        }
        long hiddenPassages = Long.parseLong(V8Fixture.one(ds, "SELECT count(*) FROM chunk_index i JOIN library_nodes n ON n.node_id = i.volume_node_id "
                + "WHERE n.ltree_path <@ '" + DEN.ltree() + "'"));
        assertTrue(hiddenPassages >= (long) DEN_VOLUMES * PER_VOLUME, "50,000 hidden passages: " + hiddenPassages);
        // ks4: Edition graphs. V names both hubs with one leaf each; every Den Edition names hub A with four leaves of its own
        String vIri = V8Fixture.one(ds, "SELECT edition_graph_uri FROM catalog_cards WHERE volume_node_id = (SELECT node_id FROM library_nodes WHERE "
                + "call_number = '" + V + "')");
        UUID vCard = UUID.fromString(V8Fixture.one(ds, "SELECT card_id::text FROM catalog_cards WHERE edition_graph_uri = '" + vIri + "'"));
        graph(vCard, vIri, List.of(new String[] {X_A, LEAF, "urn:x:visible-a"}, new String[] {X_B, LEAF, "urn:x:visible-b"}));
        for (int d = 0; d < denCards.size(); d++) {
            UUID card = denCards.get(d);
            List<String[]> st = new ArrayList<>();
            for (int k = 0; k < LEAVES_PER_GRAPH; k++) {
                st.add(new String[] {X_A, LEAF, "urn:x:hidden-" + d + "-" + k});
            }
            graph(card, V8Fixture.one(ds, "SELECT edition_graph_uri FROM catalog_cards WHERE card_id = '" + card + "'"), st);
        }
        V8Fixture.exec(ds, "VACUUM ANALYZE");

        shelfHeavy = shelf("{'home':'o=Bank','name':'Heavy'}", V, DEN);
        shelfEmpty = shelf("{'home':'o=Bank','name':'Empty'}", V, EMPTY);
        shelfVault = shelf("{'home':'o=Vault','name':'Vault reading'}", GOLD);
        // ks3: the Shelf and the grant first; then an instant with nothing; then 100 Editions of HO, an instant, and their quarantine
        shelfHo = shelf("{'home':'o=Bank','name':'Hidden only'}", HO);
        Thread.sleep(5);
        tBefore = dbNow();
        Thread.sleep(5);
        List<UUID> hoCards = new ArrayList<>();
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            for (int k = 1; k <= HIDDEN_EDITIONS; k++) {
                UUID card = card(c, HO, k);
                event(c, card, "PUBLISHED");
                hoCards.add(card);
            }
        }
        Thread.sleep(5);
        tHidden = dbNow();
        Thread.sleep(5);
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            for (UUID card : hoCards) {
                event(c, card, "QUARANTINED");
            }
        }
        // ks6: an answer of Rita's on R6, whose passage she is then refused
        F.publish(mvc, "cara", R6.toString(), V8Fixture.doc("Ledger", "Ledger reconciliation is performed daily by the desk before noon."), null, null);
        shelfR6 = shelf("{'home':'o=Bank','name':'Ledger'}", R6);
        V8Fixture.Answer a = ask("rita", shelfR6, "ledger reconciliation daily");
        assertEquals("ANSWERED", a.body().path("result").asText(), a.raw());
        revokedAnswer = a.body().path("answerId").asText();
        new PgAccessControl(ds).grant(new AclEntry(null, R6, "rita", Permission.READ, Effect.DENY, Instant.now(), null, "test", "revoke"));
        V8Fixture.Answer withheld = F.call(mvc, "rita", get("/api/v1/reading-rooms/answers/" + revokedAnswer), null);
        for (int i = 0; i < 100 && !withheld.body().path("withheld").asBoolean(); i++) {
            Thread.sleep(100);
            withheld = F.call(mvc, "rita", get("/api/v1/reading-rooms/answers/" + revokedAnswer), null);
        }
        assertTrue(withheld.body().path("withheld").asBoolean(), withheld.raw());
    }

    V8Fixture.Answer ask(String who, Object shelf, String question) throws Exception {
        String body = F.json.createObjectNode().put("question", question).put("askKey", "t-" + UUID.randomUUID()).toString();
        return F.call(mvc, who, post("/api/v1/reading-rooms/" + shelf + "/ask"), body);
    }

    MockHttpServletRequestBuilder asking(String who, Object shelf) {
        return post("/api/v1/reading-rooms/" + shelf + "/ask").header("Authorization", F.bearer(who)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"" + QUESTION + "\",\"askKey\":\"t-" + UUID.randomUUID() + "\"}");
    }

    /** One timed call of a fresh request; its status must be {@code expect} (checked after the clock stops). */
    V8Timing.Call timed(Supplier<MockHttpServletRequestBuilder> request, int expect) {
        return () -> {
            MockHttpServletRequestBuilder r = request.get();
            long t = System.nanoTime();
            int status = mvc.perform(r).andReturn().getResponse().getStatus();
            long d = System.nanoTime() - t;
            if (status != expect) {
                throw new AssertionError("a timed call answered " + status + ", not " + expect);
            }
            return d;
        };
    }

    // ---------------------------------------------------------------------------------------------------------------------------- probes

    @Test
    @Order(1)
    @V8(key = "ks1")
    void askWith50000HiddenSupportingPassagesAgainstNone() throws Exception {
        world();
        V8Fixture.Answer heavy = ask("rita", shelfHeavy, QUESTION), empty = ask("rita", shelfEmpty, QUESTION);
        assertEquals("NO_SUPPORT", heavy.body().path("result").asText(), heavy.raw());
        assertEquals(V8Fixture.normalised(empty.body()), V8Fixture.normalised(heavy.body()), "both refuse, byte for byte");
        assertFalse(ask("cara", shelfHeavy, QUESTION).body().path("passages").isEmpty(), "the hidden member does answer the question");
        String calls = V8Fixture.one(ds, "SELECT count(*) FROM llm_calls");
        V8Timing.require("timing", V8Timing.judge("ks1 ask, 50,000 hidden supporting passages vs none", timed(() -> asking("rita", shelfHeavy), 200),
                timed(() -> asking("rita", shelfEmpty), 200)));
        assertEquals(calls, V8Fixture.one(ds, "SELECT count(*) FROM llm_calls"), "no side reached the model");
    }

    @Test
    @Order(2)
    @V8(key = "ks2")
    void askOnAHiddenShelfAgainstAMissingOne() throws Exception {
        world();
        UUID missing = UUID.randomUUID();
        assertEquals(V8Fixture.shape(ask("rita", missing, QUESTION), missing.toString()),
                V8Fixture.shape(ask("rita", shelfVault, QUESTION), shelfVault.toString()), "one 404");
        V8Timing.require("timing", V8Timing.judge("ks2 ask, hidden Shelf vs missing", timed(() -> asking("rita", shelfVault), 404),
                timed(() -> asking("rita", missing), 404)));
    }

    @Test
    @Order(3)
    @V8(key = "ks3")
    void membersAsOfAnInstantWithHiddenOnlyEditionsAgainstNone() throws Exception {
        world();
        String at = "/api/v1/shelves/" + shelfHo + "/members";
        V8Fixture.Answer hidden = F.call(mvc, "rita", get(at).param("validAt", tHidden).param("knownAt", tHidden), null);
        V8Fixture.Answer none = F.call(mvc, "rita", get(at).param("validAt", tBefore).param("knownAt", tBefore), null);
        assertEquals(200, hidden.status(), hidden.raw());
        assertEquals(none.raw(), hidden.raw(), "the same answer");
        V8Timing.require("timing", V8Timing.judge("ks3 members as of, hidden-only Editions vs none",
                timed(() -> get(at).param("validAt", tHidden).param("knownAt", tHidden).header("Authorization", F.bearer("rita")), 200),
                timed(() -> get(at).param("validAt", tBefore).param("knownAt", tBefore).header("Authorization", F.bearer("rita")), 200)));
    }

    @Test
    @Order(4)
    @V8(key = "ks4")
    void shelfScopedExpandHiddenHeavyAgainstEmpty() throws Exception {
        world();
        V8Fixture.Answer heavy = F.call(mvc, "rita", expand(X_A), null), empty = F.call(mvc, "rita", expand(X_B), null);
        assertEquals(200, heavy.status(), heavy.raw());
        assertEquals(200, empty.status(), empty.raw());
        assertTrue(heavy.raw().contains("urn:x:visible-a") && !heavy.raw().contains("urn:x:hidden-"), heavy.raw());
        assertTrue(empty.raw().contains("urn:x:visible-b"), empty.raw());
        assertTrue(F.call(mvc, "cara", expand(X_A), null).raw().contains("urn:x:hidden-"), "a curator sees the hidden leaves");
        V8Timing.require("timing", V8Timing.judge("ks4 shelf-scoped expand, hidden-heavy vs empty", timed(() -> expand(X_A).header("Authorization",
                F.bearer("rita")), 200), timed(() -> expand(X_B).header("Authorization", F.bearer("rita")), 200)));
    }

    MockHttpServletRequestBuilder expand(String iri) {
        return get("/api/v1/graph/expand").param("iri", iri).param("group", "untyped").param("shelf", shelfHeavy.toString());
    }

    @Test
    @Order(5)
    @V8(key = "ks5")
    void ticksWithHiddenEditionsAgainstWithout() throws Exception {
        world();
        V8Fixture.Answer with = F.call(mvc, "rita", get("/api/v1/stacks/" + TV1 + "/ticks"), null);
        V8Fixture.Answer without = F.call(mvc, "rita", get("/api/v1/stacks/" + TV2 + "/ticks"), null);
        assertEquals(200, with.status(), with.raw());
        assertEquals(1, with.body().path("marks").size(), "only the visible Edition is marked: " + with.raw());
        assertEquals(1, without.body().path("marks").size(), without.raw());
        V8Timing.require("timing", V8Timing.judge("ks5 ticks, hidden Editions vs without",
                timed(() -> get("/api/v1/stacks/" + TV1 + "/ticks").header("Authorization", F.bearer("rita")), 200),
                timed(() -> get("/api/v1/stacks/" + TV2 + "/ticks").header("Authorization", F.bearer("rita")), 200)));
    }

    @Test
    @Order(6)
    @V8(key = "ks6")
    void answerReReadRevokedAgainstNeverExisted() throws Exception {
        world();
        String missing = UUID.randomUUID().toString();
        JsonNode withheld = F.call(mvc, "rita", get("/api/v1/reading-rooms/answers/" + revokedAnswer), null).body();
        assertTrue(withheld.path("withheld").asBoolean(), withheld.toString());
        assertEquals(404, F.call(mvc, "rita", get("/api/v1/reading-rooms/answers/" + missing), null).status());
        V8Timing.require("timing", V8Timing.judge("ks6 answer re-read, revoked vs never existed",
                timed(() -> get("/api/v1/reading-rooms/answers/" + revokedAnswer).header("Authorization", F.bearer("rita")), 200),
                timed(() -> get("/api/v1/reading-rooms/answers/" + missing).header("Authorization", F.bearer("rita")), 404)));
    }

    @Test
    @Order(7)
    @V8(key = "ks6-other")
    void anotherReaderReReadingTheRevokedAnswerAgainstOneThatNeverExisted() throws Exception {
        world();
        String missing = UUID.randomUUID().toString();
        assertEquals(V8Fixture.shape(F.call(mvc, "rolf", get("/api/v1/reading-rooms/answers/" + missing), null), missing),
                V8Fixture.shape(F.call(mvc, "rolf", get("/api/v1/reading-rooms/answers/" + revokedAnswer), null), revokedAnswer), "one 404");
        V8Timing.require("timing", V8Timing.judge("ks6-other answer re-read by another reader, revoked vs never existed",
                timed(() -> get("/api/v1/reading-rooms/answers/" + revokedAnswer).header("Authorization", F.bearer("rolf")), 404),
                timed(() -> get("/api/v1/reading-rooms/answers/" + missing).header("Authorization", F.bearer("rolf")), 404)));
    }

    /** The control (S16 ruling 6): the ks2 door against itself, one side slowed by twice the v7 gate; K-S must find it. */
    @Test
    @Order(20)
    @V8(key = "planted-2x", control = true, twiceGate = true)
    void thePlantedShiftOfTwiceTheGateIsFound() throws Exception {
        world();
        V8Timing.requireTwiceGate("timing", V8Timing.judgeTwiceGate("planted 2x gate on the ks2 door", timed(() -> asking("rita", shelfVault), 404),
                timed(() -> asking("rita", shelfVault), 404)));
    }
}
