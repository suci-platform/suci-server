// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.ash.suci.app.search.EmbedPolicies;
import com.ash.suci.app.search.FakeEmbeddingsServer;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.embed.hosted.Canary;
import com.ash.suci.embed.hosted.HostedIdentity;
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
import java.util.Locale;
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
 * Leakage v9, the {@code timing} family (S15 §7), through the real server (MockMvc, the whole filter chain, the real database) with a hosted
 * model of 1024 dimensions in use at {@link FakeEmbeddingsServer} on the loopback address (enough threads that it never queues a call). Each
 * probe is judged by {@link V9Timing}: the order-balanced paired shift of the medians within max(0.5 ms, 2%), K-S beside it.
 * <ol>
 * <li>{@code t2}: a reader's search (words and meaning) over a Wing holding 5,000 passages kept inside by policy (no hosted vectors), against
 * the same search over a Wing whose Stack holds none; both Wings' visible Stacks are identical, and so are the answers;</li>
 * <li>{@code t3}: the meaning lane at 1024 on a carved scope (a Wing less a denied Stack), the denied Stack holding 5,000 passages with vectors
 * (many the query's own vector), against the same Wing shape whose denied Stack is empty; the same answers;</li>
 * <li>{@code t4}: a policy read on a hidden node against a missing one, by an administrator of another Library (both the one 404);
 * {@code t4w}: the same for a write (review L9 of s15-models: the existence and the reach are both read before either is tested);</li>
 * <li>the control {@code planted-2x}: the {@code t4} door against itself with twice the gate on one side, which the gate must find in the same
 * run (S16 ruling 6); unseen, the run is VOID.</li>
 * </ol>
 * The first, 10,000 hidden passages published and embedded while a reader searches, is {@link LeakageV9BacklogTimingTest}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(LeakageV9Recorder.class)
@V9(family = "timing", timing = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV9TimingTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv9-timing");
    static final int DIMS = 1024, KEPT_VOLUMES = 5, HIDDEN_VOLUMES = 50, PER_VOLUME = 100, VISIBLE_VOLUMES = 10, VISIBLE_PER = 5;
    static final String MODEL = "fake-embed-v9t";
    static final String IDENTITY = "{\"kind\":\"hosted\",\"protocol\":\"openai-embeddings/1\",\"family\":\"fake\",\"model\":\"" + MODEL + "\",\"revision\":\"1\","
            + "\"dimensions\":1024,\"maxInputChars\":4000}";
    static final String QUERY = "sovereign exposure limits for the rates desk";
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank");
    /** t2: W2A holds the visible Stack and the kept-inside Stack; W2B the same visible Stack and an empty one. */
    static final CallNumber W2A = RISK.child("ou", "KeptA"), W2B = RISK.child("ou", "KeptB");
    /** t3: W3A holds the visible Stack and a denied Stack full of vectors; W3B the same visible Stack and an empty denied one. */
    static final CallNumber W3A = RISK.child("ou", "DenA"), W3B = RISK.child("ou", "DenB");
    static final CallNumber VAULT = CallNumber.parse("o=Vault"), BOX = CallNumber.parse("ou=Box,o=Vault"), GHOST = CallNumber.parse("ou=Ghost,o=Vault");

    static FakeEmbeddingsServer fake;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        fake = new FakeEmbeddingsServer(DIMS, 32);
        HostedIdentity identity = HostedIdentity.parse(IDENTITY);
        F.database(registry, "suci_leakv9t_", "leakv9-timing-1", ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(BANK, NodeType.LIBRARY, "Bank");
            dir.add(RISK, NodeType.WING, "Risk");
            for (CallNumber w : List.of(W2A, W2B, W3A, W3B)) {
                dir.add(w, NodeType.WING, w.rdns().getFirst().value());
                dir.add(w.child("ou", "Pub"), NodeType.STACK, "Pub");
                dir.add(w.child("ou", "Side"), NodeType.STACK, "Side");
            }
            dir.add(VAULT, NodeType.LIBRARY, "Vault");
            dir.add(BOX, NodeType.WING, "Box");
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                c.setAutoCommit(true);
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO embed_models (model_id, kind, sha256, identity, canary, dimensions, licence, added_by) "
                        + "VALUES (?, 'hosted', ?, ?::jsonb, ?::jsonb, ?, 'test', 'test')")) {
                    ps.setString(1, MODEL);
                    ps.setString(2, identity.sha256());
                    ps.setString(3, IDENTITY);
                    ps.setString(4, Canary.json(FakeEmbeddingsServer.canary(DIMS)));
                    ps.setInt(5, DIMS);
                    ps.executeUpdate();
                }
                st.execute("SELECT embed_model_index('" + MODEL + "')");
                st.execute("UPDATE embed_model_in_use SET model_id = '" + MODEL + "'");
                // the visible Stacks may go to bank-cloud; W2A's Side has no policy (local): its passages are kept inside
                for (CallNumber w : List.of(W2A, W2B, W3A, W3B)) {
                    EmbedPolicies.set(c, w.child("ou", "Pub"), new EmbedPolicies.Policy("bank-cloud", false), "setup", null);
                }
                EmbedPolicies.set(c, W3A.child("ou", "Side"), new EmbedPolicies.Policy("bank-cloud", false), "setup", null);
                EmbedPolicies.set(c, BOX, new EmbedPolicies.Policy("bank-cloud", false), "setup", null);
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(3600);
            for (String who : List.of("tcur", "trita", "tmona")) {
                ac.addPrincipal(who, PrincipalKind.USER, who);
            }
            ac.assignRole("tcur", "curator", BANK, before, "setup");
            ac.assignRole("trita", "reader", BANK, before, "setup");
            ac.assignRole("tmona", "admin", BANK, before, "setup");
            for (CallNumber w : List.of(W3A, W3B)) {
                ac.grant(new AclEntry(null, w.child("ou", "Side"), "trita", Permission.READ, Effect.DENY, before, null, "setup", "leakage v9 timing"));
            }
        });
        registry.add("suci.search.sweep-seconds", () -> "3600");
        registry.add("suci.search.reindex-sweep-seconds", () -> "86400");    // nothing re-embeds what the world wrote directly
        registry.add("suci.search.embed.mode", () -> "off");
        registry.add("suci.search.embed.hosted.base-url", () -> fake.baseUrl());
        registry.add("suci.search.embed.hosted.residency", () -> "bank-cloud");
        registry.add("suci.search.embed.hosted.api-key", () -> "sk-timing-leakv9");
        registry.add("suci.search.embed.hosted.requests-per-minute", () -> "100000");
        registry.add("suci.search.embed.hosted.tokens-per-minute", () -> "100000000");
    }

    @AfterAll
    static void cleanUp() throws Exception {
        if (fake != null) {
            fake.close();
        }
        F.cleanUp();
    }

    // ------------------------------------------------------------------------------------------------------------------------------ world

    static boolean built;

    static String pg(float[] v) {
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) {
            b.append(i == 0 ? "" : ",").append(String.format(Locale.ROOT, "%.5f", v[i]));
        }
        return b.append(']').toString();
    }

    /** A published Edition of a new Volume {@code name} under {@code stack}, one passage a text, with the model's vectors when {@code vectors} are given. */
    void volume(Connection c, CallNumber stack, String name, List<String> texts, List<String> vectors) throws Exception {
        CallNumber cn = stack.child("cn", name);
        UUID vol = new PgDirectory(ds).add(cn, NodeType.VOLUME, name).id();
        UUID card;
        try (Statement st = c.createStatement(); var rs = st.executeQuery("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, "
                + "signature, signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri, classification) VALUES ('" + vol
                + "', 1, 'v=1," + cn + "', repeat('a', 64), '\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:dn:" + cn + "@1', 'INTERNAL') RETURNING card_id::text")) {
            rs.next();
            card = UUID.fromString(rs.getString(1));
        }
        try (Statement st = c.createStatement()) {
            st.execute("INSERT INTO edition_events (card_id, kind, actor, at) VALUES ('" + card + "', 'PUBLISHED', 'test', clock_timestamp())");
        }
        List<PgChunks.Row> rows = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            List<String> terms = List.of(texts.get(i).toLowerCase(Locale.ROOT).split(" "));
            rows.add(new PgChunks.Row(i, "TEXT", "en", "", "char=" + i + "," + (i + 1), terms.size(), "a".repeat(64), "1", texts.get(i), null, terms));
        }
        assertTrue(PgChunks.write(c, card, rows, "1"));
        if (vectors != null) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO chunk_vectors (chunk_id, model_id, embedding) SELECT chunk_id, ?, ?::halfvec "
                    + "FROM catalog_chunks WHERE card_id = ? AND ordinal = ?")) {
                for (int i = 0; i < vectors.size(); i++) {
                    ps.setString(1, MODEL);
                    ps.setString(2, vectors.get(i));
                    ps.setObject(3, card);
                    ps.setInt(4, i);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
        try (Statement st = c.createStatement()) {
            st.execute("SELECT chunk_index_refresh('" + vol + "')");
        }
    }

    /** The same visible Stack in each Wing: identical texts, vectors and Volume names, so the answers can be compared. */
    void visible(Connection c, CallNumber wing) throws Exception {
        for (int d = 0; d < VISIBLE_VOLUMES; d++) {
            List<String> texts = new ArrayList<>(), vectors = new ArrayList<>();
            for (int p = 0; p < VISIBLE_PER; p++) {
                String t = (p == 0 ? "sovereign exposure limits " : "desk ledger entry ") + "volume " + (char) ('a' + d) + " passage " + (char) ('a' + p);
                texts.add(t);
                vectors.add(pg(FakeEmbeddingsServer.vector(t, DIMS, false)));
            }
            volume(c, wing.child("ou", "Pub"), "P" + d, texts, vectors);
        }
    }

    /** What the server sends the embedder for {@link #QUERY}: read from a first search, so a hidden plant can be the query's own vector. */
    String queryVector() throws Exception {
        V8Fixture.Answer a = F.call(mvc, "trita", post("/api/v1/search"), search(W3B, "vector"));
        assertEquals(200, a.status(), a.raw());
        String sent = fake.requests().reversed().stream().flatMap(r -> r.inputs().stream()).filter(i -> i.contains(QUERY)).findFirst()
                .orElseThrow(() -> new AssertionError("the query was not sent to the embedder"));
        return pg(FakeEmbeddingsServer.vector(sent, DIMS, false));
    }

    synchronized void world() throws Exception {
        if (built) {
            return;
        }
        V8Fixture.exec(ds, "INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', "
                + "'LOCAL') ON CONFLICT DO NOTHING");
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            for (CallNumber w : List.of(W2A, W2B, W3A, W3B)) {
                visible(c, w);
            }
            String q = queryVector();
            // t2: 5,000 passages kept inside (W2A's Side has no policy): clear, published, readable by Rita, and no hosted vector
            for (int d = 0; d < KEPT_VOLUMES; d++) {
                List<String> texts = new ArrayList<>();
                for (int p = 0; p < PER_VOLUME * HIDDEN_VOLUMES / KEPT_VOLUMES; p++) {
                    texts.add("custody reconciliation note kept " + (char) ('a' + d) + " item " + p);
                }
                volume(c, W2A.child("ou", "Side"), "K" + d, texts, null);
            }
            // t3: 5,000 hidden passages with vectors, every tenth the query's own vector and the rest near the visible ones' words
            for (int d = 0; d < HIDDEN_VOLUMES; d++) {
                List<String> texts = new ArrayList<>(), vectors = new ArrayList<>();
                for (int p = 0; p < PER_VOLUME; p++) {
                    String t = "sovereign exposure limits hidden " + d + " " + p;
                    texts.add(t);
                    vectors.add(p % 10 == 0 ? q : pg(FakeEmbeddingsServer.vector(t, DIMS, false)));
                }
                volume(c, W3A.child("ou", "Side"), "H" + d, texts, vectors);
            }
            try (Statement st = c.createStatement()) {
                st.execute("VACUUM ANALYZE");
            }
        }
        built = true;
    }

    static String search(CallNumber under, String... modes) {
        return "{\"query\":\"" + QUERY + "\",\"under\":\"" + under + "\",\"modes\":[\"" + String.join("\",\"", modes) + "\"],\"limit\":10}";
    }

    MockHttpServletRequestBuilder searching(CallNumber under, String... modes) {
        return post("/api/v1/search").header("Authorization", F.bearer("trita")).contentType(MediaType.APPLICATION_JSON).content(search(under, modes));
    }

    /** The answer without what differs between the two Wings' copies (ids, Call Numbers, instants): Volume names, passages, ranks, the model. */
    static String comparable(JsonNode answer) {
        StringBuilder b = new StringBuilder("model=" + answer.path("embedModel").asText("none") + " partial=" + answer.path("meaningPartial") + "\n");
        for (JsonNode h : answer.path("hits")) {
            b.append(h.path("volumeName").asText()).append(' ').append(h.path("chunk").path("ordinal").asInt()).append(' ')
                    .append(h.path("chunk").path("snippet").asText()).append(' ').append(h.path("ranks")).append('\n');
        }
        return b.toString();
    }

    /** Both sides give the same answer, searched by meaning (not fallen back to words), and not an empty one. */
    void sameAnswers(CallNumber a, CallNumber b, String... modes) throws Exception {
        for (int i = 0; i < 3; i++) {
            V8Fixture.Answer x = F.call(mvc, "trita", post("/api/v1/search"), search(a, modes));
            V8Fixture.Answer y = F.call(mvc, "trita", post("/api/v1/search"), search(b, modes));
            assertEquals(200, x.status(), x.raw());
            assertEquals(200, y.status(), y.raw());
            assertFalse(x.body().path("embedModel").isNull(), "searched by meaning, not fallen back to words: " + x.raw());
            assertFalse(x.body().path("hits").isEmpty(), "a non-empty answer: " + x.raw());
            assertEquals(comparable(x.body()), comparable(y.body()), "the two sides answer alike");
        }
    }

    /** One timed call of a fresh request; its status must be {@code expect} (checked after the clock stops). */
    V7Timing.Call timed(Supplier<MockHttpServletRequestBuilder> request, int expect) {
        return () -> {
            MockHttpServletRequestBuilder r = request.get();
            long t = System.nanoTime();
            int status = mvc.perform(r).andReturn().getResponse().getStatus();
            long d = System.nanoTime() - t;
            if (status != expect) {
                throw new IllegalStateException("a timed call answered " + status + ", not " + expect);
            }
            return d;
        };
    }

    MockHttpServletRequestBuilder policyRead(CallNumber node) {
        return get("/api/v1/embed-policies").param("under", node.toString()).header("Authorization", F.bearer("tmona"));
    }

    MockHttpServletRequestBuilder policyWrite(CallNumber node) {
        return put("/api/v1/embed-policies").header("Authorization", F.bearer("tmona")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"node\":\"" + node + "\",\"maxResidency\":\"local\",\"locked\":false}");
    }

    // ---------------------------------------------------------------------------------------------------------------------------- probes

    @Test
    @Order(2)
    @V9(key = "t2")
    void aSearchOverManyPassagesKeptInsideAgainstNone() throws Exception {
        world();
        sameAnswers(W2A, W2B, "lexical", "vector");
        V9Timing.require("timing", V9Timing.judge("t2 search, 5,000 passages kept inside vs none", timed(() -> searching(W2A, "lexical", "vector"), 200),
                timed(() -> searching(W2B, "lexical", "vector"), 200)));
    }

    @Test
    @Order(3)
    @V9(key = "t3")
    void theMeaningLaneAt1024OnACarvedScopeHiddenHeavyAgainstEmpty() throws Exception {
        world();
        sameAnswers(W3A, W3B, "vector");
        V9Timing.require("timing", V9Timing.judge("t3 meaning at 1024, carved, 5,000 hidden vectors vs none", timed(() -> searching(W3A, "vector"), 200),
                timed(() -> searching(W3B, "vector"), 200)));
    }

    @Test
    @Order(4)
    @V9(key = "t4")
    void aPolicyReadOnAHiddenNodeAgainstAMissingOne() throws Exception {
        world();
        assertEquals(V8Fixture.shape(F.call(mvc, "tmona", policyRead(BOX), null), BOX.toString()),
                V8Fixture.shape(F.call(mvc, "tmona", policyRead(GHOST), null), GHOST.toString()));
        V9Timing.require("timing", V9Timing.judge("t4 policy read, hidden vs missing", timed(() -> policyRead(BOX), 404), timed(() -> policyRead(GHOST), 404)));
    }

    @Test
    @Order(5)
    @V9(key = "t4w")
    void aPolicyWriteOnAHiddenNodeAgainstAMissingOne() throws Exception {
        world();
        V9Timing.require("timing", V9Timing.judge("t4w policy write, hidden vs missing", timed(() -> policyWrite(BOX), 404),
                timed(() -> policyWrite(GHOST), 404)));
    }

    /** The control (S16 ruling 6): the t4 door against itself, one side slowed by twice the gate; the gate must find it. */
    @Test
    @Order(20)
    @V9(key = "planted-2x", control = true, twiceGate = true)
    void thePlantedShiftOfTwiceTheGateIsFound() throws Exception {
        world();
        V9Timing.requireTwiceGate("timing", V9Timing.judgeTwiceGate("planted 2x gate on the t4 door", timed(() -> policyRead(GHOST), 404),
                timed(() -> policyRead(GHOST), 404)));
    }
}
