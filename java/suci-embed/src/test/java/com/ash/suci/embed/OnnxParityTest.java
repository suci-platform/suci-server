// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The only test that loads the model (S11 §4, §7): it joins the checked-in pieces into the module's target folder and embeds the worker's 60
 * texts. Token ids equal, cosine at least 0.99999 for every text, and the same top-5 neighbours for each query. Runs when
 * SUCI_TEST_EMBED_MODEL=1, skipped otherwise; SUCI_TEST_EMBED_SPEED=1 also measures throughput and query latency under load.
 */
class OnnxParityTest {

    static Path cache;
    static OnnxEmbedder embedder;
    static JsonNode fixture;

    @BeforeAll
    static void open() throws Exception {
        assumeTrue("1".equals(System.getenv("SUCI_TEST_EMBED_MODEL")), "SUCI_TEST_EMBED_MODEL=1 runs the parity test");
        cache = Path.of("target", "embed-parity-cache").toAbsolutePath();
        ModelFolder.Ready first = ModelFolder.prepare(Fixtures.modelsDir(), Fixtures.MODEL, Fixtures.PIN, cache, "parity");
        ModelFolder.Ready second = ModelFolder.prepare(Fixtures.modelsDir(), Fixtures.MODEL, Fixtures.PIN, cache, "parity");
        assertFalse(second.joined(), "the second start reuses the joined file");
        assertEquals(first.model(), second.model());
        System.out.println("parity: model joined into " + first.model() + " (joined now: " + first.joined() + ")");
        int cores = Runtime.getRuntime().availableProcessors();
        embedder = OnnxEmbedder.open(new OnnxEmbedder.Settings(Fixtures.modelsDir(), cache, "parity", 2, Math.max(1, Math.min(16, cores / 4)),
                Duration.ofSeconds(30)), new OnnxEmbedder.Pin(Fixtures.MODEL, Fixtures.PIN));
        fixture = Fixtures.parity();
    }

