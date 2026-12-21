// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.lake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.keys.Envelope;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the server writes to the lake behaves the same in Delta and in Iceberg: the same 200 Editions (singly and in group commits) read back
 * equal at the version each was committed at, their facts and table rows written by 200 concurrent jobs read back equal, and crypto-shredding
 * (the Edition's key gone) leaves the same cells, unreadable, in both. Table versions themselves differ between the formats (a snapshot id is not a
 * log number), so only what a version holds is compared, never the number.
 */
class LakeParityTest {

    static final int EDITIONS = 200;
    static final UUID LIBRARY = UUID.fromString("00000000-0000-0000-0000-0000000000a1");

    static String card(int n) {
        return "card-%03d".formatted(n);
    }

    /** What one format answered, as lines that name no version, path or time. */
    record Answer(List<String> readBack, List<String> shredded, List<String> lakeTables) {
    }

    @Test
    void theSame200EditionsReadBackEqualAndShredAlikeInBothFormats(@TempDir Path tmp) throws Exception {
        Answer delta = run("delta", tmp.resolve("delta"));
        Answer iceberg = run("iceberg", tmp.resolve("iceberg"));
        assertEquals(EDITIONS + 2, delta.readBack().size(), "every Edition, the version before the first, and the newest read");
        assertEquals(delta.readBack(), iceberg.readBack(), "the Editions read back");
        assertEquals(EDITIONS, delta.shredded().size());
        assertEquals(delta.shredded(), iceberg.shredded(), "the shred outcomes of the Editions");
        assertEquals(EDITIONS, delta.lakeTables().size());
        assertEquals(delta.lakeTables(), iceberg.lakeTables(), "facts and table rows, and what shredding leaves of them");
        assertTrue(delta.shredded().stream().filter(l -> l.endsWith("shredded")).count() == EDITIONS / 2, delta.shredded().toString());
    }

    static Answer run(String format, Path dir) throws Exception {
        LakeEditions lake = new LakeEditions(dir.resolve("lake").toString(), format, dir.resolve("work"));
        Map<String, byte[]> all = new HashMap<>(), keys = new HashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int n = 0; n < EDITIONS; n++) {
            byte[] key = Envelope.newKey();
            all.put(card(n), key);
            keys.put(card(n), key);
            Map<String, Object> row = LakeEditionsTest.row(card(n), n % 7 + 1);
            row.put("key_id", "k-" + n);
            row.put("payload", seal(key, "SECRET-" + n, "edition|" + card(n)));
            rows.add(row);
        }
        // ten single commits, then group commits of 19: one data file and one log entry each
        Map<String, Long> at = new LinkedHashMap<>();
        long first = lake.append(LIBRARY, rows.get(0));
        at.put(card(0), first);
        for (int n = 1; n < 10; n++) {
            at.put(card(n), lake.append(LIBRARY, rows.get(n)));
        }
        for (int from = 10; from < EDITIONS; from += 19) {
            List<Map<String, Object>> group = rows.subList(from, Math.min(EDITIONS, from + 19));
            long v = lake.appendFiles(LIBRARY, group).version();
            group.forEach(r -> at.put((String) r.get("card_id"), v));
        }
        List<String> readBack = new ArrayList<>();
        for (int n = 0; n < EDITIONS; n++) {
            JsonNode doc = lake.read(LIBRARY, card(n), at.get(card(n))).orElseThrow(() -> new AssertionError("an Edition is missing at its version"));
            assertEquals(JsonNodeOf.of(rows.get(n)), doc, card(n));
            // the ciphertext differs per run (a fresh nonce), so what is compared is the document without it, and what it opens to
            readBack.add(card(n) + " " + ((com.fasterxml.jackson.databind.node.ObjectNode) doc.deepCopy()).without("payload") + " "
                    + outcome(all.get(card(n)), doc.get("payload").asText(), "edition|" + card(n), "SECRET-" + n));
        }
        long newest = at.get(card(EDITIONS - 1));
        readBack.add("the second single commit's Edition at the first's version: " + lake.read(LIBRARY, card(1), first).map(d -> "present").orElse("absent"));
        readBack.add("newest holds all: " + at.keySet().stream().allMatch(c -> lake.read(LIBRARY, c, newest).isPresent()));

