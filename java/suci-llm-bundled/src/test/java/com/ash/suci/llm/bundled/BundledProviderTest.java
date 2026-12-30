// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import static com.ash.suci.llm.bundled.BundledTestKit.MODEL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.LlmStatus;
import com.ash.suci.llm.spi.ProviderException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The bundled provider on a fake llama-server started as a real child process (Linux and Windows): start on demand, the key, the flags and the
 * clean environment, warm-up, the digest, memory refusal, missing files, a dying child and its restarts, start failures, orphans, the idle stop,
 * and a log that never holds a passage.
 */
class BundledProviderTest {

    static final String PASSAGE = "The facility of Zebulon Quartz Holdings is capped at EUR 5,000,000.";
    static final CompletionRequest REQUEST = new CompletionRequest("Extract the quantities.", "<passage>" + PASSAGE + "</passage>", "facts",
            "{\"type\":\"object\"}", 0, 42L, 64);

    @TempDir
    Path root;
    Path models, home;
    String sha;
    BundledTestKit.Records records;
    BundledProvider provider;

    @BeforeEach
    void setUp() throws Exception {
        models = Files.createDirectories(root.resolve("models"));
        home = Files.createDirectories(root.resolve("home"));
        sha = BundledTestKit.tinyModel(root, models, MODEL);
        records = new BundledTestKit.Records();
    }

    @AfterEach
    void tearDown() {
        if (provider != null) {
            provider.close();
        }
    }

    BundledProvider provider(String mode, Memory memory, Clock clock, Duration idle, Duration startTimeout) {
        LlmSettings llm = BundledTestKit.llm(MODEL);
        provider = new BundledProvider(llm.providers().getFirst(), llm, BundledTestKit.settings(models, home, idle, startTimeout, 0), memory,
                BundledTestKit.fake(mode), records, clock);
        return provider;
    }

    BundledProvider provider(String mode) {
        return provider(mode, BundledTestKit.PLENTY, Clock.systemUTC(), Duration.ZERO, Duration.ofSeconds(30));
    }

