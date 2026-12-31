// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import com.ash.suci.embed.ModelPieces;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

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

    /**
     * rwx------ (S13 review item 16): POSIX modes where the file store has them; elsewhere (Windows) an ACL that names only this process's user,
     * inherited by what is made inside, so no other user of the machine reads the key, the pid, the log or the runtime.
     */
    static void createPrivate(Path dir) throws IOException {
        Files.createDirectories(dir);
        permissions(dir, "rwx------");
    }

    /** The owner's part of {@code posix} as POSIX modes, or as an owner-only ACL where POSIX is not supported. */
    static void permissions(Path file, String posix) throws IOException {
        java.nio.file.FileStore store = Files.getFileStore(file);
        if (store.supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(posix));
        } else if (store.supportsFileAttributeView("acl")) {
            ownerOnlyAcl(file, posix);
        }
    }

    private static void ownerOnlyAcl(Path file, String posix) throws IOException {
        AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class);
        if (view == null) {
            return;
        }
        UserPrincipal me;
        try {
            me = file.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name"));
        } catch (IOException | UnsupportedOperationException e) {
            me = view.getOwner();
        }
        Set<AclEntryPermission> perms = EnumSet.of(AclEntryPermission.READ_DATA, AclEntryPermission.READ_ATTRIBUTES, AclEntryPermission.READ_NAMED_ATTRS,
                AclEntryPermission.READ_ACL, AclEntryPermission.SYNCHRONIZE);
        if (posix.length() > 2 && posix.charAt(2) == 'x') {
            perms.add(AclEntryPermission.EXECUTE);
        }
        if (posix.length() > 1 && posix.charAt(1) == 'w') {
            perms = EnumSet.allOf(AclEntryPermission.class);
        }
        AclEntry.Builder b = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(me).setPermissions(perms);
        if (Files.isDirectory(file)) {
            b.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
        }
        view.setAcl(List.of(b.build()));
    }

    /** Whether only the owner may touch the file, where the store can say (POSIX); true where it cannot. */
    static boolean ownerOnly(Path file) throws IOException {
        if (!Files.getFileStore(file).supportsFileAttributeView("posix")) {
            return true;
        }
        return Files.getPosixFilePermissions(file).stream().allMatch(p -> p.name().startsWith("OWNER_"));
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
