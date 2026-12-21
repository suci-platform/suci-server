// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.lake;

import com.ash.suci.lake.load.Stores;
import com.ash.suci.lake.spi.Expr;
import com.ash.suci.lake.spi.Row;
import com.ash.suci.lake.spi.RowScan;
import com.ash.suci.lake.spi.ScanRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/**
 * The lake copies of facts and tables (Sprint 10), for the bank's own engines: {@code suci_facts} (one row per fact) and {@code suci_tables}
 * (one row per table row) beside {@code suci_editions} in each Library ({@code <root>/library-<id>/}), in the lake's format, through
 * {@link LakeEditions}' loader. Written after publication (never holding it back), so an Edition held on the Hold Shelf never reaches a
 * table that outside engines read.
 *
 * <p><b>Who can read what.</b> Outside engines read the lake directly and bypass Sūci's scope; that is the bank's to govern. An Edition with
 * protection NONE is readable there in full. For any other Edition a row's document holds its keys and a {@code payload}: the row's values
 * sealed (AES-GCM) under the Edition's own key, so crypto-shredding the Edition leaves only ciphertext. Its promoted columns are keys only;
 * no value is promoted.
 *
 * <p><b>Once.</b> Each row's id is its dedupe key ({@code card_id/tier/ordinal} for a fact, {@code card_id/table_ordinal/row_index} for a
 * table row), and one Edition's rows are always in one commit. Editions are grouped into commits of at most {@link #GROUP} on this node, each
 * group a batch the loader commits once; a job tried again after its rows may already be in the lake ({@code retry}) looks for its Edition's
 * rows first and appends nothing when they are there. Commits to one Library's tables are serialised across nodes by {@code lock}.
 */
public final class LakeTables {

    public static final String FACTS = "suci_facts", TABLES = "suci_tables";
    /** Editions in one commit at most. */
    public static final int GROUP = 200;
    public static final List<String> FACTS_PROMOTED = List.of("card_id", "edition_dn", "volume", "tier", "ordinal", "protection", "key_id",
            "kind", "concept_iri", "currency", "unit_ucum", "value");
    public static final List<String> TABLES_PROMOTED = List.of("card_id", "edition_dn", "volume", "table_ordinal", "row_index", "protection",
            "key_id");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Seals a row's values under its Edition's key; null for an Edition with protection NONE. */
    public interface Sealer {
        byte[] seal(byte[] plain, String aad);
    }

    /** Holds a lock over one Library's lake tables across nodes while a commit runs. */
    public interface Lock {
        AutoCloseable hold(UUID libraryId);
    }

    /** One Edition's rows for both tables. */
    public record Edition(UUID libraryId, String cardId, List<Map<String, Object>> facts, List<Map<String, Object>> tables) {
    }

    private final LakeEditions lake;
    private final Lock lock;
    private final Map<String, List<Pending>> waiting = new LinkedHashMap<>();

    private record Pending(Edition edition, CompletableFuture<Void> done) {
    }

    public LakeTables(LakeEditions lake, Lock lock) {
        this.lake = lake;
        this.lock = lock;
    }

    /** The dedupe key of a fact row. */
    public static String factId(String cardId, int tier, int ordinal) {
        return cardId + "/" + tier + "/" + ordinal;
    }

    /** The dedupe key of a table row. */
    public static String rowId(String cardId, int table, int row) {
        return cardId + "/" + table + "/" + row;
    }

