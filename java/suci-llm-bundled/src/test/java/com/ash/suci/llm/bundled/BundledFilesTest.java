// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import static com.ash.suci.llm.bundled.BundledTestKit.MODEL;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.embed.ModelPieces;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The bundled model's files: the GGUF joined from pinned pieces, and the runtime package unpacked and checked file by file. */
class BundledFilesTest {

    @TempDir
    Path root;

    @Test
    void theGgufIsJoinedOnceReusedAfterAHashAndRefusedWhenAPieceIsWrong() throws Exception {
        Path models = Files.createDirectories(root.resolve("models")), cache = root.resolve("home/cache/models");
        String sha = BundledTestKit.tinyModel(root, models, MODEL);
        assertEquals(new ModelFile.Pinned(sha, 3000), ModelFile.known(models, MODEL), "no pin in the jar: the folder's manifest");

        ModelFile.Ready first = ModelFile.prepare(models, MODEL, cache, "node-1");
        assertTrue(first.joined());
        assertEquals(cache.resolve(MODEL).resolve(sha).resolve("model.gguf"), first.path());
        assertArrayEquals(Files.readAllBytes(root.resolve("src-" + MODEL).resolve("model.gguf")), Files.readAllBytes(first.path()));
        assertFalse(ModelFile.prepare(models, MODEL, cache, "node-1").joined(), "reused after hashing it again");
        if (Files.getFileStore(first.path()).supportsFileAttributeView("posix")) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first.path().getParent())));
        }

        first.path().toFile().setWritable(true);
        Files.write(first.path(), new byte[] {1, 2, 3});
        assertTrue(ModelFile.prepare(models, MODEL, cache, "node-1").joined(), "an altered joined file is joined again");

        Path piece = models.resolve(MODEL).resolve("model.gguf.part-02");
        byte[] b = Files.readAllBytes(piece);
        b[10] ^= 1;
        Files.write(piece, b);
        ModelPieces.Failure f = assertThrows(ModelPieces.Failure.class, () -> ModelFile.prepare(models, MODEL, root.resolve("other-cache"), "node-1"));
        assertEquals("piece model.gguf.part-02 does not have the hash in pieces.json", f.getMessage());
        try (var left = Files.list(root.resolve("other-cache").resolve(MODEL).resolve(sha).getParent().getParent())) {
            assertTrue(left.allMatch(p -> !p.getFileName().toString().contains("joining")), "nothing half-joined is left");
        } catch (java.nio.file.NoSuchFileException nothingWritten) {
            // the pieces are checked before the cache folder is made
        }
    }

    @Test
    void aFolderWhosePiecesJsonIsNotThePinnedOneIsRefusedBeforeAPieceIsRead() throws Exception {
        Path models = Files.createDirectories(root.resolve("models"));
        BundledTestKit.tinyModel(root, models, "pinned-test-model");
        assertEquals(new ModelFile.Pinned("a".repeat(64), 3000), ModelFile.known(models, "pinned-test-model"), "the pin in the jar names the digest");
        ModelPieces.Failure f = assertThrows(ModelPieces.Failure.class, () -> ModelFile.prepare(models, "pinned-test-model", root.resolve("cache"), "n"));
        assertEquals("pieces.json in " + models.resolve("pinned-test-model") + " is not the one this server was built with", f.getMessage());
        assertFalse(Files.exists(root.resolve("cache")));
    }

    /** A runtime folder as tools/llama-runtime/package.sh writes it, with an entry that tries to leave the folder. */
    Path runtimeFolder(Path models) throws Exception {
        Path folder = Files.createDirectories(models.resolve("runtime/rt-test/linux-x64"));
        byte[] exe = "#!/bin/sh\necho fake\n".getBytes(StandardCharsets.UTF_8), lib = "library bytes".getBytes(StandardCharsets.UTF_8);
        try (OutputStream out = Files.newOutputStream(folder.resolve("llama-runtime.zip")); ZipOutputStream z = new ZipOutputStream(out)) {
            for (Object[] e : new Object[][] {{"llama-server", exe}, {"libggml.so.1", lib}, {"../escape", lib}, {"extra.txt", lib}}) {
                z.putNextEntry(new ZipEntry((String) e[0]));
                z.write((byte[]) e[1]);
                z.closeEntry();
            }
        }
        Files.writeString(folder.resolve("runtime.json"), "{ \"runtime\" : \"llama-server\", \"version\" : \"v1.2.0\", \"commit\" : \"7b923e60\", "
                + "\"platform\" : \"linux-x64\", \"executable\" : \"llama-server\", \"portable\" : false, \"files\" : { "
                + "\"llama-server\" : { \"size\" : " + exe.length + ", \"sha256\" : \"" + sha(exe) + "\" }, "
                + "\"libggml.so.1\" : { \"size\" : " + lib.length + ", \"sha256\" : \"" + sha(lib) + "\" } } }\n");
        Files.writeString(folder.resolve("LICENSE"), "MIT\n");
        String zipSha = ModelPieces.sha256(folder.resolve("llama-runtime.zip"));
        ModelPieces.cut(folder, folder, "llama-runtime.zip", zipSha, new ModelPieces.Source("rt-test-linux-x64", "7b923e60", "test", "MIT"),
                ModelPieces.PIECE_BYTES);
        return folder;
    }

    static String sha(byte[] b) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(b));
    }

    @Test
    void theRuntimeIsUnpackedIntoTheCacheCheckedFileByFileAndUnpackedAgainWhenAltered() throws Exception {
        Path models = Files.createDirectories(root.resolve("models")), home = root.resolve("home");
        Path folder = runtimeFolder(models);
        BundledSettings s = BundledTestKit.settings(models, home, Duration.ZERO, Duration.ofSeconds(5), 0);
        RuntimePackage.Ready r = RuntimePackage.prepare(s, "linux-x64", "node-1");
        String zipSha = ModelPieces.sha256(folder.resolve("llama-runtime.zip"));
        assertEquals(home.resolve("cache/runtime").resolve(zipSha), r.dir());
        assertEquals(r.dir().resolve("llama-server"), r.executable());
        assertEquals("v1.2.0", r.version());
        assertFalse(r.portable());
        assertTrue(Files.isRegularFile(r.dir().resolve("libggml.so.1")));
        assertFalse(Files.exists(r.dir().resolve("extra.txt")), "only what runtime.json lists is written");
        assertFalse(Files.exists(home.resolve("cache/escape")) || Files.exists(r.dir().resolve("../escape")), "no path leaves the folder");
        if (Files.getFileStore(r.dir()).supportsFileAttributeView("posix")) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(r.dir())));
            assertTrue(Files.isExecutable(r.executable()));
        }

        r.dir().resolve("libggml.so.1").toFile().setWritable(true);
        Files.writeString(r.dir().resolve("libggml.so.1"), "altered");
        RuntimePackage.Ready again = RuntimePackage.prepare(s, "linux-x64", "node-1");
        assertEquals("library bytes", Files.readString(again.dir().resolve("libggml.so.1")), "an altered file is unpacked again from the checked zip");

        // an operator's unpacked folder is checked against the same description
        Path mine = Files.createDirectories(root.resolve("allow-listed"));
        Files.copy(again.dir().resolve("llama-server"), mine.resolve("llama-server"));
        Files.writeString(mine.resolve("libggml.so.1"), "not the library");
        BundledSettings own = new BundledSettings(models, home, "n", "rt-test", mine, BundledSettings.Start.ON_DEMAND, Duration.ZERO, 2, 512, 0,
                Duration.ofSeconds(5));
        assertEquals("the runtime's file libggml.so.1 in " + mine + " does not have the size and hash in runtime.json",
                assertThrows(ModelPieces.Failure.class, () -> RuntimePackage.prepare(own, "linux-x64", "n")).getMessage());

        byte[] z = Files.readAllBytes(folder.resolve("llama-runtime.zip"));
        z[z.length - 30] ^= 1;
        Files.write(folder.resolve("llama-runtime.zip"), z);
        RuntimePackage.delete(home.resolve("cache/runtime"));
        assertEquals("file llama-runtime.zip does not have the hash in pieces.json",
                assertThrows(ModelPieces.Failure.class, () -> RuntimePackage.prepare(s, "linux-x64", "n")).getMessage());
    }

    @Test
    void aRuntimeFolderHoldingAFileItsDescriptionDoesNotListIsRefusedAndTheCacheIsOwnerOnly() throws Exception {
        Path models = Files.createDirectories(root.resolve("models")), home = root.resolve("home");
        runtimeFolder(models);
        // an earlier build left the cache open to others: the next start makes it the server user's alone (S13 review item 16)
        Files.createDirectories(home.resolve("cache/runtime"));
        boolean posix = Files.getFileStore(home).supportsFileAttributeView("posix");
        if (posix) {
            Files.setPosixFilePermissions(home.resolve("cache/runtime"), PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        BundledSettings s = BundledTestKit.settings(models, home, Duration.ZERO, Duration.ofSeconds(5), 0);
        RuntimePackage.Ready r = RuntimePackage.prepare(s, "linux-x64", "node-1");
        if (posix) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(home.resolve("cache/runtime"))));
        }
        Files.writeString(r.dir().resolve("libplanted.so"), "a library the loader would pick up");
        assertEquals("the runtime folder " + r.dir() + " holds libplanted.so, which runtime.json does not list; remove it",
                assertThrows(ModelPieces.Failure.class, () -> RuntimePackage.prepare(s, "linux-x64", "node-1")).getMessage());
        assertTrue(Files.exists(r.dir().resolve("libplanted.so")), "refused, not cleaned up quietly");

        // an operator's folder is held to the same rule
        Path mine = Files.createDirectories(root.resolve("allow-listed"));
        Files.delete(r.dir().resolve("libplanted.so"));
        try (var files = Files.list(r.dir())) {
            for (Path f : files.toList()) {
                Files.copy(f, mine.resolve(f.getFileName()));
            }
        }
        BundledSettings own = new BundledSettings(models, home, "n", "rt-test", mine, BundledSettings.Start.ON_DEMAND, Duration.ZERO, 2, 512, 0,
                Duration.ofSeconds(5));
        RuntimePackage.prepare(own, "linux-x64", "n");
        Files.writeString(mine.resolve("notes.txt"), "x");
        assertThrows(ModelPieces.Failure.class, () -> RuntimePackage.prepare(own, "linux-x64", "n"));
    }

    @Test
    void platformsMemoryAndLogs() throws Exception {
        assertEquals("linux-x64", RuntimePackage.platform("Linux", "amd64"));
        assertEquals("linux-aarch64", RuntimePackage.platform("Linux", "aarch64"));
        assertEquals("win-x64", RuntimePackage.platform("Windows Server 2022", "amd64"));
        assertNull(RuntimePackage.platform("Mac OS X", "aarch64"));
        assertNull(RuntimePackage.platform("Windows 11", "aarch64"));

        Path meminfo = root.resolve("meminfo");
        Files.writeString(meminfo, "MemTotal:       65000000 kB\nMemFree:         1000000 kB\nMemAvailable:   40000000 kB\n");
        assertEquals(40_000_000L * 1024, Memory.meminfo(meminfo));
        assertEquals(-1, Memory.meminfo(root.resolve("absent")));
        assertTrue(Memory.system().total() > 0);

        Path log = root.resolve("logs/llm-bundled.log");
        Files.createDirectories(log.getParent());
        Files.write(log, new byte[17 << 20]);
        Child.rotate(log);
        assertFalse(Files.exists(log));
        assertTrue(Files.exists(log.resolveSibling("llm-bundled.log.1")));

        BundledSettings d = BundledSettings.from(k -> null, root, root, "n");
        assertEquals("llama-server-v1.2.0", d.runtime());
        assertEquals(BundledSettings.Start.ON_DEMAND, d.start());
        assertEquals(Duration.ofMinutes(30), d.idle());
        assertEquals(8192, d.contextTokens());
        assertEquals(8, d.minRamGb());
        assertTrue(d.threads() >= 2 && d.threads() <= 12);
        assertEquals("suci.llm.bundled.start is on-demand or at-boot: sometimes",
                assertThrows(IllegalArgumentException.class, () -> BundledSettings.from(k -> k.endsWith("start") ? "sometimes" : null, root, root, "n"))
                        .getMessage());
    }
}