        // shredding: the key of every second Edition is destroyed; its ciphertext stays in the lake, and no plaintext was ever there
        for (int n = 0; n < EDITIONS; n += 2) {
            keys.remove(card(n));
        }
        List<String> shredded = new ArrayList<>();
        for (int n = 0; n < EDITIONS; n++) {
            JsonNode doc = lake.read(LIBRARY, card(n), newest).orElseThrow();
            shredded.add(card(n) + " " + outcome(keys.get(card(n)), doc.get("payload").asText(), "edition|" + card(n), "SECRET-" + n));
        }
        // facts and table rows of every Edition, written by 200 jobs at once through the group commit
        LakeTables tables = new LakeTables(lake, l -> () -> { });
        var pool = Executors.newFixedThreadPool(40);
        try {
            List<Future<?>> jobs = new ArrayList<>();
            for (int n = 0; n < EDITIONS; n++) {
                int i = n;
                jobs.add(pool.submit(() -> tables.write(edition(i, all.get(card(i))), false)));
            }
            for (Future<?> j : jobs) {
                j.get();
            }
            for (int n = 0; n < EDITIONS; n += 20) {            // a job tried again appends nothing
                tables.write(edition(n, all.get(card(n))), true);
            }
        } finally {
            pool.shutdownNow();
        }
        List<String> lakeTables = new ArrayList<>();
        for (int n = 0; n < EDITIONS; n++) {
            byte[] key = keys.get(card(n));                       // null: shredded
            StringBuilder line = new StringBuilder(card(n));
            for (String table : List.of(LakeTables.FACTS, LakeTables.TABLES)) {
                List<JsonNode> got = tables.read(LIBRARY, table, card(n));
                line.append(' ').append(table).append('=').append(got.size());
                for (JsonNode d : got.stream().sorted(java.util.Comparator.comparing(x -> x.get("row_id").asText())).toList()) {
                    line.append(' ').append(d.get("row_id").asText()).append(':').append(outcome(key, d.get("payload").asText(),
                            LakeTables.aad(table, d.get("row_id").asText()) + "|k-" + n, "VALUE-" + n));
                }
            }
            lakeTables.add(line.toString());
        }
        // no plaintext of any Edition, shredded or not, is in any byte of the lake
        try (var walk = Files.walk(dir.resolve("lake"))) {
            for (Path f : walk.filter(Files::isRegularFile).toList()) {
                String text = new String(Files.readAllBytes(f), StandardCharsets.ISO_8859_1);
                assertFalse(text.contains("SECRET-") || text.contains("VALUE-"), f + " holds plaintext");
            }
        }
        return new Answer(readBack, shredded, lakeTables);
    }

    static LakeTables.Edition edition(int n, byte[] key) {
        String keyId = "k-" + n;
        LakeTables.Sealer sealer = (plain, aad) -> Envelope.seal(key, plain, aad + "|" + keyId);
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("card_id", card(n));
        base.put("edition_dn", "cn=Credit Policy,o=Bank@" + n);
        base.put("volume", "cn=Credit Policy,o=Bank");
        base.put("protection", "ENVELOPE");
        base.put("key_id", keyId);
        Map<String, Object> factKeys = new LinkedHashMap<>(base), rowKeys = new LinkedHashMap<>(base);
        factKeys.put("tier", 1);
        factKeys.put("ordinal", 0);
        rowKeys.put("table_ordinal", 0);
        rowKeys.put("row_index", 0);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("value_text", "VALUE-" + n);
        values.put("value", new java.math.BigDecimal(n + ".25"));
        values.put("note", null);
        String fid = LakeTables.factId(card(n), 1, 0), rid = LakeTables.rowId(card(n), 0, 0);
        return new LakeTables.Edition(LIBRARY, card(n), List.of(LakeTables.row(fid, factKeys, values, LakeTables.FACTS, sealer)),
                List.of(LakeTables.row(rid, rowKeys, values, LakeTables.TABLES, sealer)));
    }

    static String seal(byte[] key, String plain, String aad) {
        return Base64.getEncoder().encodeToString(Envelope.seal(key, plain.getBytes(StandardCharsets.UTF_8), aad));
    }

    /** "readable" with the Edition's key, "shredded" (the ciphertext is there, the key is not) without; an unreadable result of a key that is there is a failure. */
    static String outcome(byte[] key, String payload, String aad, String expected) {
        if (key == null) {
            return Base64.getDecoder().decode(payload).length > 0 ? "shredded" : "empty";
        }
        String plain = new String(Envelope.open(key, Base64.getDecoder().decode(payload), aad), StandardCharsets.UTF_8);
        return plain.contains(expected) ? "readable" : "wrong:" + plain;
    }

    /** A row as the lake's reader hands it back: the same JSON. */
    static final class JsonNodeOf {
        static JsonNode of(Map<String, Object> row) {
            return new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(row);
        }
    }
}