    /**
     * A row's document for the lake: its keys, and its values, or (with a sealer) the values sealed as {@code payload}. {@code keys} and
     * {@code values} keep their order, so the same row is always the same bytes.
     */
    public static Map<String, Object> row(String id, Map<String, Object> keys, Map<String, Object> values, String table, Sealer sealer) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("row_id", id);
        doc.putAll(keys);
        if (sealer == null) {
            doc.putAll(values);
        } else {
            try {
                byte[] plain = JSON.writeValueAsBytes(values);
                doc.put("payload", java.util.Base64.getEncoder().encodeToString(sealer.seal(plain, aad(table, id))));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
        return doc;
    }

    /** What a row's seal is bound to: the table and the row, so a sealed value cannot be moved to another row unnoticed. */
    public static String aad(String table, String id) {
        return "suci-lake-row/1|" + table + "|" + id;
    }

    /**
     * Writes one Edition's rows, joining a group commit with the Editions other jobs on this node are writing to the same Library at the same
     * time. Returns when the rows are committed (or were already there). {@code retry}: an earlier try may have committed them.
     */
    public void write(Edition e, boolean retry) {
        if (e.facts().isEmpty() && e.tables().isEmpty()) {
            return;
        }
        if (retry && (has(e.libraryId(), FACTS, e.cardId()) || has(e.libraryId(), TABLES, e.cardId()))) {
            return;
        }
        Pending mine = new Pending(e, new CompletableFuture<>());
        String key = e.libraryId().toString();
        boolean leader;
        synchronized (waiting) {
            List<Pending> q = waiting.computeIfAbsent(key, k -> new ArrayList<>());
            q.add(mine);
            leader = q.size() == 1;
        }
        if (leader) {
            lead(e.libraryId(), key);
        }
        try {
            mine.done().get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new LakeEditionException("interrupted while the lake committed the rows", ie);
        } catch (ExecutionException ex) {
            Throwable c = ex.getCause();
            throw c instanceof RuntimeException r ? r : new LakeEditionException("the lake did not take the rows: " + c, c);
        }
    }

    /** The first job to wait commits for everyone waiting, a group at a time, until nobody is left. */
    private void lead(UUID libraryId, String key) {
        while (true) {
            List<Pending> group;
            synchronized (waiting) {
                List<Pending> q = waiting.get(key);
                if (q == null || q.isEmpty()) {
                    waiting.remove(key);
                    return;
                }
                group = new ArrayList<>(q.subList(0, Math.min(GROUP, q.size())));
            }
            boolean idle = false;
            try {
                commit(libraryId, group.stream().map(Pending::edition).toList());
                group.forEach(p -> p.done().complete(null));
            } catch (RuntimeException ex) {
                group.forEach(p -> p.done().completeExceptionally(ex));
            } finally {
                synchronized (waiting) {
                    List<Pending> q = waiting.get(key);
                    q.removeAll(group);
                    idle = q.isEmpty();
                    if (idle) {
                        waiting.remove(key);
                    }
                }
            }
            // The leader that emptied the queue is done. Looking the key up again instead let it carry on into the queue of a job that
            // arrived after, which that job's own leader was already committing: two leaders, one removed the queue under the other.
            if (idle) {
                return;
            }
        }
    }

    private void commit(UUID libraryId, List<Edition> group) {
        List<Map<String, Object>> facts = new ArrayList<>(), tables = new ArrayList<>();
        for (Edition e : group) {
            facts.addAll(e.facts());
            tables.addAll(e.tables());
        }
        try (AutoCloseable held = lock.hold(libraryId)) {
            if (!facts.isEmpty()) {
                lake.appendRows(libraryId, FACTS, "row_id", FACTS_PROMOTED, batch(facts), facts);
            }
            if (!tables.isEmpty()) {
                lake.appendRows(libraryId, TABLES, "row_id", TABLES_PROMOTED, batch(tables), tables);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new LakeEditionException("the lake tables' lock failed: " + e.getMessage(), e);
        }
    }

    /** A batch's name: its rows' ids, hashed; the same rows always make the same batch. */
    private static String batch(List<Map<String, Object>> rows) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            rows.stream().map(r -> String.valueOf(r.get("row_id"))).sorted().forEach(id -> d.update((id + "\n").getBytes(StandardCharsets.UTF_8)));
            return "suci-" + HexFormat.of().formatHex(d.digest()).substring(0, 32);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whether a Library's table holds any row of this Edition. */
    public boolean has(UUID libraryId, String table, String cardId) {
        return !read(libraryId, table, cardId, () -> 1).isEmpty();
    }

    /** The documents of an Edition's rows in a Library's table, as the lake holds them now (operations and tests). */
    public List<JsonNode> read(UUID libraryId, String table, String cardId) {
        return read(libraryId, table, cardId, () -> Integer.MAX_VALUE);
    }

    private List<JsonNode> read(UUID libraryId, String table, String cardId, Supplier<Integer> max) {
        var ref = lake.table(libraryId, table);
        // a table nobody has written yet has no first commit file: nothing to read, rather than an error from the reader
        String first = "delta".equals(lake.format()) ? "/_delta_log/%020d.json".formatted(0) : "/metadata/version-hint.text";
        if (!lake.files().exists(LakeEditions.domainOf(libraryId) + "/" + table + first)) {
            return List.of();
        }
        List<JsonNode> out = new ArrayList<>();
        try (RowScan scan = Stores.of(lake.runtime(), lake.format()).scan(lake.runtime(), ref, ScanRequest.all().where(Expr.eq("card_id", cardId)))) {
            while (scan.hasNext() && out.size() < max.get()) {
                Row r = scan.next();
                if (cardId.equals(r.get("card_id"))) {
                    out.add(JSON.readTree((String) r.get("doc")));
                }
            }
            return out;
        } catch (IOException e) {
            throw new LakeUnreadable("cannot read " + table + " from the lake: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            if (LakeUnreadable.io(e)) {
                throw new LakeUnreadable("cannot read " + table + " from the lake: " + e, e);
            }
            throw e;
        }
    }
}
