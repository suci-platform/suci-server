// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.lake;

import com.ash.suci.lake.LakeRuntime;
import com.ash.suci.lake.load.LakeLoad;
import com.ash.suci.lake.load.Stores;
import com.ash.suci.lake.spi.AsOf;
import com.ash.suci.lake.spi.Expr;
import com.ash.suci.lake.spi.Row;
import com.ash.suci.lake.spi.RowScan;
import com.ash.suci.lake.spi.ScanRequest;
import com.ash.suci.lake.spi.TableRef;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Editions in Sūci Lake (§8.5): one {@code suci_editions} table per Library ({@code <root>/library-<id>/suci_editions}), Delta or
 * Iceberg, one row per Edition keyed by its card id. A row is appended through the lake's own loader and never changed; it is read back
 * at the exact table version its card records, so a later commit (or a vacuum of other rows) never changes what an Edition was.
 *
 * <p>Callers serialise appends to one Library's table (the catalogue's commit coordinator holds a lock for the Library around
 * {@link #append}); the table format's own optimistic commit is the second line of defence.
 */
public final class LakeEditions {

    public static final String TABLE = "suci_editions";
    /** Commits between checkpoints of a new Delta table. */
    public static final int CHECKPOINT_INTERVAL = 100;
    /** The columns kept beside each Edition's document, for the lake's own tools and readers. */
    public static final List<String> PROMOTED = List.of("edition_dn", "volume", "version_num", "sha256", "protection", "key_id");
    private static final Pattern REF = Pattern.compile("^(library-[0-9a-f-]{36})/" + TABLE + "@(\\d+)$");
    private static final ObjectMapper JSON = new ObjectMapper();
    /** The lake folder the runtime is pinned to (under the node's hand-over folder; never made, so it holds no lake file). */
    static final String NO_LAKE_FILES = "no-lake-files";
    /** Why an aerospike lake is refused: one sentence, for the configuration check and the Dock. */
    public static final String AEROSPIKE_REFUSED = "Sūci Server does not support aerospike lakes (the Aerospike client is left out of its build "
            + "for licence reasons): use a delta or iceberg lake.";

    private final LakeRuntime runtime;
    private final String root;
    private final String format;
    private final Path work;
    private final LakeFiles files;

    /** One Edition's commit: the table version that holds it and every file the commit wrote (relative to the lake root). */
    public record Appended(long version, List<String> files) {
    }

    public LakeEditions(String root, String format, Path work) {
        this(root, format, work, Map.of());
    }

    /**
     * {@code root}: a folder (made absolute) or a URI; {@code format}: delta or iceberg; {@code work}: this node's own folder for hand-over
     * files (swept at start, so never one shared by nodes); {@code options}: the lake's options ({@code lake.s3.endpoint}, ...).
     */
    public LakeEditions(String root, String format, Path work, Map<String, String> options) {
        refuseAerospike(root, format);
        var o = com.ash.suci.lake.LakeOptions.builder();
        options.forEach(o::set);
        // Pinned: the lake's loader reads no lake file. Every load that names a table's folder (target.path, as appendRows does) reads the
        // runtime's lake files to refuse a folder inside an unmanaged lake (Sūci Lake 0.2.0); the Dock's tables are its own, so the lake
        // folder is one of this node's that is never made (removed at start if something made it) and no other lake source is named.
        // The options read nothing from the process (LakeOptions.builder), and the runtime has no settings, so no environment variable,
        // -D property or stray config/lakes folder reaches a load.
        Path noLakeFiles = work.toAbsolutePath().normalize().resolve(NO_LAKE_FILES);
        delete(noLakeFiles);
        o.set(com.ash.suci.lake.LakeOptions.LAKES_DIR, noLakeFiles.toString());
        o.set(com.ash.suci.lake.LakeOptions.LAKES_FILES, "");
        this.runtime = LakeRuntime.builder().options(o.build()).build();
        this.root = root.contains("://") ? root : Path.of(root).toAbsolutePath().normalize().toString();
        this.format = format;
        this.work = work;
        this.files = LakeFiles.of(this.root, options);
        sweep(work);
    }

    /** An aerospike lake ({@code format: aerospike} or an {@code aerospike://} root) is refused in one sentence ({@link #AEROSPIKE_REFUSED}). */
    public static void refuseAerospike(String root, String format) {
        if ("aerospike".equalsIgnoreCase(format == null ? "" : format.strip())
                || (root != null && root.strip().toLowerCase(java.util.Locale.ROOT).startsWith("aerospike:"))) {
            throw new IllegalArgumentException(AEROSPIKE_REFUSED);
        }
    }

    /** The lake's files, for write protection and the lake audit. */
    public LakeFiles files() {
        return files;
    }

    public String root() {
        return root;
    }

    /** Hand-over folders a stopped node left behind (each holds one sealed row, already committed or not): removed at start. */
    private static void sweep(Path work) {
        if (!Files.isDirectory(work)) {
            return;
        }
        try (var left = Files.list(work)) {
            left.filter(p -> p.getFileName().toString().startsWith("edition-")).forEach(LakeEditions::delete);
        } catch (IOException ignored) {
            // nothing to sweep
        }
    }

    public String format() {
        return format;
    }

    public static String domainOf(UUID libraryId) {
        return "library-" + libraryId;
    }

    /** A card's {@code lake_snapshot_ref}: the table and the version that holds the Edition. */
    public static String ref(UUID libraryId, long version) {
        return domainOf(libraryId) + "/" + TABLE + "@" + version;
    }

    /** The table version a card's reference names. */
    public static long versionOf(String ref) {
        Matcher m = REF.matcher(ref == null ? "" : ref);
        if (!m.matches()) {
            throw new LakeEditionException("not an Edition reference: " + ref);
        }
        return Long.parseLong(m.group(2));
    }

    /**
     * Appends one Edition row ({@code document} holds every field; {@code card_id} is its id) and returns the table version that holds it.
     */
    public long append(UUID libraryId, Map<String, Object> document) {
        return appendFiles(libraryId, document).version();
    }

    /** As {@link #append}, with the files the commit wrote: the data file and the table format's commit files. */
    public Appended appendFiles(UUID libraryId, Map<String, Object> document) {
        return appendFiles(libraryId, List.of(document));
    }

    /**
     * Several Editions in one commit (a group commit): one data file and one log entry for them all, so the table's log and its
     * checkpoints grow with the commits, not with every Edition. Every row has its own card_id.
     */
    public Appended appendFiles(UUID libraryId, List<Map<String, Object>> documents) {
        if (documents.isEmpty()) {
            throw new IllegalArgumentException("nothing to append");
        }
        for (Map<String, Object> document : documents) {
            Object id = document.get("card_id");
            if (!(id instanceof String) || ((String) id).isBlank()) {
                throw new IllegalArgumentException("an Edition row needs its card_id");
            }
        }
        return appendRows(libraryId, TABLE, "card_id", PROMOTED, null, documents)
                .orElseThrow(() -> new LakeEditionException("the lake reported no commit for the Edition"));
    }

    /**
     * The one way rows go into a Library's tables (Sprint 10: {@code suci_editions}, and {@link LakeTables}' {@code suci_facts} and
     * {@code suci_tables}): one commit through the lake's own loader, in this lake's format, keyed by {@code idField}, with {@code promote}
     * as columns beside each row's document. {@code batchId}, when given, names the batch: the loader commits a batch once, so a retry of
     * the same batch appends nothing (then the answer is empty).
     */
    Optional<Appended> appendRows(UUID libraryId, String table, String idField, List<String> promote, String batchId,
            List<Map<String, Object>> documents) {
        Path dir = null;
        try {
            Files.createDirectories(work);
            dir = Files.createTempDirectory(work, "edition-");
            LocalDate day = LocalDate.now(ZoneOffset.UTC);
            Path rows = dir.resolve(table + "." + day + ".jsonl");
            StringBuilder lines = new StringBuilder();
            for (Map<String, Object> document : documents) {
                lines.append(JSON.writeValueAsString(document)).append('\n');
            }
            Files.writeString(rows, lines, StandardCharsets.UTF_8);
            Path config = dir.resolve("load.yaml");
            Files.writeString(config, """
                    source:
                      id: %s
                      promote: [%s]
                    target:
                      format: %s
                      domain: %s
                      kind: %s
                      mode: append
                    %s%s""".formatted(idField, String.join(", ", promote), format, domainOf(libraryId), table,
                    batchId == null ? "" : "  batch-id: \"" + batchId + "\"\n",
                    // a checkpoint every 100 commits, not Delta's 10: each one lists every file, so frequent ones grow the log quadratically
                    "delta".equals(format) ? "  properties:\n    delta.checkpointInterval: \"" + CHECKPOINT_INTERVAL + "\"\n" : ""), StandardCharsets.UTF_8);
            Path summary = dir.resolve("summary.json");
            ByteArrayOutputStream said = new ByteArrayOutputStream();
            int rc;
            try (PrintStream out = new PrintStream(said, true, StandardCharsets.UTF_8)) {
                rc = LakeLoad.run(runtime, new String[] {"--config", config.toString(), "--set", "source.files=" + rows, "--set",
                        "target.path=" + table(libraryId, table).location(), "--summary", summary.toString(), "--zone", "UTC", "--no-lock", "-q"}, out);
            }
            if (rc != LakeLoad.OK) {
                throw new LakeEditionException("the lake did not take the rows (loader exit " + rc + "): " + said.toString(StandardCharsets.UTF_8).strip());
            }
            JsonNode commit = JSON.readTree(summary.toFile()).path("commit").path("dates").path(day.toString());
            if (!commit.has("nativeVersion")) {
                if (batchId != null) {
                    return Optional.empty();                         // the batch was committed before: nothing more to append
                }
                throw new LakeEditionException("the lake reported no commit for the rows: " + commit);
            }
            long version = commit.get("nativeVersion").asLong();
            List<String> written = new java.util.ArrayList<>();
            JsonNode s = JSON.readTree(summary.toFile());
            String manifest = s.path("manifestFile").asText("");
            if (!manifest.isEmpty() && Files.isRegularFile(Path.of(manifest))) {
                for (JsonNode f : JSON.readTree(Path.of(manifest).toFile()).path("dates").path(day.toString()).path("files")) {
                    String rel = relativeToRoot(libraryId, table, f.path("path").asText());
                    if (rel != null) {
                        written.add(rel);
                    }
                }
            }
            if (written.isEmpty()) {
                throw new LakeEditionException("the lake did not say which data file holds the rows");
            }
            written.addAll(commitFiles(libraryId, table, version));
            return Optional.of(new Appended(version, List.copyOf(written)));
        } catch (IOException e) {
            throw new LakeEditionException("cannot hand the rows to the lake: " + e.getMessage(), e);
        } finally {
            delete(dir);
        }
    }

    /**
     * The Edition row's document, read from the one data file its card records: the file's size and SHA-256 are checked against the
     * card's record before a byte of it is parsed, so this is a stronger check than a scan, and it costs the same however large the
     * table grows (a scan at the Edition's version reads the footer of every file the table held then). Empty when the file has no such
     * row, or is not a plain Parquet file of {@code id} and {@code doc} (then read by {@link #read}).
     */
    public Optional<JsonNode> readFile(String cardId, String path, long bytes, String sha256) {
        byte[] data;
        try {
            data = files.read(path);
        } catch (IOException e) {
            throw new LakeUnreadable("cannot read " + path + ": " + e.getMessage(), e);
        }
        if (data.length != bytes) {
            throw new LakeEditionException(path + " holds " + data.length + " bytes; its Edition's card recorded " + bytes);
        }
        String actual;
        try {
            actual = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        if (!actual.equals(sha256)) {
            throw new LakeEditionException(path + " is not the file its Edition's card recorded (SHA-256 " + actual + ", recorded " + sha256 + ")");
        }
        try (var reader = org.apache.parquet.hadoop.ParquetFileReader.open(new BytesFile(data))) {
            var schema = reader.getFooter().getFileMetaData().getSchema();
            if (!schema.containsField("id") || !schema.containsField("doc")) {
                return Optional.empty();
            }
            var wanted = new org.apache.parquet.schema.MessageType(schema.getName(), schema.getType("id"), schema.getType("doc"));
            reader.setRequestedSchema(wanted);
            org.apache.parquet.column.page.PageReadStore pages;
            while ((pages = reader.readNextRowGroup()) != null) {
                var records = new org.apache.parquet.io.ColumnIOFactory().getColumnIO(wanted)
                        .getRecordReader(pages, new org.apache.parquet.example.data.simple.convert.GroupRecordConverter(wanted));
                for (long i = 0; i < pages.getRowCount(); i++) {
                    var g = records.read();
                    if (g.getFieldRepetitionCount("id") > 0 && cardId.equals(g.getString("id", 0))) {
                        return Optional.of(JSON.readTree(g.getString("doc", 0)));
                    }
                }
            }
            return Optional.empty();
        } catch (IOException e) {
            throw new LakeEditionException("cannot read " + path + ": " + e.getMessage(), e);
        }
    }

    /** Parquet's view of a file already in memory (and already checked). */
    private record BytesFile(byte[] data) implements org.apache.parquet.io.InputFile {
        @Override
        public long getLength() {
            return data.length;
        }

        @Override
        public org.apache.parquet.io.SeekableInputStream newStream() {
            var in = new java.io.ByteArrayInputStream(data) {
                long at() {
                    return pos;
                }

                void to(long p) {
                    pos = (int) p;
                }
            };
            return new org.apache.parquet.io.DelegatingSeekableInputStream(in) {
                @Override
                public long getPos() {
                    return in.at();
                }

                @Override
                public void seek(long p) {
                    in.to(p);
                }
            };
        }
    }

    /** The Edition row's document, as the table held it at {@code version}; empty when that version has no such row. */
    public Optional<JsonNode> read(UUID libraryId, String cardId, long version) {
        try (RowScan scan = Stores.of(runtime, format).scan(runtime, table(libraryId),
                ScanRequest.all().where(Expr.eq("id", cardId)).asOf(AsOf.version(version)))) {
            while (scan.hasNext()) {
                Row r = scan.next();
                if (cardId.equals(r.get("id"))) {
                    return Optional.of(JSON.readTree((String) r.get("doc")));
                }
            }
            return Optional.empty();
        } catch (IOException e) {
            throw new LakeUnreadable("cannot read the Edition from the lake: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            if (LakeUnreadable.io(e)) {                                  // a file another node is still writing, a dropped connection
                throw new LakeUnreadable("cannot read the Edition from the lake: " + e, e);
            }
            throw e;
        }
    }

    private static String tablePath(UUID libraryId, String table) {
        return domainOf(libraryId) + "/" + table;
    }

    /** A path the loader reported, relative to the lake root (it may be absolute, a URI, or relative to the table). */
    private String relativeToRoot(UUID libraryId, String table, String given) {
        if (given.isEmpty()) {
            return null;
        }
        String r = files.relative(given);
        if (given.startsWith("/") || given.matches("^[A-Za-z][A-Za-z0-9+.-]*:.*")) {
            return r;                                           // absolute: inside the root, or nothing
        }
        return tablePath(libraryId, table) + "/" + given.replaceFirst("^/+", "");
    }

    /** The table format's own record of the commit: Delta's log entry; Iceberg's metadata file, manifest list and manifest. */
    private List<String> commitFiles(UUID libraryId, String table, long version) throws IOException {
        String t = tablePath(libraryId, table);
        List<String> out = new java.util.ArrayList<>();
        if ("delta".equals(format)) {
            String log = t + "/_delta_log/%020d.json".formatted(version);
            if (!files.exists(log)) {
                throw new LakeEditionException("the lake's commit file is missing: " + log);
            }
            out.add(log);
            return out;
        }
        String hint = new String(files.read(t + "/metadata/version-hint.text"), StandardCharsets.UTF_8).strip();
        String meta = t + "/metadata/v" + hint + ".metadata.json";
        out.add(meta);
        for (JsonNode snap : JSON.readTree(files.read(meta)).path("snapshots")) {
            if (snap.path("snapshot-id").asLong() == version) {
                String list = files.relative(snap.path("manifest-list").asText());
                if (list != null) {
                    out.add(list);
                    Matcher m = Pattern.compile("snap-\\d+-\\d+-([0-9a-f-]{36})\\.avro$").matcher(list);
                    if (m.find()) {
                        String manifest = t + "/metadata/" + m.group(1) + "-m0.avro";
                        if (files.exists(manifest)) {
                            out.add(manifest);
                        }
                    }
                }
            }
        }
        return out;
    }

    TableRef table(UUID libraryId) {
        return table(libraryId, TABLE);
    }

    TableRef table(UUID libraryId, String table) {
        return new TableRef(root, domainOf(libraryId), table);
    }

    LakeRuntime runtime() {
        return runtime;
    }

    private static void delete(Path dir) {
        if (dir == null) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException | UncheckedIOException ignored) {
            // a hand-over folder left behind is removed by the next start's sweep
        }
    }
}
