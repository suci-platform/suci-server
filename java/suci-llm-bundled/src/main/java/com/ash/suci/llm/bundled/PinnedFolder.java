// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import com.ash.suci.embed.ModelPieces;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;

/**
 * A folder of {@code suci-models} read against the {@code pieces.json} this server was built with: the copy beside the files must be the pinned
 * one byte for byte, so a wrong or altered folder is refused before a single file is read. The pins are {@code models/<model>/pieces.json} and
 * {@code models/runtime/<runtime>/<platform>/pieces.json} of suci-server, in the jar under {@code model-pins/}.
 */
final class PinnedFolder {

    private PinnedFolder() {
    }

    /** The pinned manifest's bytes, or null when this server has no pin for that folder (an operator's own model). */
    static byte[] pin(String relative) {
        try (InputStream in = PinnedFolder.class.getResourceAsStream("/model-pins/" + relative + "/" + ModelPieces.MANIFEST)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            throw new ModelPieces.Failure("the pinned " + ModelPieces.MANIFEST + " of " + relative + " cannot be read", e);
        }
    }

    /** Reads the folder's manifest after checking it against the pin, when there is one. */
    static ModelPieces.Manifest read(Path folder, byte[] pin) {
        if (!Files.isDirectory(folder)) {
            throw new ModelPieces.Failure("the folder " + folder + " does not exist");
        }
        if (pin != null) {
            Path found = folder.resolve(ModelPieces.MANIFEST);
            try {
                if (!Files.isRegularFile(found)) {
                    throw new ModelPieces.Failure("there is no " + ModelPieces.MANIFEST + " in " + folder);
                }
                if (!Arrays.equals(pin, Files.readAllBytes(found))) {
                    throw new ModelPieces.Failure(ModelPieces.MANIFEST + " in " + folder + " is not the one this server was built with");
                }
            } catch (IOException e) {
                throw new ModelPieces.Failure(ModelPieces.MANIFEST + " in " + folder + " cannot be read", e);
            }
        }
        return ModelPieces.read(folder);
    }

    /** rwx------ where the file store has POSIX permissions; elsewhere (Windows) the folder keeps the ACL it inherits from the node's home. */
    static void createPrivate(Path dir) throws IOException {
        Files.createDirectories(dir);
        if (Files.getFileStore(dir).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        }
    }

    static void permissions(Path file, String posix) throws IOException {
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(posix));
        }
    }

    static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // the next start of this node deletes it
        }
    }

    static String safe(String nodeId) {
        String s = nodeId == null ? "" : nodeId.replaceAll("[^A-Za-z0-9._-]", "_");
        return s.isEmpty() ? "node" : s;
    }
}
