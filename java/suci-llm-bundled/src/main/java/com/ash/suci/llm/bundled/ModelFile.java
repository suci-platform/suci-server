// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import com.ash.suci.embed.ModelPieces;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * The bundled model's GGUF, joined from its pieces in {@code <suci.models.dir>/<model>/} into {@code <suci.home>/cache/models/<model>/<sha256>/model.gguf}
 * as the embedder's model is (S11): the pin checked first, every piece's size and hash checked before anything is joined, the joined bytes hashed
 * while written, forced to the disk and moved into place atomically; a later start reuses the file after hashing it again. The models folder is
 * only read; a half-joined file has a name of its own and is never taken for the model.
 */
final class ModelFile {

    static final String FILE = "model.gguf";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** @param joined false when an earlier join was reused */
    record Ready(Path path, String sha256, long size, boolean joined) {
    }

    /** What the manifest says, before any piece is read: the model's hash (the provider's digest) and its size (the memory check). */
    record Pinned(String sha256, long size) {
    }

    private ModelFile() {
    }

    static Pinned pinned(Path modelsDir, String model) {
        ModelPieces.Entry e = entry(PinnedFolder.read(modelsDir.resolve(model), PinnedFolder.pin(model)));
        return new Pinned(e.sha256(), e.size());
    }

    /**
     * The digest the provider is known by before anything is joined: from the pin in the jar, else from the folder's manifest, else null (no pin
     * and no folder). It is the card's {@code model_sha256} and part of the replay key, so it must not wait for the model to start.
     */
    static Pinned known(Path modelsDir, String model) {
        byte[] pin = PinnedFolder.pin(model);
        if (pin != null) {
            try {
                JsonNode e = JSON.readTree(pin).path("files").path(FILE);
                String sha = e.path("sha256").asText("");
                if (sha.matches("[0-9a-f]{64}") && e.path("size").canConvertToLong()) {
                    return new Pinned(sha, e.path("size").asLong());
                }
            } catch (IOException ignored) {
                // a pin that does not parse is refused by prepare() with its own sentence
            }
            return null;
        }
        try {
            return pinned(modelsDir, model);
        } catch (ModelPieces.Failure e) {
            return null;
        }
    }

    static Ready prepare(Path modelsDir, String model, Path cacheModels, String nodeId) {
        Path folder = modelsDir.resolve(model);
        ModelPieces.Entry gguf = entry(PinnedFolder.read(folder, PinnedFolder.pin(model)));
        if (!gguf.cut()) {
            return new Ready(ModelPieces.checkWhole(folder, gguf), gguf.sha256(), gguf.size(), false);
        }
        Path dir = cacheModels.resolve(model).resolve(gguf.sha256());
        Path target = dir.resolve(FILE);
        if (reuse(target, gguf.sha256())) {
            return new Ready(target, gguf.sha256(), gguf.size(), false);
        }
        ModelPieces.checkPieces(folder, gguf);
        return new Ready(join(folder, gguf, dir, target, nodeId), gguf.sha256(), gguf.size(), true);
    }

    private static ModelPieces.Entry entry(ModelPieces.Manifest m) {
        ModelPieces.Entry e = m.file(FILE);
        if (e == null) {
            throw new ModelPieces.Failure(ModelPieces.MANIFEST + " does not list " + FILE);
        }
        return e;
    }

    static boolean reuse(Path target, String sha) {
        if (!Files.isRegularFile(target)) {
            return false;
        }
        try {
            if (ModelPieces.sha256(target).equals(sha)) {
                return true;
            }
            Files.delete(target);
            return false;
        } catch (IOException e) {
            throw new ModelPieces.Failure("the joined " + FILE + " in " + target.getParent() + " cannot be read or replaced", e);
        }
    }

    private static Path join(Path folder, ModelPieces.Entry gguf, Path dir, Path target, String nodeId) {
        Path part = dir.resolve(FILE + ".joining-" + PinnedFolder.safe(nodeId));
        try {
            PinnedFolder.createPrivate(dir);
            Files.deleteIfExists(part);                         // what a killed start of this node left
            if (Files.getFileStore(dir).getUsableSpace() < gguf.size() + (1 << 20)) {
                throw new ModelPieces.Failure("there is not enough free space in " + dir + " (" + gguf.size() + " bytes are needed)");
            }
            String sha;
            try (OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                sha = ModelPieces.join(folder, gguf, out);
            }
            if (!sha.equals(gguf.sha256())) {
                Files.deleteIfExists(part);
                throw new ModelPieces.Failure("the joined " + FILE + " does not have the hash in " + ModelPieces.MANIFEST);
            }
            try (FileChannel ch = FileChannel.open(part, StandardOpenOption.WRITE)) {
                ch.force(true);
            }
            PinnedFolder.permissions(part, "r--------");
            // another node sharing this home may have finished first: its file is used, never replaced while it may be open
            if (reuse(target, gguf.sha256())) {
                Files.deleteIfExists(part);
                return target;
            }
            try {
                Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.deleteIfExists(part);
                throw new ModelPieces.Failure("the joined " + FILE + " cannot be moved into place atomically in " + dir, e);
            }
            return target;
        } catch (ModelPieces.Failure e) {
            PinnedFolder.deleteQuietly(part);
            throw e;
        } catch (FileSystemException e) {
            PinnedFolder.deleteQuietly(part);
            throw new ModelPieces.Failure("the joined " + FILE + " cannot be written in " + dir + " (" + e.getClass().getSimpleName() + ")", e);
        } catch (IOException e) {
            PinnedFolder.deleteQuietly(part);
            throw new ModelPieces.Failure("the joined " + FILE + " cannot be written in " + dir, e);
        }
    }
}
