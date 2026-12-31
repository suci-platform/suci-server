// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.pilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * The one folder a pilot lives in. Everything the kit writes is under it, so {@code remove} can name what it made and nothing else; the files
 * that hold passwords and secrets are owner-only from the moment they exist, not tightened afterwards.
 */
public final class PilotHome {

    static final ObjectMapper JSON = new ObjectMapper();

    private final Path home;

    public PilotHome(Path home) {
        this.home = home.toAbsolutePath().normalize();
    }

    public Path home() {
        return home;
    }

    public Path pilot() {
        return home.resolve("pilot");
    }

    public Path manifest() {
        return pilot().resolve("manifest.json");
    }

    public Path signIns() {
        return pilot().resolve("sign-ins.txt");
    }

    public Path secrets() {
        return pilot().resolve("secrets.ini");
    }

    public Path settings() {
        return pilot().resolve("settings.ini");
    }

    public Path state() {
        return pilot().resolve("state.json");
    }

    public Path log() {
        return pilot().resolve("server.log");
    }

    // ------------------------------------------------------------------------------------------------------------------------ manifest

    /** The manifest of a home this kit made; refuses any other folder, and a manifest that names another folder (copied or moved). */
    public ObjectNode readManifest() throws IOException {
        if (!Files.isRegularFile(manifest())) {
            throw new IllegalStateException("there is no pilot manifest in " + home + ", so this is not a home the kit made.");
        }
        ObjectNode m = (ObjectNode) JSON.readTree(manifest().toFile());
        if (!home.toString().equals(m.path("home").asText())) {
            throw new IllegalStateException("the manifest names another home than " + home + ", so nothing is touched.");
        }
        return m;
    }

    public void writeManifest(ObjectNode m) throws IOException {
        replace(manifest(), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(m), false);
    }

    // ------------------------------------------------------------------------------------------------------------------------ sign-ins

    /** Person to password, in the order written. */
    public Map<String, String> readSignIns() throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (!Files.isRegularFile(signIns())) {
            return out;
        }
        for (String line : Files.readAllLines(signIns(), StandardCharsets.UTF_8)) {
            int at = line.indexOf(' ');
            if (!line.startsWith("#") && at > 0) {
                out.put(line.substring(0, at), line.substring(at + 1).strip());
            }
        }
        return out;
    }

    /** Adds a person once; a person already listed keeps their line (the server's password for them is what was written). */
    public void addSignIn(String who, String password) throws IOException {
        Map<String, String> all = readSignIns();
        if (all.containsKey(who)) {
            return;
        }
        all.put(who, password);
        StringBuilder b = new StringBuilder("# Sūci pilot sign-ins (demo data). One line a person: name, then password. Keep this file to yourself.\n");
        all.forEach((k, v) -> b.append(k).append(' ').append(v).append('\n'));
        replace(signIns(), b.toString(), true);
    }

    // ------------------------------------------------------------------------------------------------------------------------ secrets

    public Properties readSecrets() throws IOException {
        Properties p = new Properties();
        for (String line : Files.readAllLines(secrets(), StandardCharsets.UTF_8)) {
            int at = line.indexOf('=');
            if (!line.startsWith("#") && at > 0) {
                p.setProperty(line.substring(0, at).strip(), line.substring(at + 1).strip());
            }
        }
        return p;
    }

    // ------------------------------------------------------------------------------------------------------------------------ files

    /** Written beside and moved over, so a killed kit never leaves half a file; {@code ownerOnly} is applied before the first byte. */
    static void replace(Path file, String text, boolean ownerOnly) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".new");
        Files.deleteIfExists(tmp);
        Files.createFile(tmp);
        if (ownerOnly) {
            permissions(tmp, "rw-------");
        }
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** The owner's part of {@code posix} as POSIX modes, or as an owner-only ACL where POSIX is not supported (Windows). */
    static void permissions(Path file, String posix) throws IOException {
        FileStore store = Files.getFileStore(file);
        if (store.supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(posix));
        } else if (store.supportsFileAttributeView("acl")) {
            AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class);
            if (view == null) {
                return;
            }
            UserPrincipal me = currentUser(file, view);
            view.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(me)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
        }
    }

    /** The account this process runs as, not {@code user.name}; the file's owner when it cannot be looked up (S18 review, non-blocking 1). */
    static UserPrincipal currentUser(Path file, AclFileAttributeView view) throws IOException {
        java.util.Optional<String> user = ProcessHandle.current().info().user();
        if (user.isPresent()) {
            try {
                return file.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(user.get());
            } catch (IOException | UnsupportedOperationException e) {
                // the file's owner below
            }
        }
        return view.getOwner();
    }

    /** Deletes a file or folder; lake files are read-only, so each is made writable first. Links are removed, never followed. */
    static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                dir.toFile().setWritable(true);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                if (!a.isSymbolicLink()) {
                    f.toFile().setWritable(true);
                }
                Files.delete(f);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException e) throws IOException {
                if (e != null) {
                    throw e;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
