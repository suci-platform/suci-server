// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ml.lock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** models.lock v2 (Sprint 12 foundation): read, checked, refused in one sentence; Release 1's v1 still read, without cards. */
class ModelsLockTest {

    static final String A = "a".repeat(64);
    static final String B = "b".repeat(64);

    static final String V2 = """
            {
              "lock_version": 2,
              "default": "gliner_medium-v2.1",
              "models": {
                "gliner_medium-v2.1": {
                  "role": "tier2", "kind": "gliner-span-uniencoder",
                  "source": "https://huggingface.co/urchade/gliner_medium-v2.1", "revision": "40ec419335d09393f298636f471328b722c6da9e",
                  "licence": "Apache-2.0", "licence_evidence": {"url": "https://huggingface.co/urchade/gliner_medium-v2.1", "line": "License: apache-2.0"},
                  "files": {"model.onnx": {"sha256": "%s", "size": 3}, "tokenizer.json": {"sha256": "%s", "size": 2}},
                  "card": {"path": "cards/gliner_medium-v2.1.json", "sha256": "%s"}
                },
                "phi-4-mini-instruct": {
                  "role": "llm", "source": "https://huggingface.co/microsoft/Phi-4-mini-instruct", "revision": "r1", "licence": "MIT",
                  "licence_evidence": {"url": "https://huggingface.co/microsoft/Phi-4-mini-instruct", "line": "license: mit"},
                  "files": {"phi-4-mini-q4.gguf": {"sha256": "%s", "size": 5}},
                  "card": {"path": "cards/phi-4-mini.json", "sha256": "%s"}
                },
                "hosted-llm": {
                  "role": "llm", "source": "https://example.org/hosted", "revision": "2026-12", "licence": "proprietary",
                  "licence_evidence": {"url": "https://example.org/terms", "line": "terms of service"},
                  "runtime": {"provider": "bank-cloud", "model": "some-model-2026-12"},
                  "card": {"path": "cards/hosted.json", "sha256": "%s"}
                }
              }
            }
            """.formatted(A, B, B, B, A, A);

    @Test
    void readsVersionTwo() {
        byte[] bytes = V2.getBytes(StandardCharsets.UTF_8);
        ModelsLock lock = ModelsLock.parse(bytes);
        assertEquals(2, lock.version());
        assertEquals(ModelsLock.sha256(bytes), lock.sha256(), "the digest of the file's bytes, as the worker reports it");
        ModelsLock.Entry g = lock.defaultEntry().orElseThrow();
        assertEquals(ModelsLock.Role.TIER2, g.role());
        assertEquals("gliner-span-uniencoder", g.kind());
        assertEquals(Optional.of(A), g.modelSha256());
        assertEquals("cards/gliner_medium-v2.1.json", g.card().orElseThrow().path());
        assertEquals("License: apache-2.0", g.licenceEvidence().line());
        assertEquals(Optional.of(B), lock.entry("phi-4-mini-instruct").orElseThrow().modelSha256(), "a GGUF's own hash");
        ModelsLock.Entry hosted = lock.entry("hosted-llm").orElseThrow();
        assertTrue(hosted.hosted());
        assertEquals(new ModelsLock.Runtime("bank-cloud", "some-model-2026-12"), hosted.runtime());
        assertTrue(hosted.files().isEmpty());
        assertEquals(Optional.empty(), hosted.modelSha256());
    }

    @Test
    void readsReleaseOnesVersionOneWithoutCards() {
        String v1 = """
                {"default": "multilingual-e5-small", "lock_version": 1, "models": {"multilingual-e5-small": {"exported_with": "",
                  "files": {"model.onnx": {"sha256": "%s", "size": 470268510}}, "format": "onnx", "kind": "e5-text-encoder", "licence": "MIT",
                  "licence_evidence": {"line": "license: mit", "url": "https://huggingface.co/intfloat/multilingual-e5-small"},
                  "revision": "614241f622f53c4eeff9890bdc4f31cfecc418b3", "source": "https://huggingface.co/intfloat/multilingual-e5-small"}}}
                """.formatted(A);
        ModelsLock lock = ModelsLock.parse(v1.getBytes(StandardCharsets.UTF_8));
        assertEquals(1, lock.version());
        ModelsLock.Entry e = lock.defaultEntry().orElseThrow();
        assertEquals(ModelsLock.Role.EMBED, e.role(), "taken from its kind");
        assertFalse(e.card().isPresent());
    }

