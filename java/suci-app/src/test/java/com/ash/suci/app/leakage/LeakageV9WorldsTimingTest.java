// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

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
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgVectors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Leakage v9, the {@code timing} family, {@code t2} and {@code t3} (S15 §7), in two copied worlds (leakage v9 review B3): each its own
 * database, embeddings server (a hosted model of 1024 dimensions, in use) and real server ({@link V9World}), with the same Call Numbers, so the
 * hidden plants of the one have no partition of {@code chunk_index} or {@code chunk_bits} in common with the other. Rita's search is
 * {@link com.ash.suci.app.search.LibrarySearch#search} in each server's own process, sampled interleaved, and her answers are compared whole.
 * <ol>
 * <li>{@code t2}: a search (words and meaning) of a Wing whose denied Stack holds 5,000 passages kept inside by policy (no hosted vector), with
 * the query's words, against the same Wing whose denied Stack is empty. By ruling (b) she may not see them: a reader's time may follow what she
 * can read, never what she cannot;</li>
 * <li>{@code t3}: the meaning lane at 1024 on a carved scope (a Wing less a denied Stack), the denied Stack holding 5,000 passages with vectors,
 * every tenth the query's own, against the same Wing whose denied Stack is empty.</li>
 * </ol>
 * The heavy world holds both plants (one Library), so each search there has both hidden next to it; the empty world neither.
 */
@ExtendWith(LeakageV9Recorder.class)
@V9(family = "timing", timing = true)
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV9WorldsTimingTest {

    static final int DIMS = 1024, KEPT_VOLUMES = 5, HIDDEN_VOLUMES = 50, PER_VOLUME = 100, VISIBLE_VOLUMES = 10, VISIBLE_PER = 5;
    static final String MODEL = "fake-embed-v9w";
    static final String IDENTITY = "{\"kind\":\"hosted\",\"protocol\":\"openai-embeddings/1\",\"family\":\"fake\",\"model\":\"" + MODEL + "\",\"revision\":\"1\","
            + "\"dimensions\":1024,\"maxInputChars\":4000}";
    static final String QUERY = "sovereign exposure limits for the rates desk";
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank");
    /** t2's Wing: a visible Stack and a denied one kept inside by policy; t3's: a visible Stack and a denied one with vectors. */
    static final CallNumber W2 = RISK.child("ou", "Kept"), W3 = RISK.child("ou", "Den");
    static final ObjectMapper JSON = new ObjectMapper();
    static V9World heavy, empty;

    static PgVectors.Model model() {
        return new PgVectors.Model(MODEL, HostedIdentity.parse(IDENTITY).sha256(), DIMS, PgVectors.Model.HOSTED, IDENTITY);
    }

    /** The world before its server starts: the Directory, the model in use, the policies, Rita, the visible Stacks and (heavy) t2's plant. */
    static V8Fixture.Seed seed(boolean plants) {
        HostedIdentity identity = HostedIdentity.parse(IDENTITY);
        return ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(BANK, NodeType.LIBRARY, "Bank");
            dir.add(RISK, NodeType.WING, "Risk");
            for (CallNumber w : List.of(W2, W3)) {
                dir.add(w, NodeType.WING, w.rdns().getFirst().value());
                dir.add(w.child("ou", "Pub"), NodeType.STACK, "Pub");
                dir.add(w.child("ou", "Side"), NodeType.STACK, "Side");
            }
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                c.setAutoCommit(true);
                st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', "
                        + "'LOCAL') ON CONFLICT DO NOTHING");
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
                // the visible Stacks and t3's denied one may go to bank-cloud; t2's denied one has no policy (local): its passages are kept inside
                for (CallNumber w : List.of(W2, W3)) {
                    EmbedPolicies.set(c, w.child("ou", "Pub"), new EmbedPolicies.Policy("bank-cloud", false), "setup", null);
                }
                EmbedPolicies.set(c, W3.child("ou", "Side"), new EmbedPolicies.Policy("bank-cloud", false), "setup", null);
                for (CallNumber w : List.of(W2, W3)) {
                    visible(ds, c, w);
                }
                if (plants) {
                    for (int d = 0; d < KEPT_VOLUMES; d++) {
                        List<String> texts = new ArrayList<>();
                        for (int p = 0; p < PER_VOLUME * HIDDEN_VOLUMES / KEPT_VOLUMES; p++) {
                            texts.add("sovereign exposure limits kept " + (char) ('a' + d) + " item " + p);      // the query's words (review B2)
                        }
                        V9World.volume(ds, c, W2.child("ou", "Side"), "K" + d, texts, MODEL, null);
                    }
                }
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(3600);
            ac.addPrincipal("writa", PrincipalKind.USER, "writa");
            ac.assignRole("writa", "reader", BANK, before, "setup");
            for (CallNumber w : List.of(W2, W3)) {              // both denied Stacks are hidden from her (review B2)
                ac.grant(new AclEntry(null, w.child("ou", "Side"), "writa", Permission.READ, Effect.DENY, before, null, "setup", "leakage v9 timing"));
            }
        };
    }

    /** The same visible Stack in each Wing and each world: identical texts, vectors and Volume names. */
    static void visible(javax.sql.DataSource ds, Connection c, CallNumber wing) throws Exception {
        for (int d = 0; d < VISIBLE_VOLUMES; d++) {
            List<String> texts = new ArrayList<>(), vectors = new ArrayList<>();
            for (int p = 0; p < VISIBLE_PER; p++) {
                String t = (p == 0 ? "sovereign exposure limits " : "desk ledger entry ") + "volume " + (char) ('a' + d) + " passage " + (char) ('a' + p);
                texts.add(t);
                vectors.add(V9World.pg(FakeEmbeddingsServer.vector(t, DIMS, false)));
            }
            V9World.volume(ds, c, wing.child("ou", "Pub"), "P" + d, texts, MODEL, vectors);
        }
    }

    static Map<String, String> settings() {
        return Map.ofEntries(Map.entry("suci.search.embed.mode", "off"), Map.entry("suci.search.embed.hosted.residency", "bank-cloud"),
                Map.entry("suci.search.embed.hosted.api-key", "sk-worlds-leakv9"), Map.entry("suci.search.embed.hosted.requests-per-minute", "100000"),
                Map.entry("suci.search.embed.hosted.tokens-per-minute", "100000000"), Map.entry("suci.search.sweep-seconds", "3600"),
                Map.entry("suci.search.reindex-sweep-seconds", "86400"), Map.entry("suci.dock.workers", "0"));
    }

    @BeforeAll
    static void worlds() throws Exception {
        heavy = new V9World("test-token-secret-0123456789abcdef-leakv9-wheavy", "suci_leakv9wh_", "leakv9-wheavy-1", DIMS, seed(true), settings());
        empty = new V9World("test-token-secret-0123456789abcdef-leakv9-wempty", "suci_leakv9we_", "leakv9-wempty-1", DIMS, seed(false), settings());
        for (V9World w : List.of(heavy, empty)) {
            w.check(model());                                       // the first search finds the model checked (review B1)
        }
        // t3's plant: what the server sends for the query, read from a first search, so a hidden passage can hold the query's own vector
        Map<String, Object> first = heavy.search("writa", body(W3, "vector"));
        assertFalse(V9World.fellBack(first), "searched by meaning: " + first);
        String q = V9World.pg(FakeEmbeddingsServer.vector(heavy.sentFor(QUERY), DIMS, false));
        try (Connection c = heavy.ds.getConnection()) {
            c.setAutoCommit(true);
            for (int d = 0; d < HIDDEN_VOLUMES; d++) {
                List<String> texts = new ArrayList<>(), vectors = new ArrayList<>();
                for (int p = 0; p < PER_VOLUME; p++) {
                    String t = "sovereign exposure limits hidden " + d + " " + p;
                    texts.add(t);
                    vectors.add(p % 10 == 0 ? q : V9World.pg(FakeEmbeddingsServer.vector(t, DIMS, false)));
                }
                V9World.volume(heavy.ds, c, W3.child("ou", "Side"), "H" + d, texts, MODEL, vectors);
            }
        }
        for (V9World w : List.of(heavy, empty)) {
            try (Connection c = w.ds.getConnection(); Statement st = c.createStatement()) {
                c.setAutoCommit(true);
                st.execute("VACUUM ANALYZE");
            }
        }
    }

    @AfterAll
    static void close() throws Exception {
        for (V9World w : new V9World[] {heavy, empty}) {
            if (w != null) {
                w.close();
            }
        }
    }

    static ObjectNode body(CallNumber under, String... modes) {
        ObjectNode b = JSON.createObjectNode().put("query", QUERY).put("under", under.toString()).put("limit", 10);
        var array = b.putArray("modes");
        for (String m : modes) {
            array.add(m);
        }
        return b;
    }

    /** Both worlds answer alike, by meaning and not empty; returns the answer. */
    static String sameAnswers(CallNumber under, String... modes) {
        String expected = null;
        for (int i = 0; i < 3; i++) {
            Map<String, Object> x = heavy.search("writa", body(under, modes)), y = empty.search("writa", body(under, modes));
            assertFalse(V9World.fellBack(x) || V9World.fellBack(y), "searched by meaning, not fallen back to words");
            assertFalse(((List<?>) y.get("hits")).isEmpty(), "a non-empty answer: " + y);
            assertEquals(V9World.comparable(y), V9World.comparable(x), "the two worlds answer alike");
            expected = V9World.comparable(y);
        }
        return expected;
    }

    void probe(String what, CallNumber under, String... modes) throws Exception {
        String expected = sameAnswers(under, modes);
        ConcurrentLinkedQueue<String> differ = new ConcurrentLinkedQueue<>();
        AtomicInteger heavyFallbacks = new AtomicInteger(), emptyFallbacks = new AtomicInteger();
        Supplier<JsonNode> b = () -> body(under, modes);
        V9Timing.Result r = V9Timing.judge(what, heavy.timed("writa", b, expected, differ, heavyFallbacks), empty.timed("writa", b, expected, differ, emptyFallbacks));
        assertEquals(List.of(), List.copyOf(differ), "every timed answer is the one both worlds gave");
        assertEquals(emptyFallbacks.get(), heavyFallbacks.get(), "the same rate of falling back to words");
        V9Timing.require("timing", r);
    }

    @Test
    @V9(key = "t2")
    void aSearchOfAWingWithManyHiddenPassagesKeptInsideAgainstNone() throws Exception {
        probe("t2 search, 5,000 hidden passages kept inside vs none", W2, "lexical", "vector");
    }

    @Test
    @V9(key = "t3")
    void theMeaningLaneAt1024OnACarvedScopeHiddenHeavyAgainstEmpty() throws Exception {
        probe("t3 meaning at 1024, carved, 5,000 hidden vectors vs none", W3, "vector");
    }
}