    @AfterAll
    static void close() throws Exception {
        if (embedder != null) {
            embedder.close();
        }
        if (cache != null && System.getenv("SUCI_TEST_EMBED_KEEP") == null && Files.exists(cache)) {
            try (var s = Files.walk(cache)) {
                for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                    p.toFile().setWritable(true);
                    Files.delete(p);
                }
            }
        }
    }

    @Test
    void theSixtyTextsMatchTheWorker() {
        List<float[]> java = new ArrayList<>(), python = new ArrayList<>();
        List<String> kinds = new ArrayList<>();
        double worst = Double.MAX_VALUE, total = 0;
        int differing = 0, values = 0;
        String worstId = "";
        for (JsonNode t : fixture.path("texts")) {
            Embedder.Kind kind = Embedder.Kind.valueOf(t.path("kind").asText());
            String prefix = kind == Embedder.Kind.QUERY ? "query: " : "passage: ";
            assertArrayEquals(Fixtures.longs(t.path("ids")), embedder.tokens(prefix + t.path("text").asText()).ids(), t.path("id").asText());
            Embedder.Answer a = embedder.embed(List.of(new Embedder.Text(t.path("id").asText(), t.path("text").asText())), kind, Fixtures.PIN, 384);
            assertEquals(t.path("truncated").asBoolean() ? 1 : 0, a.truncated(), t.path("id").asText());
            float[] j = a.vectors().getFirst();
            float[] p = new float[384];
            for (int i = 0; i < 384; i++) {
                p[i] = (float) t.path("vector").get(i).asDouble();
                if (Float.floatToIntBits(p[i]) != Float.floatToIntBits(j[i])) {
                    differing++;
                }
                values++;
            }
            double c = cosine(j, p);
            total += c;
            if (c < worst) {
                worst = c;
                worstId = t.path("id").asText();
            }
            java.add(j);
            python.add(p);
            kinds.add(t.path("id").asText());
            assertEquals("in-server", a.facts().path());
            assertEquals(Fixtures.PIN, a.facts().modelSha256());
        }
        System.out.printf("parity: 60 texts, token ids equal; cosine worst %.9f (%s), mean %.9f; 16-bit values differing %d of %d; runtime %s%n",
                worst, worstId, total / 60, differing, values, embedder.embed(List.of(new Embedder.Text("x", "x")), Embedder.Kind.PASSAGE, Fixtures.PIN, 384).facts());
        assertTrue(worst >= 0.99999, "worst cosine " + worst + " of " + worstId);
        for (int q = 0; q < kinds.size(); q++) {
            if (kinds.get(q).endsWith("-q")) {
                assertEquals(top5(python, kinds, q), top5(java, kinds, q), "top-5 neighbours of " + kinds.get(q));
            }
        }
    }

    @Test
    @org.junit.jupiter.api.condition.DisabledOnOs(value = org.junit.jupiter.api.condition.OS.WINDOWS, disabledReason = "reads /proc/loadavg; a speed figure is judged on Linux only")
    void throughputAndQueryLatencyUnderLoad() throws Exception {
        assumeTrue("1".equals(System.getenv("SUCI_TEST_EMBED_SPEED")), "SUCI_TEST_EMBED_SPEED=1 measures speed");
        List<String> sentences = new ArrayList<>();
        fixture.path("texts").forEach(t -> {
            if (!t.path("id").asText().endsWith("-q") && !t.path("id").asText().equals("en-19")) {
                sentences.add(t.path("text").asText());
            }
        });
        // short: one sentence each (about 30 tokens); passage: eight sentences each (about 250 tokens, a typical chunk)
        for (int per : new int[] {1, 8}) {
            List<Embedder.Text> passages = new ArrayList<>();
            for (int i = 0; i < 2000; i++) {
                StringBuilder sb = new StringBuilder();
                for (int k = 0; k < per; k++) {
                    sb.append(sentences.get((i * 7 + k * 13) % sentences.size())).append(' ');
                }
                passages.add(new Embedder.Text("p" + i, sb.append(i).toString()));
            }
            measure(per == 1 ? "short" : "passage", passages);
        }
    }

    private static void measure(String mix, List<Embedder.Text> passages) throws Exception {
        long tokens = passages.stream().mapToLong(p -> embedder.tokens("passage: " + p.text()).ids().length).sum();
        AtomicBoolean done = new AtomicBoolean();
        List<Long> latencies = java.util.Collections.synchronizedList(new ArrayList<>());
        Thread readers = Thread.ofPlatform().start(() -> {
            for (int n = 0; n < 200 && !done.get(); n++) {
                long t0 = System.nanoTime();
                embedder.embed(List.of(new Embedder.Text("q", "who approves a limit excess " + n)), Embedder.Kind.QUERY, Fixtures.PIN, 384);
                latencies.add((System.nanoTime() - t0) / 1_000);
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        long t0 = System.nanoTime();
        int batch = 32;
        for (int from = 0; from < passages.size(); from += batch) {
            embedder.embed(passages.subList(from, Math.min(passages.size(), from + batch)), Embedder.Kind.PASSAGE, Fixtures.PIN, 384);
        }
        double secs = (System.nanoTime() - t0) / 1e9;
        done.set(true);
        readers.join();
        List<Long> sorted = latencies.stream().sorted().toList();
        long p95 = sorted.get((int) Math.ceil(sorted.size() * 0.95) - 1);
        System.out.printf("speed (%s, %.0f tokens each): %d passages in %.1f s = %.1f passages/s at %d passage threads; queries meanwhile: %d, p50 %.1f ms, "
                + "p95 %.1f ms; load %s%n", mix, (double) tokens / passages.size(), passages.size(), secs, passages.size() / secs,
                embedder.lanes().passageThreads(), sorted.size(), sorted.get(sorted.size() / 2) / 1000.0, p95 / 1000.0,
                Files.readString(Path.of("/proc/loadavg")).trim());
    }

    static List<String> top5(List<float[]> vs, List<String> ids, int q) {
        return IntStream.range(0, vs.size()).filter(i -> !ids.get(i).endsWith("-q")).boxed()
                .sorted(Comparator.comparingDouble((Integer i) -> -cosine(vs.get(q), vs.get(i)))).limit(5).map(ids::get).toList();
    }

    static double cosine(float[] a, float[] b) {
        double ab = 0, aa = 0, bb = 0;
        for (int i = 0; i < a.length; i++) {
            ab += (double) a[i] * b[i];
            aa += (double) a[i] * a[i];
            bb += (double) b[i] * b[i];
        }
        return ab / Math.sqrt(aa * bb);
    }
}
