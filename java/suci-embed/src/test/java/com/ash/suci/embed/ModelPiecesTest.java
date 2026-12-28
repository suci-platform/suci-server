// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Random;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Cut and join (S11 §1, §2) on a 1 MB random file in 100 kB pieces, in a test folder (the module's target, never /tmp): every failure gives its
 * sentence, a joined file is reused, a damaged one is joined again, and a half-written join is never taken for the model. No model needed.
 */
class ModelPiecesTest {

    @TempDir
    Path dir;
    Path whole, models, folder, cache;
    byte[] bytes;
    String pin;

    @BeforeEach
    void cut() throws IOException {
        whole = dir.resolve("whole");
        Files.createDirectories(whole);
        bytes = new byte[1_000_000];
        new Random(7).nextBytes(bytes);
        Files.write(whole.resolve("model.onnx"), bytes);
        Files.writeString(whole.resolve("tokenizer.json"), "{\"model\":{}}\n");
        Files.writeString(whole.resolve("config.json"), "{\"hidden_size\":384}\n");
        pin = HexFormat.of().formatHex(ModelPieces.digest().digest(bytes));
        models = dir.resolve("models");
        folder = models.resolve("m");
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("LICENSE"), "MIT\n");
        cache = dir.resolve("home").resolve("cache").resolve("models");
        ModelPieces.cut(whole, folder, "model.onnx", pin, new ModelPieces.Source("m", "r1", "https://example.invalid/m", "MIT"), 100_000);
    }

    @Test
    void cutsIntoNumberedPiecesAndTheManifestReadsBack() throws IOException {
        ModelPieces.Manifest m = ModelPieces.read(folder);
        ModelPieces.Entry e = m.file("model.onnx");
        assertEquals(10, e.pieces().size());
        assertEquals("model.onnx.part-01", e.pieces().getFirst().name());
        assertEquals("model.onnx.part-10", e.pieces().getLast().name());
        assertEquals(1_000_000, e.size());
        assertEquals(pin, e.sha256());
        assertFalse(Files.exists(folder.resolve("model.onnx")), "the whole file is not copied");
        assertTrue(m.file("LICENSE") != null && m.file("tokenizer.json") != null && m.file("config.json") != null, "every file is listed");
        for (Path p : Files.list(folder).toList()) {
            assertTrue(Files.size(p) <= 100_000, p + " is over the piece size");
        }
        assertTrue(Files.readString(folder.resolve(ModelPieces.MANIFEST)).indexOf('\r') < 0, "LF line ends on every system");
    }

    @Test
    void joinsIntoTheCacheAndReusesItThen() throws IOException {
        ModelFolder.Ready r = ModelFolder.prepare(models, "m", pin, cache, "node-1");
        assertTrue(r.joined());
        assertArrayEquals(bytes, Files.readAllBytes(r.model()));
        assertEquals(cache.resolve("m").resolve(pin).resolve("model.onnx"), r.model());
        assertEquals(folder.resolve("tokenizer.json"), r.tokenizer(), "read where it is, not copied");
        if (Files.getFileStore(r.model()).supportsFileAttributeView("posix")) {
            assertEquals("r--------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(r.model())));
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(r.model().getParent())));
        }
        ModelFolder.Ready again = ModelFolder.prepare(models, "m", pin, cache, "node-1");
        assertFalse(again.joined(), "the second start reuses the joined file");
    }

    @Test
    void aDamagedJoinedFileIsJoinedAgain() throws IOException {
        Path model = ModelFolder.prepare(models, "m", pin, cache, "node-1").model();
        model.toFile().setWritable(true);
        byte[] bad = bytes.clone();
        bad[500_000] ^= 1;
        Files.write(model, bad);
        ModelFolder.Ready r = ModelFolder.prepare(models, "m", pin, cache, "node-1");
        assertTrue(r.joined());
        assertArrayEquals(bytes, Files.readAllBytes(r.model()));
    }

    @Test
    void aHalfWrittenJoinIsNeverTakenForTheModel() throws IOException {
        Path dirOf = cache.resolve("m").resolve(pin);
        Files.createDirectories(dirOf);
        Files.write(dirOf.resolve("model.onnx.joining-node-2"), java.util.Arrays.copyOf(bytes, 300_000));   // another node, killed mid-join
        Files.write(dirOf.resolve("model.onnx.joining-node-1"), java.util.Arrays.copyOf(bytes, 300_000));   // this node, killed mid-join
        ModelFolder.Ready r = ModelFolder.prepare(models, "m", pin, cache, "node-1");
        assertTrue(r.joined());
        assertArrayEquals(bytes, Files.readAllBytes(r.model()));
        assertFalse(Files.exists(dirOf.resolve("model.onnx.joining-node-1")), "this node's leftover is deleted");
    }

    @Test
    void eachFailureHasItsSentence() throws IOException {
        assertEquals("the folder " + models.resolve("other") + " does not exist", fail(() -> ModelFolder.prepare(models, "other", pin, cache, "n")));
        assertEquals("pieces.json pins model.onnx to a hash that is not the one in embed_models",
                fail(() -> ModelFolder.prepare(models, "m", "0".repeat(64), cache, "n")));

        Path p7 = folder.resolve("model.onnx.part-07");
        byte[] keep = Files.readAllBytes(p7);
        byte[] flipped = keep.clone();
        flipped[10] ^= 1;
        Files.write(p7, flipped);
        assertEquals("piece model.onnx.part-07 does not have the hash in pieces.json", fail(() -> ModelFolder.prepare(models, "m", pin, cache, "n")));
        Files.write(p7, java.util.Arrays.copyOf(keep, keep.length - 1));
        assertEquals("piece model.onnx.part-07 does not have the size in pieces.json", fail(() -> ModelFolder.prepare(models, "m", pin, cache, "n")));
        Files.delete(p7);
        assertEquals("piece model.onnx.part-07 is missing", fail(() -> ModelFolder.prepare(models, "m", pin, cache, "n")));
        Files.write(p7, keep);

        Files.writeString(folder.resolve("tokenizer.json"), "{\"model\":{ }}\n");
        assertEquals("file tokenizer.json does not have the size in pieces.json", fail(() -> ModelFolder.prepare(models, "m", pin, cache, "n")));
        Files.writeString(folder.resolve("tokenizer.json"), "{\"model\":{}}\r");
        assertEquals("file tokenizer.json does not have the hash in pieces.json", fail(() -> ModelFolder.prepare(models, "m", pin, cache, "n")));
        Files.writeString(folder.resolve("tokenizer.json"), "{\"model\":{}}\n");

        Path manifest = folder.resolve(ModelPieces.MANIFEST);
        String text = Files.readString(manifest);
        Files.writeString(manifest, text.replace("\"size\" : 1000000,", "\"size\" : 1000001,"));
        assertEquals("the pieces of model.onnx in pieces.json do not add up to its size", fail(() -> ModelFolder.prepare(models, "m", pin, cache, "n")));
        Files.delete(manifest);
        assertEquals("there is no pieces.json in " + folder, fail(() -> ModelFolder.prepare(models, "m", pin, cache, "n")));
        Files.writeString(manifest, text);
        assertTrue(ModelFolder.prepare(models, "m", pin, cache, "n").joined(), "whole again: it joins");
    }

    @Test
    void theCutterRefusesAFileWithoutTheGivenHash() {
        assertEquals("model.onnx in " + whole + " does not have the hash given with --sha256",
                fail(() -> ModelPieces.cut(whole, dir.resolve("out"), "model.onnx", "1".repeat(64), new ModelPieces.Source("m", "", "", ""), 100_000)));
        assertEquals("a piece may hold from 1 to 49000000 bytes",
                fail(() -> ModelPieces.cut(whole, dir.resolve("out"), "model.onnx", pin, new ModelPieces.Source("m", "", "", ""), 50_000_000)));
    }

    @Test
    void theToolVerifiesAFolder() throws IOException {
        String out = ModelPieces.run(new String[] {"--verify", folder.toString()});
        assertTrue(out.contains("is whole: 4 files"), out);
        Files.write(folder.resolve("model.onnx.part-03"), "x".getBytes(StandardCharsets.UTF_8));
        assertEquals("piece model.onnx.part-03 does not have the size in pieces.json", fail(() -> ModelPieces.run(new String[] {"--verify", folder.toString()})));
    }

    interface Call {
        Object call() throws Exception;
    }

    static String fail(Call c) {
        return assertThrows(ModelPieces.Failure.class, () -> c.call()).getMessage();
    }

    @Test
    void theOperatorSeesOneSentence() {
        assertEquals("The embedding model multilingual-e5-small was not loaded: piece model.onnx.part-07 does not have the hash in pieces.json.",
                OnnxEmbedder.sentence("multilingual-e5-small", "piece model.onnx.part-07 does not have the hash in pieces.json"));
    }
}