    @Test
    void refusesInOneSentence() {
        String[][] bad = {
            {V2.replace("\"lock_version\": 2", "\"lock_version\": 3"), "lock_version"},
            {V2.replace("\"role\": \"tier2\"", "\"role\": \"tier9\""), "role other than"},
            {V2.replace("\"card\": {\"path\": \"cards/phi-4-mini.json\", \"sha256\": \"" + A + "\"}", "\"x\": 1"), "no model card"},
            {V2.replace("cards/hosted.json", "../hosted.json"), "relative"},
            {V2.replace("cards/hosted.json", "C:\\\\cards\\\\hosted.json"), "relative"},
            {V2.replace("\"default\": \"gliner_medium-v2.1\"", "\"default\": \"nope\""), "default model"},
            {V2.replace("\"size\": 3", "\"size\": -3"), "SHA-256 and a size"},
            {V2.replace("\"model.onnx\"", "\"../model.onnx\""), "plain name"},
            {V2.replace("\"runtime\": {\"provider\": \"bank-cloud\", \"model\": \"some-model-2026-12\"}",
                    "\"runtime\": {\"provider\": \"bank-cloud\", \"model\": \"m\"}, \"files\": {\"x.gguf\": {\"sha256\": \"" + A + "\", \"size\": 1}}"), "both"},
            {V2.replace("\"role\": \"tier2\", \"kind\"", "\"role\": \"tier2\", \"runtime\": {\"provider\": \"p\", \"model\": \"m\"}, \"kind\""), "both"},
            {"[1, 2]", "not a JSON object"},
            {"{", "not valid JSON"},
        };
        for (String[] b : bad) {
            var e = assertThrows(ModelsLock.ModelsLockException.class, () -> ModelsLock.parse(b[0].getBytes(StandardCharsets.UTF_8)), b[1]);
            assertTrue(e.getMessage().contains(b[1]), e.getMessage());
            assertTrue(e.getMessage().endsWith("."), e.getMessage());
            assertEquals(1, e.getMessage().split("\\. ").length, "one sentence: " + e.getMessage());
        }
    }

    @Test
    void verifiesTheFilesAsTheWorkerDoes(@TempDir Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("models/m"));
        Files.write(dir.resolve("model.onnx"), new byte[] {1, 2, 3});
        String sha = ModelsLock.sha256(new byte[] {1, 2, 3});
        String lockText = """
                {"lock_version": 2, "models": {"m": {"role": "embed", "source": "s", "revision": "r", "licence": "MIT",
                  "licence_evidence": {"url": "u", "line": "l"}, "files": {"model.onnx": {"sha256": "%s", "size": 3}},
                  "card": {"path": "cards/m.json", "sha256": "%s"}}}}
                """.formatted(sha, A);
        Path lockFile = tmp.resolve("models.lock");
        Files.writeString(lockFile, lockText);
        ModelsLock lock = ModelsLock.read(lockFile);
        lock.entry("m").orElseThrow().verify(tmp.resolve("models"));
        Files.write(dir.resolve("model.onnx"), new byte[] {9});
        assertThrows(ModelsLock.ModelsLockException.class, () -> lock.entry("m").orElseThrow().verify(tmp.resolve("models")));
        Files.delete(dir.resolve("model.onnx"));
        var e = assertThrows(ModelsLock.ModelsLockException.class, () -> lock.entry("m").orElseThrow().verify(tmp.resolve("models")));
        assertEquals("The file model.onnx of the model m is missing.", e.getMessage());
    }
}