    @Test
    void startsOnTheFirstCallWarmsUpAndAnswersUnderTheJoinedModelsDigest() throws Exception {
        BundledProvider p = provider("ok");
        assertEquals("bundled", p.info().kind());
        assertEquals("local", p.info().residency().wire());
        assertEquals(sha, p.info().modelDigest(), "the digest is known before anything starts");
        assertEquals(LlmStatus.IDLE, p.report().get("state"));
        assertEquals(-1, p.childPid(), "nothing starts before the first call");

        Completion c = p.complete(REQUEST);
        assertEquals("{\"items\":[],\"dropped\":0}", c.text());
        assertEquals(sha, c.modelDigest(), "the child's own fingerprint is not the model's identity");
        assertEquals(12, c.tokensIn());
        assertEquals(LlmStatus.READY, p.report().get("state"));
        assertTrue(Files.isRegularFile(home.resolve("cache/models").resolve(MODEL).resolve(sha).resolve("model.gguf")), "joined into the node's cache");

        List<String> args = Files.readAllLines(home.resolve("run/fake-args.txt"));
        String line = String.join(" ", args);
        assertTrue(line.contains("--host 127.0.0.1 --port " + p.childPort()), line);
        for (String flag : List.of("--parallel 1", "--threads 2", "--ctx-size 512", "--no-webui", "--no-slots", "--no-cache-prompt", "--offline",
                "--api-key-file", "--alias " + MODEL)) {
            assertTrue(line.contains(flag), flag + " in " + line);
        }
        assertTrue(line.contains("--model " + home.resolve("cache/models").resolve(MODEL).resolve(sha).resolve("model.gguf")), line);
        List<String> env = Files.readAllLines(home.resolve("run/fake-env.txt"));
        assertTrue(env.size() <= 4 && env.stream().noneMatch(k -> k.toUpperCase().contains("PROXY") || k.startsWith("LLAMA_ARG")),
                "a clean environment: " + env);

        // the key: fresh, the server's user's only, required by the child
        Path key = home.resolve("run").resolve(Child.fileName("test-node", "key"));
        assertEquals(65, Files.readString(key).length(), "256 bits in hex and a line end");
        if (Files.getFileStore(key).supportsFileAttributeView("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(key)));
        }
        HttpResponse<String> nokey = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + p.childPort()
                + "/v1/chat/completions")).POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, nokey.statusCode(), "the child answers no one without the key");

        assertEquals(1, records.count("ALLOWED", "start"));
        Map<String, Object> start = records.all.getFirst();
        assertEquals(sha, start.get("modelSha256"));
        assertEquals("fake", start.get("runtime"));
        long pid = p.childPid();
        assertTrue(Files.readString(home.resolve("run").resolve(Child.fileName("test-node", "pid"))).startsWith(pid + "\n"));

        String log = Files.readString(home.resolve("logs/llm-bundled.log"), StandardCharsets.UTF_8);
        assertTrue(log.contains("fake llama-server: mode ok"), "the child's output goes to logs/llm-bundled.log");
        assertFalse(log.contains("Zebulon") || records.all.toString().contains("Zebulon") || p.report().toString().contains("Zebulon"),
                "no passage text in the log, the audit or the status");

        p.close();
        ProcessHandle.of(pid).ifPresent(h -> {
            try {
                h.onExit().get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "the child ends with the server");
        assertFalse(Files.exists(home.resolve("run").resolve(Child.fileName("test-node", "pid"))));
        assertFalse(Files.exists(key));
        assertEquals(1, records.count("ALLOWED", "stop"));
    }

    @Test
    void shortMemoryIsRefusedWithOneSentenceAndTheNextCallTriesAgain() throws Exception {
        long gb = 1L << 30;
        long[] free = {gb / 2};
        Memory memory = new Memory() {
            @Override
            public long total() {
                return 16 * gb;
            }

            @Override
            public long available() {
                return free[0];
            }
        };
        BundledTestKit.MovingClock clock = new BundledTestKit.MovingClock();
        BundledProvider p = provider("ok", memory, clock, Duration.ZERO, Duration.ofSeconds(30));
        ProviderException e = assertThrows(ProviderException.class, () -> p.complete(REQUEST));
        assertEquals("The bundled language model " + MODEL + " was not started: it needs about 1.0 GB of free memory and this machine has 0.5 GB.",
                e.getMessage());
        assertEquals(ProviderException.Kind.UNAVAILABLE, e.kind());
        assertEquals(LlmStatus.UNAVAILABLE, p.report().get("state"));
        assertEquals(e.getMessage(), p.report().get("problem"));
        assertEquals(-1, p.childPid());
        assertEquals(1, records.count("FAILED", "start"));
        assertFalse(Files.exists(home.resolve("cache/models")), "refused on the pinned size, before a piece was joined");
        free[0] = 8 * gb;
        // within the pause after a refusal: the same sentence and when to try again, and no new attempt
        ProviderException paused = assertThrows(ProviderException.class, () -> p.complete(REQUEST));
        assertEquals(e.getMessage(), paused.getMessage());
        assertEquals(Optional.of(BundledProvider.REFUSAL_PAUSE), paused.retryAfter());
        assertEquals(1, records.count("FAILED", "start"));
        clock.advance(BundledProvider.REFUSAL_PAUSE);
        p.complete(REQUEST);
        assertEquals(LlmStatus.READY, p.report().get("state"), "after the pause the next call tries again");

        LlmSettings llm = BundledTestKit.llm(MODEL);
        BundledProvider small = new BundledProvider(llm.providers().getFirst(), llm, BundledTestKit.settings(models, home, Duration.ZERO,
                Duration.ofSeconds(30), 8), BundledTestKit.memory(4 * gb, 3 * gb), BundledTestKit.fake("ok"), records, Clock.systemUTC());
        assertEquals("The bundled language model " + MODEL + " was not started: it needs a machine with at least 8 GB of memory and this one has 4.0 GB.",
                assertThrows(ProviderException.class, () -> small.complete(REQUEST)).getMessage());
        small.close();
    }

    @Test
    void aMissingModelFolderIsOneSentenceAndTheFactorySaysWhyTheDefaultIsOff() throws Exception {
        LlmSettings llm = BundledTestKit.llm("absent-model");
        provider = new BundledProvider(llm.providers().getFirst(), llm, BundledTestKit.settings(models, home, Duration.ZERO, Duration.ofSeconds(5), 0),
                BundledTestKit.PLENTY, BundledTestKit.fake("ok"), records, Clock.systemUTC());
        assertEquals("absent-model", provider.info().modelDigest(), "no pin and no folder: the configured digest, which no card matches");
        ProviderException e = assertThrows(ProviderException.class, () -> provider.complete(REQUEST));
        assertEquals("The bundled language model absent-model is not available: the folder " + models.resolve("absent-model") + " does not exist.",
                e.getMessage());

        BundledSettings s = BundledTestKit.settings(models, home, Duration.ZERO, Duration.ofSeconds(5), 0);
        assertEquals("The bundled language model is not available on this node: there is no model folder " + models.resolve("absent-model")
                + ", so Tier 3 is off.", BundledProviderFactory.missing(s, "absent-model"));
        String noRuntime = BundledProviderFactory.missing(s, MODEL);
        assertNotNull(noRuntime);
        assertTrue(noRuntime.contains("there is no runtime folder " + models.resolve("runtime").resolve("rt-test")), noRuntime);

        BundledProviderFactory f = new BundledProviderFactory(s, records, () -> LlmSettings.off());
        assertEquals(Map.of("state", "off"), f.report());
        BundledProviderFactory g = new BundledProviderFactory(s, records, () -> llm);
        assertEquals(Map.of("state", "idle"), g.report());
    }

    @Test
    void aChildThatDiesIsStartedAgainAfterAGrowingPauseAndAtMostThreeTimesInTenMinutes() throws Exception {
        BundledTestKit.MovingClock clock = new BundledTestKit.MovingClock();
        BundledProvider p = provider("die-after-1", BundledTestKit.PLENTY, clock, Duration.ZERO, Duration.ofSeconds(30));
        for (int death = 1; death <= 4; death++) {
            long before = p.childPid();
            ProviderException e = assertThrows(ProviderException.class, () -> p.complete(REQUEST), "death " + death);
            assertEquals(ProviderException.Kind.UNAVAILABLE, e.kind());
            assertTrue(p.childPid() == -1 && before == -1, "the dead child is gone");
            if (death < 4) {
                ProviderException paused = assertThrows(ProviderException.class, () -> p.complete(REQUEST));
                assertEquals("The bundled language model " + MODEL + " stopped and is started again after a pause.", paused.getMessage());
                assertEquals(Optional.of(Duration.ofSeconds(1L << (death - 1))), paused.retryAfter(), "1 s, 2 s, 4 s");
                clock.advance(Duration.ofSeconds(1L << (death - 1)));
            }
        }
        String gaveUp = "The bundled language model " + MODEL + " failed 4 times in 10 minutes and is not started again until the server restarts.";
        assertEquals(LlmStatus.UNAVAILABLE, p.report().get("state"));
        assertEquals(gaveUp, p.report().get("problem"));
        assertEquals(gaveUp, assertThrows(ProviderException.class, () -> p.complete(REQUEST)).getMessage());
        assertEquals(4, records.count("ALLOWED", "start"));
        assertEquals(4, records.count("FAILED", "died"));

        p.restart();                                                     // an administrator's restart forgets the failures
        assertEquals(LlmStatus.IDLE, p.report().get("state"));
        assertThrows(ProviderException.class, () -> p.complete(REQUEST));
        assertEquals(5, records.count("ALLOWED", "start"));
    }

    @Test
    void aChildThatNeverBecomesReadyOrFailsItsWarmUpIsEndedWithOneSentence() throws Exception {
        BundledProvider p = provider("never-healthy", BundledTestKit.PLENTY, Clock.systemUTC(), Duration.ZERO, Duration.ofSeconds(2));
        assertEquals("The bundled language model " + MODEL + " was not started: llama-server did not report ready within 2 s.",
                assertThrows(ProviderException.class, () -> p.complete(REQUEST)).getMessage());
        assertFalse(Files.exists(home.resolve("run").resolve(Child.fileName("test-node", "pid"))), "the child that never became ready was ended");
        p.close();

        BundledProvider q = provider("exit-on-load");
        assertEquals("The bundled language model " + MODEL + " was not started: llama-server ended while loading the model; see logs/llm-bundled.log.",
                assertThrows(ProviderException.class, () -> q.complete(REQUEST)).getMessage());
        q.close();

        BundledProvider r = provider("bad-warmup");
        assertEquals("The bundled language model " + MODEL + " was not started: its warm-up answer was not the JSON it was asked for.",
                assertThrows(ProviderException.class, () -> r.complete(REQUEST)).getMessage());
        assertEquals(LlmStatus.UNAVAILABLE, r.report().get("state"));
        assertEquals(3, records.count("FAILED", "start"));
    }

    @Test
    void aChildThatEndsRightAfterItsWarmUpIsNotReady() throws Exception {
        BundledProvider p = provider("exit-after-warmup");
        assertEquals("The bundled language model " + MODEL + " was not started: llama-server ended right after its warm-up; see logs/llm-bundled.log.",
                assertThrows(ProviderException.class, () -> p.complete(REQUEST)).getMessage());
        assertEquals(LlmStatus.UNAVAILABLE, p.report().get("state"));
        assertEquals(-1, p.childPid(), "never handed out");
        assertEquals(0, records.count("ALLOWED", "start"));
        assertEquals(1, records.count("FAILED", "start"));
    }

    @Test
    void theKeyAndPidFilesCarryTheNodeIdSoNodesSharingAHomeKeepApart() throws Exception {
        BundledSettings a = BundledTestKit.settings(models, home, Duration.ZERO, Duration.ofSeconds(5), 0);
        BundledSettings b = new BundledSettings(models, home, "node b/2", "rt-test", null, BundledSettings.Start.ON_DEMAND, Duration.ZERO, 2, 512, 0,
                Duration.ofSeconds(5));
        assertEquals(home.resolve("run").resolve("llm-bundled-test-node.pid"), a.pidFile());
        assertEquals(home.resolve("run").resolve("llm-bundled-test-node.key"), a.keyFile());
        assertEquals(home.resolve("run").resolve("llm-bundled-node_b_2.pid"), b.pidFile(), "kept to a file name");
        // node b's running child, named in node b's pid file: this node's start and orphan check leave both alone
        Path run = Files.createDirectories(home.resolve("run"));
        Path key = run.resolve("other.key");
        Files.writeString(key, "k\n");
        int port;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
        List<String> cmd = new java.util.ArrayList<>(BundledTestKit.fakeCommand("ok"));
        cmd.addAll(List.of("--host", "127.0.0.1", "--port", String.valueOf(port), "--api-key-file", key.toString()));
        Process other = new ProcessBuilder(cmd).directory(run.toFile()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            Files.writeString(b.pidFile(), other.pid() + "\n" + other.info().command().orElseThrow() + "\n");
            provider("ok").complete(REQUEST);
            assertTrue(other.isAlive(), "node b's child is not this node's to end");
            assertTrue(Files.exists(b.pidFile()), "node b's file is left alone");
            assertTrue(Files.exists(a.pidFile()) && Files.exists(a.keyFile()));
            assertEquals(0, records.count("ALLOWED", "orphan-ended"));
        } finally {
            other.destroyForcibly();
        }
    }

    @Test
    void aChildLeftByAKilledJvmIsEndedOnlyWhenItIsStillOurs() throws Exception {
        Path run = Files.createDirectories(home.resolve("run"));
        Path key = run.resolve("orphan.key");
        Files.writeString(key, "k\n");
        int port;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
        List<String> cmd = new java.util.ArrayList<>(BundledTestKit.fakeCommand("ok"));
        cmd.addAll(List.of("--host", "127.0.0.1", "--port", String.valueOf(port), "--api-key-file", key.toString()));
        Process orphan = new ProcessBuilder(cmd).directory(run.toFile()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            Files.writeString(run.resolve(Child.fileName("test-node", "pid")), orphan.pid() + "\n" + orphan.info().command().orElseThrow() + "\n");
            provider("ok");
            assertTrue(orphan.waitFor(15, TimeUnit.SECONDS), "the orphan was ended");
            assertEquals(1, records.count("ALLOWED", "orphan-ended"));
            assertFalse(Files.exists(run.resolve(Child.fileName("test-node", "pid"))));
        } finally {
            orphan.destroyForcibly();
        }

        // a live process whose command is not the one written (a reused process id) is never touched
        Files.writeString(run.resolve(Child.fileName("test-node", "pid")), ProcessHandle.current().pid() + "\n" + root.resolve("not-our-runtime") + "\n");
        assertEquals(Optional.empty(), Child.endOrphan(run.resolve(Child.fileName("test-node", "pid"))));
        assertTrue(ProcessHandle.current().isAlive());
        assertFalse(Files.exists(run.resolve(Child.fileName("test-node", "pid"))));
    }

    @Test
    void anIdleChildIsStoppedAndTheNextCallStartsItAgain() throws Exception {
        BundledTestKit.MovingClock clock = new BundledTestKit.MovingClock();
        BundledProvider p = provider("ok", BundledTestKit.PLENTY, clock, Duration.ofMinutes(30), Duration.ofSeconds(30));
        p.complete(REQUEST);
        long first = p.childPid();
        clock.advance(Duration.ofMinutes(29));
        p.stopIfIdle();
        assertEquals(first, p.childPid(), "not yet idle long enough");
        clock.advance(Duration.ofMinutes(2));
        p.stopIfIdle();
        assertEquals(-1, p.childPid());
        assertEquals(LlmStatus.IDLE, p.report().get("state"));
        assertTrue(records.all.stream().anyMatch(m -> "stop".equals(m.get("event")) && "idle".equals(m.get("reason"))));
        p.complete(REQUEST);
        assertTrue(p.childPid() > 0 && p.childPid() != first);
        assertEquals(2, records.count("ALLOWED", "start"));
    }
}
