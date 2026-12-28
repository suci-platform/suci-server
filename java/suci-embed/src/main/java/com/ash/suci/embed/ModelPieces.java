// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A model folder as it is checked in (S11 §1): every file whole, except those over {@link #PIECE_BYTES}, which are cut into
 * {@code <file>.part-NN} pieces, and a manifest, {@code pieces.json}, that gives each file's size and SHA-256 and each piece's. The tool that
 * cuts ({@link #main}) and the server that joins read the manifest with this one class, so they cannot drift. Paths are {@link Path}s
 * throughout and files are read and written as bytes, so the same folder works on Linux and Windows.
 */
public final class ModelPieces {

    /** At most this many bytes in a checked-in file: under GitHub's 50 MiB warning. */
    public static final long PIECE_BYTES = 49_000_000L;
    public static final String MANIFEST = "pieces.json";
    private static final int BUFFER = 1 << 20;
    private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    /** A piece of a cut file, in join order. */
    public record Piece(String name, long size, String sha256) {
    }

    /** A file of the model: whole when {@code pieces} is empty. */
    public record Entry(String name, long size, String sha256, List<Piece> pieces) {
        public boolean cut() {
            return !pieces.isEmpty();
        }
    }

    public record Manifest(String model, String revision, String source, String licence, long pieceBytes, Map<String, Entry> files) {
        public Entry file(String name) {
            return files.get(name);
        }
    }

    /** Why a model folder cannot be used, in one sentence's worth of words (no full stop): what the operator sees. */
    public static final class Failure extends RuntimeException {
        public Failure(String reason) {
            super(reason);
        }

        public Failure(String reason, Throwable cause) {
            super(reason, cause);
        }
    }

    private ModelPieces() {
    }

    // ------------------------------------------------------------------------------------------------------------------------------ manifest

    public static Manifest read(Path folder) {
        Path file = folder.resolve(MANIFEST);
        JsonNode root;
        try {
            root = JSON.readTree(Files.readAllBytes(file));
        } catch (NoSuchFileException e) {
            throw new Failure("there is no " + MANIFEST + " in " + folder);
        } catch (IOException e) {
            throw new Failure(MANIFEST + " in " + folder + " cannot be read", e);
        }
        try {
            if (root.path("manifestVersion").asInt() != 1) {
                throw new Failure(MANIFEST + " is not of manifest version 1");
            }
            Map<String, Entry> files = new TreeMap<>();
            for (var it = root.path("files").properties().iterator(); it.hasNext();) {
                var f = it.next();
                JsonNode e = f.getValue();
                List<Piece> pieces = new ArrayList<>();
                for (JsonNode p : e.path("pieces")) {
                    pieces.add(new Piece(name(p.path("name").asText()), size(p.path("size")), hex(p.path("sha256").asText())));
                }
                Entry entry = new Entry(name(f.getKey()), size(e.path("size")), hex(e.path("sha256").asText()), List.copyOf(pieces));
                if (entry.cut() && entry.pieces().stream().mapToLong(Piece::size).sum() != entry.size()) {
                    throw new Failure("the pieces of " + entry.name() + " in " + MANIFEST + " do not add up to its size");
                }
                files.put(entry.name(), entry);
            }
            if (files.isEmpty()) {
                throw new Failure(MANIFEST + " lists no files");
            }
            return new Manifest(root.path("model").asText(), root.path("revision").asText(), root.path("source").asText(), root.path("licence").asText(),
                    root.path("pieceBytes").asLong(PIECE_BYTES), Map.copyOf(files));
        } catch (IllegalArgumentException e) {
            throw new Failure(MANIFEST + " in " + folder + " is not well formed: " + e.getMessage());
        }
    }

    private static String name(String s) {
        if (!NAME.matcher(s).matches()) {
            throw new IllegalArgumentException("a file name may only have letters, digits, dots, dashes and underscores");
        }
        return s;
    }

    private static long size(JsonNode n) {
        if (!n.canConvertToLong() || n.asLong() < 0) {
            throw new IllegalArgumentException("a size is not a whole number");
        }
        return n.asLong();
    }

    private static String hex(String s) {
        if (!HEX64.matcher(s).matches()) {
            throw new IllegalArgumentException("a SHA-256 is not 64 lower-case hex digits");
        }
        return s;
    }

    static void write(Path folder, Manifest m) throws IOException {
        ObjectNode root = JSON.createObjectNode();
        root.put("manifestVersion", 1);
        root.put("model", m.model());
        root.put("revision", m.revision());
        root.put("source", m.source());
        root.put("licence", m.licence());
        root.put("pieceBytes", m.pieceBytes());
        ObjectNode files = root.putObject("files");
        for (Entry e : new TreeMap<>(m.files()).values()) {
            ObjectNode f = files.putObject(e.name());
            f.put("size", e.size());
            f.put("sha256", e.sha256());
            if (e.cut()) {
                ArrayNode ps = f.putArray("pieces");
                for (Piece p : e.pieces()) {
                    ps.addObject().put("name", p.name()).put("size", p.size()).put("sha256", p.sha256());
                }
            }
        }
        // LF line ends on every system, so the bytes (and the hash a reviewer may take) are the same everywhere
        String text = JSON.writeValueAsString(root).replace("\r\n", "\n") + "\n";
        Files.write(folder.resolve(MANIFEST), text.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------------------------------------------------------------------ checks

    /** The SHA-256 of a file, read in streaming. */
    public static String sha256(Path file) throws IOException {
        MessageDigest md = digest();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[BUFFER];
            for (int n; (n = in.read(buf)) > 0;) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("this Java has no SHA-256", e);
        }
    }

    /** Checks a whole file of the folder against its entry. */
    public static Path checkWhole(Path folder, Entry e) {
        Path f = folder.resolve(e.name());
        try {
            if (!Files.isRegularFile(f)) {
                throw new Failure("file " + e.name() + " is missing");
            }
            if (Files.size(f) != e.size()) {
                throw new Failure("file " + e.name() + " does not have the size in " + MANIFEST);
            }
            if (!sha256(f).equals(e.sha256())) {
                throw new Failure("file " + e.name() + " does not have the hash in " + MANIFEST);
            }
            return f;
        } catch (IOException x) {
            throw new Failure("file " + e.name() + " cannot be read", x);
        }
    }

    /** Checks every piece of a cut file, its size and then its hash, before anything is joined. */
    public static void checkPieces(Path folder, Entry e) {
        for (Piece p : e.pieces()) {
            Path f = folder.resolve(p.name());
            try {
                if (!Files.isRegularFile(f)) {
                    throw new Failure("piece " + p.name() + " is missing");
                }
                if (Files.size(f) != p.size()) {
                    throw new Failure("piece " + p.name() + " does not have the size in " + MANIFEST);
                }
                if (!sha256(f).equals(p.sha256())) {
                    throw new Failure("piece " + p.name() + " does not have the hash in " + MANIFEST);
                }
            } catch (IOException x) {
                throw new Failure("piece " + p.name() + " cannot be read", x);
            }
        }
    }

    /**
     * Streams the pieces, in order, into {@code out}, hashing what is written; returns the hash. Neither the pieces nor the file are held in
     * memory: a buffer of 1 MiB is.
     */
    public static String join(Path folder, Entry e, OutputStream out) throws IOException {
        MessageDigest md = digest();
        byte[] buf = new byte[BUFFER];
        for (Piece p : e.pieces()) {
            try (InputStream in = Files.newInputStream(folder.resolve(p.name()))) {
                for (int n; (n = in.read(buf)) > 0;) {
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    // ------------------------------------------------------------------------------------------------------------------------------ cut

    /** What {@link #cut} is told about the model, for the manifest. */
    public record Source(String model, String revision, String source, String licence) {
    }

    /**
     * Writes {@code to} from the whole files in {@code from}: each file over {@code pieceBytes} cut into pieces, the others copied, then
     * {@code pieces.json}; files already in {@code to} (a card, a licence) are listed whole. Refuses unless {@code cutFile}'s hash is
     * {@code sha256}, and joins the pieces again (hash only) before it returns.
     */
    public static Manifest cut(Path from, Path to, String cutFile, String sha256, Source about, long pieceBytes) throws IOException {
        if (pieceBytes < 1 || pieceBytes > PIECE_BYTES) {
            throw new Failure("a piece may hold from 1 to " + PIECE_BYTES + " bytes");
        }
        Path whole = from.resolve(cutFile);
        if (!Files.isRegularFile(whole) || !sha256(whole).equals(hex(sha256))) {
            throw new Failure(cutFile + " in " + from + " does not have the hash given with --sha256");
        }
        Files.createDirectories(to);
        List<Path> sources;
        try (Stream<Path> s = Files.list(from)) {
            sources = s.filter(Files::isRegularFile).sorted().toList();
        }
        for (Path src : sources) {
            String name = name(src.getFileName().toString());
            long size = Files.size(src);
            if (size <= pieceBytes) {
                Files.copy(src, to.resolve(name), StandardCopyOption.REPLACE_EXISTING);
                continue;
            }
            int count = (int) ((size + pieceBytes - 1) / pieceBytes);
            if (count > 99) {
                throw new Failure(name + " would need more than 99 pieces");
            }
            try (InputStream in = Files.newInputStream(src)) {
                byte[] buf = new byte[BUFFER];
                for (int i = 1; i <= count; i++) {
                    long left = Math.min(pieceBytes, size - (i - 1) * pieceBytes);
                    try (OutputStream out = Files.newOutputStream(to.resolve(pieceName(name, i)))) {
                        while (left > 0) {
                            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                            if (n < 0) {
                                throw new IOException(name + " ended early");
                            }
                            out.write(buf, 0, n);
                            left -= n;
                        }
                    }
                }
            }
        }
        Map<String, Entry> files = new LinkedHashMap<>();
        List<Path> written;
        try (Stream<Path> s = Files.list(to)) {
            written = s.filter(Files::isRegularFile).sorted().toList();
        }
        Map<String, List<Piece>> pieces = new TreeMap<>();
        for (Path p : written) {
            String name = p.getFileName().toString();
            if (name.equals(MANIFEST)) {
                continue;
            }
            int at = name.lastIndexOf(".part-");
            if (at > 0) {
                pieces.computeIfAbsent(name.substring(0, at), k -> new ArrayList<>()).add(new Piece(name, Files.size(p), sha256(p)));
            } else {
                files.put(name, new Entry(name(name), Files.size(p), sha256(p), List.of()));
            }
        }
        for (var e : pieces.entrySet()) {
            Path src = from.resolve(e.getKey());
            if (!Files.isRegularFile(src)) {
                throw new Failure("pieces of " + e.getKey() + " are in " + to + " but the whole file is not in " + from);
            }
            List<Piece> ps = e.getValue().stream().sorted(java.util.Comparator.comparing(Piece::name)).toList();
            files.put(e.getKey(), new Entry(e.getKey(), Files.size(src), sha256(src), ps));
        }
        Manifest m = new Manifest(about.model(), about.revision(), about.source(), about.licence(), pieceBytes, files);
        for (Entry e : files.values()) {
            if (e.cut()) {
                checkPieces(to, e);
                try (OutputStream sink = OutputStream.nullOutputStream()) {
                    if (!join(to, e, sink).equals(e.sha256())) {
                        throw new Failure("the pieces of " + e.name() + " do not join to the whole file");
                    }
                }
            }
        }
        write(to, m);
        if (!read(to).equals(m)) {
            throw new Failure(MANIFEST + " does not read back as written");
        }
        return m;
    }

    public static String pieceName(String file, int i) {
        return file + ".part-" + (i < 10 ? "0" : "") + i;
    }

    /** Durable bytes: forced to the disk before the file is moved into place. */
    static void force(Path file) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.force(true);
        }
    }

    /**
     * {@code suci-model-cut <folder with the whole files> <models/<model>> --sha256 <hex> [--file model.onnx] [--model name] [--revision r]
     * [--source url] [--licence id] [--piece-bytes n]}; or {@code --verify <models/<model>>}, which checks every piece and joins in memory-free
     * streaming. Exits 0 when done, 1 with one sentence when not.
     */
    public static void main(String[] args) {
        try {
            System.out.println(run(args));
        } catch (Failure | IOException | IllegalArgumentException e) {
            System.err.println("suci-model-cut: " + e.getMessage() + ".");
            System.exit(1);
        }
    }

    static String run(String[] args) throws IOException {
        Map<String, String> opt = new TreeMap<>();
        List<String> pos = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--")) {
                if (args[i].equals("--verify")) {
                    opt.put("verify", "true");
                } else if (i + 1 < args.length) {
                    opt.put(args[i].substring(2), args[++i]);
                } else {
                    throw new IllegalArgumentException(args[i] + " needs a value");
                }
            } else {
                pos.add(args[i]);
            }
        }
        if (opt.containsKey("verify")) {
            if (pos.size() != 1) {
                throw new IllegalArgumentException("usage: suci-model-cut --verify <models/<model>>");
            }
            Path folder = Path.of(pos.getFirst());
            Manifest m = read(folder);
            for (Entry e : m.files().values()) {
                if (e.cut()) {
                    checkPieces(folder, e);
                    try (OutputStream sink = OutputStream.nullOutputStream()) {
                        if (!join(folder, e, sink).equals(e.sha256())) {
                            throw new Failure("the pieces of " + e.name() + " do not join to the hash in " + MANIFEST);
                        }
                    }
                } else {
                    checkWhole(folder, e);
                }
            }
            return "suci-model-cut: " + folder + " is whole: " + m.files().size() + " files, every size and hash as in " + MANIFEST;
        }
        if (pos.size() != 2 || !opt.containsKey("sha256")) {
            throw new IllegalArgumentException("usage: suci-model-cut <folder with the whole files> <models/<model>> --sha256 <hex of the file to cut>");
        }
        Path from = Path.of(pos.get(0)), to = Path.of(pos.get(1));
        String model = opt.getOrDefault("model", to.toAbsolutePath().normalize().getFileName().toString());
        Manifest m = cut(from, to, opt.getOrDefault("file", "model.onnx"), opt.get("sha256"),
                new Source(model, opt.getOrDefault("revision", ""), opt.getOrDefault("source", ""), opt.getOrDefault("licence", "")),
                opt.containsKey("piece-bytes") ? Long.parseLong(opt.get("piece-bytes")) : PIECE_BYTES);
        long pieces = m.files().values().stream().mapToLong(e -> e.pieces().size()).sum();
        return "suci-model-cut: wrote " + to + ": " + m.files().size() + " files, " + pieces + " pieces, and " + MANIFEST + "; the pieces join to the given hash";
    }
}
