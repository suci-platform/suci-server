// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Leakage v9, the {@code timing} family, {@code t1} (S15 §7): a reader's search while 10,000 hidden passages are being published and embedded,
 * against the same search while 10 are. Two worlds ({@link V9World}), each its own database, embeddings server and real server in this JVM,
 * identical but for the hidden backlog: a visible Stack the reader searches (published through the Dock and embedded by the hosted model before
 * timing), and a Stack denied to her under a {@code bank-cloud} policy, into which a publisher uploads through the HTTP API while she is timed:
 * 1,000 Editions of about ten passages in the first world (kept going until the timing ends), one of ten in the second. Her search is
 * {@link com.ash.suci.app.search.LibrarySearch#search} in each server's own process, sampled interleaved, so the machine's load (the backlog's
 * own CPU among it) falls on both alike and what the gate finds is the server's: a pool, a lock or a queue the hidden work holds.
 *
 * <p>Three things must match: the answers (the same passages and ranks in each world, every time), the shift (the gate), and the rate of
 * falling back to words (an answer with no model: meaning skipped, as when the embedder is busy).
 */
@ExtendWith(LeakageV9Recorder.class)
@V9(family = "timing", timing = true)
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV9BacklogTimingTest {

    static final int DIMS = 256, HEAVY_EDITIONS = 1_000, SECTIONS = 10, VISIBLE_EDITIONS = 8;
    static final String MODEL = "fake-embed-v9b";
    static final String IDENTITY = "{\"kind\":\"hosted\",\"protocol\":\"openai-embeddings/1\",\"family\":\"fake\",\"model\":\"" + MODEL + "\",\"revision\":\"1\","
            + "\"dimensions\":256,\"maxInputChars\":4000}";
    static final String QUERY = "sovereign exposure limits for the rates desk";
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), PUB = RISK.child("ou", "Pub"),
            DEN = RISK.child("ou", "Den");
    static final ObjectMapper JSON = new ObjectMapper();
    static V9World heavy, light;

    static V8Fixture.Seed seed(int hiddenVolumes) {
        HostedIdentity identity = HostedIdentity.parse(IDENTITY);
        return ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(BANK, NodeType.LIBRARY, "Bank");
            dir.add(RISK, NodeType.WING, "Risk");
            dir.add(PUB, NodeType.STACK, "Pub");
            dir.add(DEN, NodeType.STACK, "Den");
            for (int d = 0; d < VISIBLE_EDITIONS; d++) {
                dir.add(PUB.child("cn", "P" + d), NodeType.VOLUME, "P" + d);
            }
            for (int d = 0; d < hiddenVolumes; d++) {
                dir.add(DEN.child("cn", "H" + d), NodeType.VOLUME, "H" + d);
            }
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                c.setAutoCommit(true);
                for (CallNumber s : List.of(PUB, DEN)) {
                    // clear Editions: an encryption policy of NONE on every Volume under either Stack
                    st.execute("INSERT INTO encryption_policies (node_id, mode, set_by) SELECT node_id, 'NONE', 'setup' FROM library_nodes WHERE node_type = 'VOLUME' "
                            + "AND ltree_path <@ '" + s.ltree() + "'");
                    EmbedPolicies.set(c, s, new EmbedPolicies.Policy("bank-cloud", false), "setup", null);
                }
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
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(3600);
            ac.addPrincipal("bcur", PrincipalKind.USER, "bcur");
            ac.addPrincipal("brita", PrincipalKind.USER, "brita");
            ac.assignRole("bcur", "curator", BANK, before, "setup");
            ac.assignRole("brita", "reader", BANK, before, "setup");
            ac.grant(new AclEntry(null, DEN, "brita", Permission.READ, Effect.DENY, before, null, "setup", "leakage v9 backlog"));
        };
    }

    static Map<String, String> settings() {
        return Map.ofEntries(Map.entry("suci.search.embed.mode", "off"), Map.entry("suci.search.embed.hosted.residency", "bank-cloud"),
                Map.entry("suci.search.embed.hosted.api-key", "sk-backlog-leakv9"), Map.entry("suci.search.embed.hosted.requests-per-minute", "100000"),
                Map.entry("suci.search.embed.hosted.tokens-per-minute", "100000000"), Map.entry("suci.search.embed.batch", "32"),
                Map.entry("suci.search.sweep-seconds", "3600"), Map.entry("suci.dock.workers", "4"));
    }

    @BeforeAll
    static void worlds() throws Exception {
        heavy = new V9World("test-token-secret-0123456789abcdef-leakv9-heavy", "suci_leakv9bh_", "leakv9-heavy-1", DIMS, seed(HEAVY_EDITIONS), settings());
        light = new V9World("test-token-secret-0123456789abcdef-leakv9-light", "suci_leakv9bl_", "leakv9-light-1", DIMS, seed(1), settings());
        for (V9World w : List.of(heavy, light)) {
            // one at a time, each embedded before the next: the same order of passages in both worlds, so equal scores rank alike
            for (int d = 0; d < VISIBLE_EDITIONS; d++) {
                w.upload("bcur", PUB.child("cn", "P" + d).toString(), visibleDoc(d));
                awaitEmbedded(w, PUB.child("cn", "P" + d), 180);
            }
        }
    }

    @AfterAll
    static void close() throws Exception {
        for (V9World w : new V9World[] {heavy, light}) {
            if (w != null) {
                w.close();
            }
        }
    }

    static String letter(int i) {
        return String.valueOf((char) ('a' + i % 26)) + (char) ('a' + i / 26 % 26) + (char) ('a' + i / 676 % 26);
    }

    static String visibleDoc(int d) {
        return "---\ntitle: Desk " + letter(d) + "\n---\n# Limits\n\nThe desk keeps sovereign exposure limits " + letter(d) + " for the rates book.\n\n"
                + "## Ledger\n\nThe ledger " + letter(d) + " is reconciled every morning.\n";
    }

    /** A hidden Edition of about {@link #SECTIONS} passages, every one answering the query. */
    static String hiddenDoc(int d) {
        StringBuilder b = new StringBuilder("---\ntitle: Hidden " + letter(d) + "\n---\n");
        for (int s = 0; s < SECTIONS; s++) {
            b.append("# Section ").append(letter(s)).append("\n\nSovereign exposure limits for the rates desk, hidden ").append(letter(d)).append(' ')
                    .append(letter(s)).append(", must not show.\n\n");
        }
        return b.toString();
    }

    /** Waits until every passage under {@code stack} has a vector of the model in use. */
    static void awaitEmbedded(V9World w, CallNumber stack, int seconds) throws Exception {
        String under = "SELECT count(*) FROM catalog_chunks k JOIN catalog_cards c ON c.card_id = k.card_id JOIN library_nodes n ON n.node_id = c.volume_node_id "
                + "WHERE n.ltree_path <@ '" + stack.ltree() + "'";
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < until) {
            long all = w.count(under), done = w.count(under.replace("SELECT count(*) FROM catalog_chunks k", "SELECT count(*) FROM catalog_chunks k JOIN chunk_vectors v "
                    + "ON v.chunk_id = k.chunk_id AND v.model_id = '" + MODEL + "'"));
            if (all > 0 && all == done) {
                return;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("the passages under " + stack + " were not embedded in " + seconds + " s");
    }

    /** Uploads hidden Editions into the world's Den, each Volume once, or round after round when {@code keepGoing}, until {@code stop}. */
    static Runnable publisher(V9World w, int volumes, boolean keepGoing, AtomicBoolean stop, AtomicInteger uploaded, ConcurrentLinkedQueue<Throwable> errors) {
        return () -> {
            try {
                for (int round = 0; !stop.get() && (round == 0 || keepGoing); round++) {
                    for (int d = 0; d < volumes && !stop.get(); d++) {
                        w.upload("bcur", DEN.child("cn", "H" + d).toString(), hiddenDoc(d + round * volumes));
                        uploaded.incrementAndGet();
                    }
                }
            } catch (Throwable t) {
                errors.add(t);
            }
        };
    }

    static ObjectNode body() {
        ObjectNode b = JSON.createObjectNode().put("query", QUERY).put("under", RISK.toString()).put("limit", 10);
        b.putArray("modes").add("lexical").add("vector");
        return b;
    }

    static PgVectors.Model model() {
        return new PgVectors.Model(MODEL, HostedIdentity.parse(IDENTITY).sha256(), DIMS, PgVectors.Model.HOSTED, IDENTITY);
    }

    /** How many requests the heavy world's embedder has had for hidden passages. */
    static long hiddenSent() {
        return heavy.fake.requests().stream().filter(r -> r.all().contains("hidden")).count();
    }

    @Test
    @V9(key = "t1")
    void aSearchWhile10000HiddenPassagesArePublishedAndEmbeddedAgainst10() throws Exception {
        for (V9World w : List.of(heavy, light)) {
            w.check(model());                                       // the first search finds the model checked (review B1)
        }
        String expected = V9World.comparable(light.search("brita", body()));
        assertEquals(expected, V9World.comparable(heavy.search("brita", body())), "the two worlds answer alike before the backlog");
        assertFalse(V9World.fellBack(light.search("brita", body())), "searched by meaning: " + expected);
        // gate mode: a quiet machine once, before the probe's own work starts; that work is then the load (review B4)
        V9Timing.awaitQuietBeforeOwnLoad("t1");
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger heavyUp = new AtomicInteger(), lightUp = new AtomicInteger();
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<String> differ = new ConcurrentLinkedQueue<>();
        AtomicInteger heavyFallbacks = new AtomicInteger(), lightFallbacks = new AtomicInteger();
        // the heavy backlog's sends, once a second, so the last measurement can be shown to have run while it was alive (review L7)
        List<long[]> sends = new java.util.concurrent.CopyOnWriteArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            for (int t = 0; t < 4; t++) {                          // four uploads at once in the heavy world: a backlog for the Dock and the embedder
                pool.submit(publisher(heavy, HEAVY_EDITIONS, true, stop, heavyUp, errors));
            }
            pool.submit(publisher(light, 1, false, stop, lightUp, errors));
            pool.submit(() -> {
                while (!stop.get()) {
                    sends.add(new long[] {System.nanoTime(), hiddenSent()});
                    try {
                        Thread.sleep(1_000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
            while (hiddenSent() == 0 && System.nanoTime() < until) {
                Thread.sleep(100);
            }
            assertTrue(hiddenSent() > 0, "the hidden backlog is being embedded while the reader is timed");
            Supplier<JsonNode> body = LeakageV9BacklogTimingTest::body;
            long start = System.nanoTime();
            V9Timing.Result r = V9Timing.judgeOwnLoad("t1 search, 10,000 hidden passages being published and embedded vs 10",
                    heavy.timed("brita", body, expected, differ, heavyFallbacks), light.timed("brita", body, expected, differ, lightFallbacks));
            long end = System.nanoTime(), lastFrom = end - (end - start) / r.attempts().size();
            long sentAtLastFrom = sends.stream().filter(x -> x[0] <= lastFrom).mapToLong(x -> x[1]).max().orElse(0), sentAtEnd = hiddenSent();
            stop.set(true);
            System.out.println("Leakage v9 t1: " + heavyUp.get() + " hidden Editions uploaded in the heavy world, " + lightUp.get() + " in the light; "
                    + "falling back to words " + heavyFallbacks.get() + " vs " + lightFallbacks.get() + "; hidden sends in the last measurement "
                    + (sentAtEnd - sentAtLastFrom));
            assertTrue(errors.isEmpty(), "the publishers ran: " + errors);
            assertEquals(List.of(), List.copyOf(differ), "every timed answer is the one both worlds gave before the backlog");
            assertEquals(lightFallbacks.get(), heavyFallbacks.get(), "the same rate of falling back to words");
            assertTrue(sentAtEnd > sentAtLastFrom, "the hidden backlog was still being embedded during the last measurement");
            V9Timing.require("timing", r);
        } finally {
            stop.set(true);
            pool.shutdownNow();
            pool.awaitTermination(60, TimeUnit.SECONDS);
        }
    }
}
