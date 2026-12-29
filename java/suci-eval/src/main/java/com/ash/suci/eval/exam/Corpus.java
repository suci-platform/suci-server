// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import com.ash.suci.llm.Hashes;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The exam corpus as {@code exam-corpus.lock} pins it: every file's SHA-256 and its path under {@code corpus/}. A file whose bytes differ
 * from the lock is refused before any exam reads it, so a report always names the corpus it ran on ({@link #sha256()}, the lock's own hash).
 *
 * <p>A corpus file's path is {@code <wing>/<stack>/<volume>/@<edition>.md}; the exam Library holds it as the Volume
 * {@code cn=<volume>,ou=<stack>,ou=<wing>,<root>}, Editions in their order.
 */
public final class Corpus {

    /** Where the exams and the corpus are read from: the classpath ({@code /exams/...}) or a folder. */
    @FunctionalInterface
    public interface Source {
        byte[] read(String path) throws IOException;

        static Source classpath() {
            return path -> {
                try (InputStream in = Corpus.class.getResourceAsStream("/exams/" + path)) {
                    if (in == null) {
                        throw new IOException("there is no " + path + " among the packaged exams");
                    }
                    return in.readAllBytes();
                }
            };
        }

        static Source folder(Path dir) {
            return path -> {
                Path p = dir.resolve(path).normalize();
                if (!p.startsWith(dir.normalize())) {
                    throw new IOException("the path " + path + " leaves the exams folder");
                }
                return Files.readAllBytes(p);
            };
        }
    }

    private static final Pattern LINE = Pattern.compile("^([0-9a-f]{64})  ([A-Za-z0-9._@/-]+)$");
    private static final Pattern FILE = Pattern.compile("^([a-z0-9-]+)/([a-z0-9-]+)/([a-z0-9-]+)/@([0-9]+)\\.md$");

    private final String sha256;
    private final Map<String, String> files;        // path -> sha256, in the lock's order
    private final Source source;

    private Corpus(String sha256, Map<String, String> files, Source source) {
        this.sha256 = sha256;
        this.files = Collections.unmodifiableMap(files);
        this.source = source;
    }

    /** Reads the lock {@code name} from {@code source}; nothing is read from the corpus yet. */
    public static Corpus open(Source source, String name) {
        byte[] lock;
        try {
            lock = source.read(name);
        } catch (IOException e) {
            throw new IllegalArgumentException("The corpus lock " + name + " cannot be read.", e);
        }
        Map<String, String> files = new LinkedHashMap<>();
        for (String line : new String(lock, StandardCharsets.UTF_8).split("\n")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            Matcher m = LINE.matcher(line.strip());
            if (!m.matches() || !FILE.matcher(m.group(2)).matches()) {
                throw new IllegalArgumentException("The corpus lock " + name + " has a line that is not a SHA-256 and a corpus path.");
            }
            if (files.put(m.group(2), m.group(1)) != null) {
                throw new IllegalArgumentException("The corpus lock " + name + " names " + m.group(2) + " twice.");
            }
        }
        return new Corpus(Hashes.sha256(lock), files, source);
    }

    public String sha256() {
        return sha256;
    }

    public Map<String, String> files() {
        return files;
    }

    public boolean has(String path) {
        return files.containsKey(path);
    }

    /** The file's bytes, refused unless they have the SHA-256 the lock gives. */
    public byte[] bytes(String path) {
        String want = files.get(path);
        if (want == null) {
            throw new IllegalArgumentException("The corpus has no file " + path + ".");
        }
        byte[] b;
        try {
            b = source.read("corpus/" + path);
        } catch (IOException e) {
            throw new UncheckedIOException("The corpus file " + path + " cannot be read.", e);
        }
        if (!Hashes.sha256(b).equals(want)) {
            throw new IllegalStateException("The corpus file " + path + " does not have the SHA-256 the lock gives.");
        }
        return b;
    }

    public String text(String path) {
        return new String(bytes(path), StandardCharsets.UTF_8);
    }

    /** Checks every file against the lock. */
    public void verify() {
        files.keySet().forEach(this::bytes);
    }

    /** A corpus file's place in the exam Library. */
    public record Place(String wing, String stack, String volume, int edition) {
        /** {@code <wing>/<stack>/<volume>}: how exam items name a document. */
        public String document() {
            return wing + "/" + stack + "/" + volume;
        }

        public String callNumber(String root) {
            return "cn=" + volume + ",ou=" + stack + ",ou=" + wing + "," + root;
        }
    }

    public static Place place(String path) {
        Matcher m = FILE.matcher(path);
        if (!m.matches()) {
            throw new IllegalArgumentException("The corpus path " + path + " is not <wing>/<stack>/<volume>/@<edition>.md.");
        }
        return new Place(m.group(1), m.group(2), m.group(3), Integer.parseInt(m.group(4)));
    }

    /** The documents ({@code <wing>/<stack>/<volume>}) with their files in Edition order, for the paths given. */
    public static Map<String, List<String>> documents(Iterable<String> paths) {
        Map<String, TreeMap<Integer, String>> by = new TreeMap<>();
        for (String p : paths) {
            Place pl = place(p);
            by.computeIfAbsent(pl.document(), k -> new TreeMap<>()).put(pl.edition(), p);
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        by.forEach((d, e) -> out.put(d, List.copyOf(e.values())));
        return out;
    }

    /** The document a call number in the exam Library names, or null when it is not one. */
    public static String document(String callNumber, String root) {
        String suffix = "," + root;
        if (callNumber == null || !callNumber.endsWith(suffix)) {
            return null;
        }
        String[] rdn = callNumber.substring(0, callNumber.length() - suffix.length()).split(",");
        if (rdn.length != 3 || !rdn[0].startsWith("cn=") || !rdn[1].startsWith("ou=") || !rdn[2].startsWith("ou=")) {
            return null;
        }
        return rdn[2].substring(3) + "/" + rdn[1].substring(3) + "/" + rdn[0].substring(3);
    }
}
