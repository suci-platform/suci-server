// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import static com.ash.suci.llm.bundled.BundledTestKit.MODEL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.ProviderException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S13 review items 19 and 20, before the Windows pilot (S18 §3): a close or a restart takes the provider's lock with a time limit, so a stuck child
 * never hangs shutdown; the child's log, its run folder and its key are the server user's alone.
 */
class BundledShutdownTest {

    static final CompletionRequest REQUEST = new CompletionRequest("Extract the quantities.", "<passage>Quillon Mere Bank caps it at EUR 7m.</passage>",
            "facts", "{\"type\":\"object\"}", 0, 42L, 64);

    @TempDir
    Path root;
    Path models, home;
    BundledProvider provider;

    @BeforeEach
    void setUp() throws Exception {
        models = Files.createDirectories(root.resolve("models"));
        home = Files.createDirectories(root.resolve("home"));
        BundledTestKit.tinyModel(root, models, MODEL);
    }

    @AfterEach
    void tearDown() {
        if (provider != null) {
            provider.close();
        }
    }

    BundledProvider provider(String mode, Duration startTimeout, Duration lockWait) {
        LlmSettings llm = BundledTestKit.llm(MODEL);
        provider = new BundledProvider(llm.providers().getFirst(), llm, BundledTestKit.settings(models, home, Duration.ZERO, startTimeout, 0),
                BundledTestKit.PLENTY, BundledTestKit.fake(mode), new BundledTestKit.Records(), Clock.systemUTC(), lockWait);
        return provider;
    }

    long awaitPid() throws Exception {
        Path pid = home.resolve("run").resolve(Child.fileName("test-node", "pid"));
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < until) {
            if (Files.isRegularFile(pid)) {
                String first = Files.readAllLines(pid, StandardCharsets.UTF_8).stream().findFirst().orElse("").strip();
                if (!first.isEmpty()) {
                    return Long.parseLong(first);
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("the child never started");
    }

    @Test
    void aCloseDuringAStuckStartEndsTheChildWithinTheLockWaitAndTheCallFails() throws Exception {
        BundledProvider p = provider("never-healthy", Duration.ofMinutes(5), Duration.ofMillis(500));
        CompletableFuture<Object> call = CompletableFuture.supplyAsync(() -> {
            try {
                return p.complete(REQUEST);
            } catch (ProviderException e) {
                return e;
            }
        });
        long pid = awaitPid();
        long t0 = System.nanoTime();
        p.close();
        long closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertTrue(closeMillis < 15_000, "the close waited " + closeMillis + " ms for a start that never ends");
        Object result = call.get(30, TimeUnit.SECONDS);
        assertTrue(result instanceof ProviderException, "the start gave up: " + result);
        assertEquals("The bundled language model is stopping with the server.", ((ProviderException) result).getMessage());
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "the child is ended");
    }

    @Test
    void aRestartDuringAStuckStartIsRefusedWithOneSentenceInsteadOfWaiting() throws Exception {
        BundledProvider p = provider("never-healthy", Duration.ofMinutes(5), Duration.ofMillis(300));
        CompletableFuture.runAsync(() -> {
            try {
                p.complete(REQUEST);
            } catch (ProviderException e) {
                // the close at the end of the test ends it
            }
        });
        awaitPid();
        IllegalStateException e = assertThrows(IllegalStateException.class, p::restart);
        assertEquals("The bundled language model is still starting; ask for the restart again when it is ready or has failed.", e.getMessage());
    }

    @Test
    void theChildsLogRunFolderAndKeyAreOwnerOnlyAndTheLogHoldsNoPassage() throws Exception {
        Path log = home.resolve("logs/llm-bundled.log");
        Files.createDirectories(log.getParent());
        Files.writeString(log, "an older log\n");
        boolean posix = Files.getFileStore(home).supportsFileAttributeView("posix");
        if (posix) {
            Files.setPosixFilePermissions(log, PosixFilePermissions.fromString("rw-r--r--"));
        }
        BundledProvider p = provider("ok", Duration.ofSeconds(30), BundledProvider.LOCK_WAIT);
        p.complete(REQUEST);
        Path key = home.resolve("run").resolve(Child.fileName("test-node", "key"));
        if (posix) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(log)), "the log, even one an older build left open");
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(home.resolve("run"))));
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(key)));
        }
        assertTrue(PinnedFolder.ownerOnly(log) && PinnedFolder.ownerOnly(home.resolve("run")));
        assertFalse(Files.readString(log, StandardCharsets.UTF_8).contains("Quillon"), "the log never holds passage text");
    }
}
