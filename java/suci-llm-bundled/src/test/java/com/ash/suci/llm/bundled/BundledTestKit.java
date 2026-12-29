// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import com.ash.suci.embed.ModelPieces;
import com.ash.suci.llm.LlmSettings;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** What the bundled tests share: a tiny model cut into pieces, settings over a test home, a clock the test moves, and the fake launcher. */
final class BundledTestKit {

    static final String MODEL = "tiny-test-model";

    private BundledTestKit() {
    }

    /** A 3,000-byte "GGUF" cut into pieces of 1,000 bytes under {@code models/<model>/}; returns its SHA-256. */
    static String tinyModel(Path root, Path models, String model) throws IOException {
        Path src = Files.createDirectories(root.resolve("src-" + model));
        byte[] b = new byte[3_000];
        new Random(7).nextBytes(b);
        Files.write(src.resolve(ModelFile.FILE), b);
        Files.writeString(src.resolve("LICENSE"), "MIT test licence\n");
        String sha = ModelPieces.sha256(src.resolve(ModelFile.FILE));
        ModelPieces.cut(src, models.resolve(model), ModelFile.FILE, sha, new ModelPieces.Source(model, "r1", "test", "MIT"), 1_000);
        return sha;
    }

    static BundledSettings settings(Path models, Path home, Duration idle, Duration startTimeout, int minRamGb) {
        return new BundledSettings(models, home, "test-node", "rt-test", null, BundledSettings.Start.ON_DEMAND, idle, 2, 512, minRamGb, startTimeout);
    }

    static LlmSettings llm(String model) {
        Map<String, String> p = new HashMap<>();
        p.put("suci.llm.providers", "bundled");
        p.put("suci.llm.provider.bundled.model", model);
        p.put("suci.llm.request-timeout-seconds", "10");
        return LlmSettings.from(p::get);
    }

    /** Launches {@link FakeLlamaServer} in this JVM's Java with this JVM's class path. */
    static BundledProvider.Launcher fake(String mode) {
        return s -> new BundledProvider.Launch(fakeCommand(mode), null, Map.of("runtime", "fake"));
    }

    static List<String> fakeCommand(String mode) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
        String java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        return List.of(java, "-Xmx64m", "-cp", System.getProperty("java.class.path"), FakeLlamaServer.class.getName(), "--fake-mode", mode);
    }

    static Memory memory(long total, long available) {
        return new Memory() {
            @Override
            public long total() {
                return total;
            }

            @Override
            public long available() {
                return available;
            }
        };
    }

    static final Memory PLENTY = memory(64L << 30, 32L << 30);

    /** A clock the test moves forward. */
    static final class MovingClock extends Clock {
        private volatile Instant now = Instant.parse("2026-12-29T12:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** Every audit record a provider wrote, in order. */
    static final class Records implements BundledProvider.Audit {
        final List<Map<String, Object>> all = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public void record(String outcome, Map<String, Object> detail) {
            Map<String, Object> m = new HashMap<>(detail);
            m.put("outcome", outcome);
            all.add(m);
        }

        long count(String outcome, String event) {
            return all.stream().filter(m -> outcome.equals(m.get("outcome")) && event.equals(m.get("event"))).count();
        }
    }
}
