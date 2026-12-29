// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The pinned manifest (S11 §1), checked everywhere; the files of the models folder against it, where that folder is. */
class ManifestTest {

    @Test
    void theCheckedInManifestPinsTheModel() throws Exception {
        Path folder = Fixtures.pinsDir().resolve(Fixtures.MODEL);
        ModelPieces.Manifest m = ModelPieces.read(folder);
        ModelPieces.Entry onnx = m.file("model.onnx");
        assertEquals(Fixtures.PIN, onnx.sha256());
        assertEquals(470_268_510L, onnx.size());
        assertEquals(10, onnx.pieces().size());
        assertEquals(470_268_510L, onnx.pieces().stream().mapToLong(ModelPieces.Piece::size).sum());
        assertEquals("614241f622f53c4eeff9890bdc4f31cfecc418b3", m.revision());
        assertEquals("MIT", m.licence());
        assertEquals("0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39", m.file("tokenizer.json").sha256());
        assertEquals("bbb7c1333fc4b3e27fbc9cd5d2070aabcc1d4dfb99917c3633e772f97545a6b6", m.file("config.json").sha256());
        for (String name : new String[] {"card.md", "LICENSE"}) {
            ModelPieces.checkWhole(folder, m.file(name));
        }
    }

    @Test
    void theModelsFolderHoldsWhatThePinSays() throws Exception {
        Path folder = Fixtures.modelsDir().resolve(Fixtures.MODEL);
        assertArrayEquals(Files.readAllBytes(Fixtures.pinsDir().resolve(Fixtures.MODEL).resolve(ModelPieces.MANIFEST)),
                Files.readAllBytes(folder.resolve(ModelPieces.MANIFEST)));
        ModelPieces.Manifest m = ModelPieces.read(folder);
        for (ModelPieces.Piece p : m.file("model.onnx").pieces()) {
            assertEquals(p.size(), Files.size(folder.resolve(p.name())), p.name());
        }
        try (Stream<Path> s = Files.list(folder)) {
            for (Path p : s.toList()) {
                String name = p.getFileName().toString();
                assertTrue(Files.size(p) <= ModelPieces.PIECE_BYTES, name + " is over 49,000,000 bytes");
                assertTrue(name.equals(ModelPieces.MANIFEST) || m.file(name) != null || name.startsWith("model.onnx.part-"), name + " is not in the manifest");
            }
        }
    }
}
