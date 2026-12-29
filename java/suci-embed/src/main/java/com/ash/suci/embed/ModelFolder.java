// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Locale;

/**
 * The model folder (in {@code suci-models}; its {@code pieces.json} is pinned in this server's jar) made ready to load (S11 §2): the manifest pins the hash the database names, the pieces are checked and joined
 * once into the node's own cache, and later starts reuse the joined file after hashing it again. Nothing is written to the system's temporary
 * folder or to the models folder, which may be read-only. A half-joined file has a name of its own and is never taken for the model.
 */
public final class ModelFolder {

    public static final String MODEL_FILE = "model.onnx";
    public static final String TOKENIZER_FILE = "tokenizer.json";
    public static final String CONFIG_FILE = "config.json";

    /** The files to load, all verified. {@code joined}: false when an earlier join was reused. */
    public record Ready(Path model, Path tokenizer, Path config, String modelSha256, String tokenizerSha256, boolean joined) {
    }

    private ModelFolder() {
    }

    /**
     * @param modelsDir the models folder ({@code suci.models.dir}), one folder per model
     * @param model     the model the database names ({@code embed_model_used()})
     * @param pin       its {@code embed_models.sha256}
     * @param cacheDir  where joined files are kept ({@code <suci.home>/cache/models})
     * @param nodeId    this node, in the name of its half-joined file (two nodes may share a home)
     * @throws ModelPieces.Failure with the reason, when the model cannot be used
     */
    public static Ready prepare(Path modelsDir, String model, String pin, Path cacheDir, String nodeId) {
        Path folder = modelsDir.resolve(model);
        if (!Files.isDirectory(folder)) {
            throw new ModelPieces.Failure("the folder " + folder + " does not exist");
        }
        checkPinned(folder, model);
        ModelPieces.Manifest m = ModelPieces.read(folder);
        ModelPieces.Entry onnx = m.file(MODEL_FILE);
        if (onnx == null) {
            throw new ModelPieces.Failure(ModelPieces.MANIFEST + " does not list " + MODEL_FILE);
        }
        if (!onnx.sha256().equals(pin)) {
            throw new ModelPieces.Failure(ModelPieces.MANIFEST + " pins " + MODEL_FILE + " to a hash that is not the one in embed_models");
        }
        if (m.file(TOKENIZER_FILE) == null || m.file(CONFIG_FILE) == null) {
            throw new ModelPieces.Failure(ModelPieces.MANIFEST + " does not list " + TOKENIZER_FILE + " and " + CONFIG_FILE);
        }
        // every whole file is checked where it is (the tokenizer and the config are read from there, not copied)
        for (ModelPieces.Entry e : m.files().values()) {
            if (!e.cut() && !e.name().equals(MODEL_FILE)) {
                ModelPieces.checkWhole(folder, e);
            }
        }
        Path model0;
        boolean joined = false;
        if (!onnx.cut()) {
            model0 = ModelPieces.checkWhole(folder, onnx);
        } else {
            Path dir = cacheDir.resolve(model).resolve(pin);
            Path target = dir.resolve(MODEL_FILE);
            model0 = reuse(target, pin);
            if (model0 == null) {
                ModelPieces.checkPieces(folder, onnx);
                model0 = join(folder, onnx, dir, target, nodeId);
                joined = true;
            }
        }
        return new Ready(model0, folder.resolve(TOKENIZER_FILE), folder.resolve(CONFIG_FILE), pin, m.file(TOKENIZER_FILE).sha256(), joined);
    }

    /**
     * The pieces.json found beside the pieces must be, byte for byte, the one this server was built with ({@code model-pins/<model>/pieces.json}),
     * so a wrong or altered models folder is refused before a piece is read. A model this server has no pin for is checked against the database's
     * hash only.
     */
    private static void checkPinned(Path folder, String model) {
        try (InputStream pin = ModelFolder.class.getResourceAsStream("/model-pins/" + model + "/" + ModelPieces.MANIFEST)) {
            if (pin == null) {
                return;
            }
            Path found = folder.resolve(ModelPieces.MANIFEST);
            if (!Files.isRegularFile(found)) {
                throw new ModelPieces.Failure("there is no " + ModelPieces.MANIFEST + " in " + folder);
            }
            if (!Arrays.equals(pin.readAllBytes(), Files.readAllBytes(found))) {
                throw new ModelPieces.Failure(ModelPieces.MANIFEST + " in " + folder + " is not the one this server was built with");
            }
        } catch (IOException e) {
            throw new ModelPieces.Failure(ModelPieces.MANIFEST + " in " + folder + " cannot be read", e);
        }
    }

    /** The joined file of an earlier start, when it still has the pinned hash; a file that does not is deleted. */
    static Path reuse(Path target, String pin) {
        if (!Files.isRegularFile(target)) {
            return null;
        }
        try {
            if (ModelPieces.sha256(target).equals(pin)) {
                return target;
            }
            Files.delete(target);
            return null;
        } catch (IOException e) {
            throw new ModelPieces.Failure("the joined " + MODEL_FILE + " in " + target.getParent() + " cannot be read or replaced", e);
        }
    }

    private static Path join(Path folder, ModelPieces.Entry onnx, Path dir, Path target, String nodeId) {
        Path part = dir.resolve(MODEL_FILE + ".joining-" + safe(nodeId));
        try {
            createPrivate(dir);
            long free = Files.getFileStore(dir).getUsableSpace();
            Files.deleteIfExists(part);                         // what a killed start of this node left
            if (free < onnx.size() + (1 << 20)) {
                throw new ModelPieces.Failure("there is not enough free space in " + dir + " (" + onnx.size() + " bytes are needed)");
            }
            String sha;
            try (OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                sha = ModelPieces.join(folder, onnx, out);
            }
            if (!sha.equals(onnx.sha256())) {
                Files.deleteIfExists(part);
                throw new ModelPieces.Failure("the joined " + MODEL_FILE + " does not have the hash in " + ModelPieces.MANIFEST);
            }
            ModelPieces.force(part);
            readOnly(part);
            // another node sharing this home may have finished first: its file is used, never replaced while it may be open
            if (Files.isRegularFile(target) && reuse(target, onnx.sha256()) != null) {
                Files.deleteIfExists(part);
                return target;
            }
            try {
                Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.deleteIfExists(part);
                throw new ModelPieces.Failure("the joined " + MODEL_FILE + " cannot be moved into place atomically in " + dir, e);
            }
            return target;
        } catch (ModelPieces.Failure e) {
            throw e;
        } catch (FileSystemException e) {
            deleteQuietly(part);
            throw new ModelPieces.Failure("the joined " + MODEL_FILE + " cannot be written in " + dir + " (" + e.getClass().getSimpleName() + ")", e);
        } catch (IOException e) {
            deleteQuietly(part);
            throw new ModelPieces.Failure("the joined " + MODEL_FILE + " cannot be written in " + dir, e);
        }
    }

    /** rwx------ where the file store has POSIX permissions; elsewhere (Windows) the folder keeps the ACL it inherits from the node's home. */
    static void createPrivate(Path dir) throws IOException {
        Files.createDirectories(dir);
        if (Files.getFileStore(dir).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        }
    }

    private static void readOnly(Path file) throws IOException {
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--------"));
        }
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // the next start of this node deletes it
        }
    }

    private static String safe(String nodeId) {
        String s = nodeId == null ? "" : nodeId.replaceAll("[^A-Za-z0-9._-]", "_");
        return s.isEmpty() ? "node" : s.toLowerCase(Locale.ROOT);
    }
}
