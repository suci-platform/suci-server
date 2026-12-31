// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import com.ash.suci.embed.ModelPieces;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * llama.cpp's {@code llama-server} as {@code suci-models} ships it (S13): {@code runtime/<runtime>/<platform>/} holds {@code llama-runtime.zip},
 * {@code runtime.json} (every file inside the zip with its size and SHA-256) and the licences, all listed in a {@code pieces.json} that suci-server
 * pins. At first use the zip is checked and unpacked into {@code <suci.home>/cache/runtime/<zip sha256>/} (rwx------), every file is checked,
 * and later starts check every file again before reusing it. Never the system's temporary folder. {@code suci.llm.bundled.runtime-dir} names a
 * folder an operator unpacked instead (a {@code noexec} cache, an allow-listed program folder); its files are checked the same way.
 */
final class RuntimePackage {

    static final String ZIP = "llama-runtime.zip", DESCRIPTION = "runtime.json";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** @param zipSha256 the package's hash (null when an operator's folder is used) */
    record Ready(Path dir, Path executable, String version, String commit, String platform, String zipSha256, boolean portable) {
    }

    private RuntimePackage() {
    }

    /** {@code linux-x64}, {@code linux-aarch64} or {@code win-x64}; null on a system no runtime is built for. */
    static String platform(String osName, String osArch) {
        String os = osName.toLowerCase(Locale.ROOT), arch = osArch.toLowerCase(Locale.ROOT);
        boolean x64 = arch.equals("amd64") || arch.equals("x86_64"), arm = arch.equals("aarch64") || arch.equals("arm64");
        if (os.startsWith("linux")) {
            return x64 ? "linux-x64" : arm ? "linux-aarch64" : null;
        }
        if (os.startsWith("windows")) {
            return x64 ? "win-x64" : null;
        }
        return null;
    }

    static String platform() {
        return platform(System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
    }

    static Ready prepare(BundledSettings s, String platform, String nodeId) {
        if (platform == null) {
            throw new ModelPieces.Failure("no runtime is built for " + System.getProperty("os.name") + " on " + System.getProperty("os.arch"));
        }
        Path folder = s.modelsDir().resolve("runtime").resolve(s.runtime()).resolve(platform);
        if (s.runtimeDir() != null) {
            // an operator's unpacked folder still answers to the pinned description when the package folder is there to read it from
            JsonNode d = Files.isDirectory(folder) ? description(folder, s.runtime(), platform) : description(s.runtimeDir());
            checkFiles(s.runtimeDir(), d);
            return ready(s.runtimeDir(), d, platform, null);
        }
        JsonNode d = description(folder, s.runtime(), platform);
        try {
            PinnedFolder.createPrivate(s.cacheRuntime());          // S13 review item 16: owner-only, whatever an earlier build left
        } catch (IOException e) {
            throw new ModelPieces.Failure("the runtime cache " + s.cacheRuntime() + " cannot be made private to the server's user", e);
        }
        ModelPieces.Manifest m = PinnedFolder.read(folder, PinnedFolder.pin("runtime/" + s.runtime() + "/" + platform));
        ModelPieces.Entry zip = m.file(ZIP);
        if (zip == null || zip.cut()) {
            throw new ModelPieces.Failure(ModelPieces.MANIFEST + " in " + folder + " does not list " + ZIP + " whole");
        }
        Path dir = s.cacheRuntime().resolve(zip.sha256());
        if (Files.isDirectory(dir)) {
            nothingElse(dir, d);                                // something added to the runtime is refused, never cleaned up quietly
            try {
                checkFiles(dir, d);
                return ready(dir, d, platform, zip.sha256());
            } catch (ModelPieces.Failure stale) {
                delete(dir);                                    // altered or half there: unpacked again from the checked zip
            }
        }
        ModelPieces.checkWhole(folder, zip);
        unpack(folder.resolve(ZIP), d, dir, nodeId);
        checkFiles(dir, d);
        return ready(dir, d, platform, zip.sha256());
    }

    /** runtime.json of the package folder, checked against its pinned manifest. */
    private static JsonNode description(Path folder, String runtime, String platform) {
        ModelPieces.Manifest m = PinnedFolder.read(folder, PinnedFolder.pin("runtime/" + runtime + "/" + platform));
        ModelPieces.Entry e = m.file(DESCRIPTION);
        if (e == null) {
            throw new ModelPieces.Failure(ModelPieces.MANIFEST + " in " + folder + " does not list " + DESCRIPTION);
        }
        return description(ModelPieces.checkWhole(folder, e).getParent());
    }

    private static JsonNode description(Path dir) {
        Path f = dir.resolve(DESCRIPTION);
        try {
            JsonNode d = JSON.readTree(Files.readAllBytes(f));
            String exe = d.path("executable").asText("");
            if (!d.path("files").isObject() || d.path("files").isEmpty() || !d.path("files").has(exe)) {
                throw new ModelPieces.Failure(DESCRIPTION + " in " + dir + " does not list its executable and files");
            }
            for (var it = d.path("files").properties().iterator(); it.hasNext();) {
                var p = it.next();
                if (!p.getKey().matches("[A-Za-z0-9][A-Za-z0-9._+-]*") || !p.getValue().path("sha256").asText("").matches("[0-9a-f]{64}")
                        || !p.getValue().path("size").canConvertToLong()) {
                    throw new ModelPieces.Failure(DESCRIPTION + " in " + dir + " is not well formed");
                }
            }
            return d;
        } catch (IOException e) {
            throw new ModelPieces.Failure("there is no readable " + DESCRIPTION + " in " + dir, e);
        }
    }

    /**
     * Every file runtime.json lists, with its size and hash; and nothing else (S13 review item 16): a folder holding a file the description does
     * not list (a planted library the loader would pick up, say) is refused, whoever unpacked it.
     */
    private static void checkFiles(Path dir, JsonNode d) {
        nothingElse(dir, d);
        listed(dir, d);
    }

    private static void nothingElse(Path dir, JsonNode d) {
        try (Stream<Path> in = Files.list(dir)) {
            for (Path f : in.sorted().toList()) {
                String name = f.getFileName().toString();
                if (!d.path("files").has(name) && !name.equals(DESCRIPTION)) {   // an operator's folder may keep its own runtime.json
                    throw new ModelPieces.Failure("the runtime folder " + dir + " holds " + name + ", which " + DESCRIPTION + " does not list; remove it");
                }
            }
        } catch (IOException e) {
            throw new ModelPieces.Failure("the runtime folder " + dir + " cannot be listed", e);
        }
    }

    private static void listed(Path dir, JsonNode d) {
        for (var it = d.path("files").properties().iterator(); it.hasNext();) {
            var p = it.next();
            Path f = dir.resolve(p.getKey());
            try {
                if (!Files.isRegularFile(f)) {
                    throw new ModelPieces.Failure("the runtime's file " + p.getKey() + " is missing from " + dir);
                }
                if (Files.size(f) != p.getValue().path("size").asLong() || !ModelPieces.sha256(f).equals(p.getValue().path("sha256").asText())) {
                    throw new ModelPieces.Failure("the runtime's file " + p.getKey() + " in " + dir + " does not have the size and hash in " + DESCRIPTION);
                }
            } catch (IOException e) {
                throw new ModelPieces.Failure("the runtime's file " + p.getKey() + " in " + dir + " cannot be read", e);
            }
        }
    }

    /** Only the files runtime.json lists are written, flat, by name; anything else in the zip is ignored, and no path leaves the folder. */
    private static void unpack(Path zip, JsonNode d, Path dir, String nodeId) {
        Path part = dir.resolveSibling(dir.getFileName() + ".unpacking-" + PinnedFolder.safe(nodeId));
        try {
            delete(part);
            PinnedFolder.createPrivate(part);
            Map<String, Boolean> wanted = new TreeMap<>();
            d.path("files").properties().forEach(p -> wanted.put(p.getKey(), false));
            try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
                for (ZipEntry e; (e = in.getNextEntry()) != null;) {
                    String name = e.getName();
                    if (e.isDirectory() || !wanted.containsKey(name) || wanted.get(name)) {
                        continue;
                    }
                    try (OutputStream out = Files.newOutputStream(part.resolve(name), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        in.transferTo(out);
                    }
                    wanted.put(name, true);
                }
            }
            for (var w : wanted.entrySet()) {
                if (!w.getValue()) {
                    throw new ModelPieces.Failure(ZIP + " does not hold " + w.getKey());
                }
            }
            checkFiles(part, d);
            PinnedFolder.permissions(part.resolve(d.path("executable").asText()), "r-x------");
            try {
                Files.move(part, dir, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                throw new ModelPieces.Failure("the runtime cannot be moved into place atomically in " + dir.getParent(), e);
            } catch (java.nio.file.FileAlreadyExistsException | java.nio.file.DirectoryNotEmptyException e) {
                delete(part);                                   // another node sharing this home finished first; its folder is checked by the caller
            }
        } catch (IOException e) {
            delete(part);
            throw new ModelPieces.Failure("the runtime cannot be unpacked into " + dir.getParent() + " (" + e.getClass().getSimpleName() + ")", e);
        } catch (RuntimeException e) {
            delete(part);
            throw e;
        }
    }

    private static Ready ready(Path dir, JsonNode d, String platform, String zipSha) {
        Path exe = dir.resolve(d.path("executable").asText());
        if (!platform.startsWith("win") && !Files.isExecutable(exe)) {
            try {
                PinnedFolder.permissions(exe, "r-x------");
            } catch (IOException e) {
                throw new ModelPieces.Failure("the runtime's " + exe.getFileName() + " cannot be made executable", e);
            }
        }
        return new Ready(dir, exe, d.path("version").asText(""), d.path("commit").asText(""), platform, zipSha, d.path("portable").asBoolean(true));
    }

    static void delete(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                PinnedFolder.permissions(p, Files.isDirectory(p) ? "rwx------" : "rw-------");
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            throw new ModelPieces.Failure("the old runtime folder " + dir + " cannot be removed", e);
        }
    }
}
