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
    /** The columns kept beside each Edition's document, for the lake's own tools and readers. */
    public static final List<String> PROMOTED = List.of("edition_dn", "volume", "version_num", "sha256", "protection", "key_id");
    private static final Pattern REF = Pattern.compile("^(library-[0-9a-f-]{36})/" + TABLE + "@(\\d+)$");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final LakeRuntime runtime;
    private final String root;
    private final String format;
    private final Path work;

    /**
     * {@code root}: a folder (made absolute) or a URI; {@code format}: delta or iceberg; {@code work}: this node's own folder for hand-over
     * files (swept at start, so never one shared by nodes).
     */
    public LakeEditions(String root, String format, Path work) {
        this.runtime = LakeRuntime.builder().build();
        this.root = root.contains("://") ? root : Path.of(root).toAbsolutePath().normalize().toString();
        this.format = format;
        this.work = work;
        sweep(work);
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
        Object id = document.get("card_id");
        if (!(id instanceof String) || ((String) id).isBlank()) {
            throw new IllegalArgumentException("an Edition row needs its card_id");
        }
        Path dir = null;
        try {
            Files.createDirectories(work);
            dir = Files.createTempDirectory(work, "edition-");
            LocalDate day = LocalDate.now(ZoneOffset.UTC);
            Path rows = dir.resolve(TABLE + "." + day + ".jsonl");
            Files.writeString(rows, JSON.writeValueAsString(document) + "\n", StandardCharsets.UTF_8);
            Path config = dir.resolve("load.yaml");
            Files.writeString(config, """
                    source:
                      id: card_id
                      promote: [%s]
                    target:
                      format: %s
                      domain: %s
                      kind: %s
                      mode: append
                    """.formatted(String.join(", ", PROMOTED), format, domainOf(libraryId), TABLE), StandardCharsets.UTF_8);
            Path summary = dir.resolve("summary.json");
            ByteArrayOutputStream said = new ByteArrayOutputStream();
            int rc;
            try (PrintStream out = new PrintStream(said, true, StandardCharsets.UTF_8)) {
                rc = LakeLoad.run(runtime, new String[] {"--config", config.toString(), "--set", "source.files=" + rows, "--set",
                        "target.path=" + table(libraryId).location(), "--summary", summary.toString(), "--zone", "UTC", "--no-lock", "-q"}, out);
            }
            if (rc != LakeLoad.OK) {
                throw new LakeEditionException("the lake did not take the Edition (loader exit " + rc + "): " + said.toString(StandardCharsets.UTF_8).strip());
            }
            JsonNode commit = JSON.readTree(summary.toFile()).path("commit").path("dates").path(day.toString());
            if (!commit.has("nativeVersion")) {
                throw new LakeEditionException("the lake reported no commit for the Edition: " + commit);
            }
            return commit.get("nativeVersion").asLong();
        } catch (IOException e) {
            throw new LakeEditionException("cannot hand the Edition to the lake: " + e.getMessage(), e);
        } finally {
            delete(dir);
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
            throw new LakeEditionException("cannot read the Edition from the lake: " + e.getMessage(), e);
        }
    }

    TableRef table(UUID libraryId) {
        return new TableRef(root, domainOf(libraryId), TABLE);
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
