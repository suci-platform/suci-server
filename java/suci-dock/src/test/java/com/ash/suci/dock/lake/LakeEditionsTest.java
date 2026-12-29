// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.lake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LakeEditionsTest {

    static Map<String, Object> row(String card, int v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("card_id", card);
        m.put("edition_dn", "cn=Credit Policy,o=Bank@" + v);
        m.put("volume", "cn=Credit Policy,o=Bank");
        m.put("version_num", v);
        m.put("sha256", "ab".repeat(32));
        m.put("protection", "ENVELOPE");
        m.put("key_id", "k-1");
        m.put("payload", "c2VhbGVk");
        return m;
    }

    @ParameterizedTest
    @ValueSource(strings = {"delta", "iceberg"})
    void eachEditionIsReadAtItsOwnVersion(String format, @TempDir Path tmp) {
        LakeEditions lake = new LakeEditions(tmp.resolve("lake").toString(), format, tmp.resolve("work"));
        UUID lib = UUID.randomUUID();
        String a = UUID.randomUUID().toString(), b = UUID.randomUUID().toString();
        long va = lake.append(lib, row(a, 1));
        long vb = lake.append(lib, row(b, 2));
        assertTrue(lake.read(lib, a, va).isPresent());
        assertEquals("cn=Credit Policy,o=Bank@2", lake.read(lib, b, vb).orElseThrow().get("edition_dn").asText());
        assertEquals("c2VhbGVk", lake.read(lib, a, vb).orElseThrow().get("payload").asText(), "a later commit keeps the earlier Edition");
        assertTrue(lake.read(lib, b, va).isEmpty(), "the version before it was written does not hold it");
        assertEquals(vb, LakeEditions.versionOf(LakeEditions.ref(lib, vb)));
        assertTrue(Files.isDirectory(tmp.resolve("lake/library-" + lib + "/suci_editions")));
        try (var left = Files.list(tmp.resolve("work"))) {
            assertEquals(0, left.count(), "hand-over files are removed");
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Since Sūci Lake 0.2.0 every load that names a table's folder reads the runtime's lake files (to refuse a folder inside an unmanaged
     * lake). The Dock pins its runtime to a lake folder that holds none: an unmanaged lake whose root covers the Dock's lake, in a stray
     * folder there, in the -D properties or in the lake's environment variable names, never refuses an append.
     */
    @ParameterizedTest
    @ValueSource(strings = {"delta", "iceberg"})
    void noLakeFileOutsideTheDockRefusesAnAppend(String format, @TempDir Path tmp) throws Exception {
        Path root = tmp.resolve("lake");
        String unmanaged = "lake: elsewhere\nmanaged: false\nroot: " + root.toAbsolutePath() + "\n";
        Path stray = Files.createDirectories(tmp.resolve("work").resolve(LakeEditions.NO_LAKE_FILES));
        Files.writeString(stray.resolve("elsewhere.yaml"), unmanaged);
        Path other = Files.createDirectories(tmp.resolve("other-lakes"));
        Files.writeString(other.resolve("elsewhere.yaml"), unmanaged);
        String[] keys = {"lake.lakes.dir", "lake.lakes.files", "lake.home"};
        try {
            System.setProperty(keys[0], other.toString());
            System.setProperty(keys[1], other.resolve("elsewhere.yaml").toString());
            System.setProperty(keys[2], tmp.toString());
            // even when the caller's options name them
            LakeEditions lake = new LakeEditions(root.toString(), format, tmp.resolve("work"),
                    Map.of("lake.lakes.dir", other.toString(), "lake.lakes.files", other.resolve("elsewhere.yaml").toString(), "lake.home", tmp.toString()));
            assertTrue(Files.notExists(stray), "the pinned lake folder is removed at start");
            UUID lib = UUID.randomUUID();
            String card = UUID.randomUUID().toString();
            long v = lake.append(lib, row(card, 1));
            assertTrue(lake.read(lib, card, v).isPresent());
            var lakes = com.ash.suci.lake.config.Lakes.read(lake.runtime(), com.ash.suci.lake.config.Lakes.sources(lake.runtime()));
            assertTrue(lakes.all().isEmpty(), "the Dock's runtime sees no lake file: " + lakes.all().keySet());
        } finally {
            for (String k : keys) {
                System.clearProperty(k);
            }
        }
    }

    @Test
    void anAerospikeLakeIsRefusedInOneSentence(@TempDir Path tmp) {
        for (String[] c : new String[][] {{tmp.resolve("lake").toString(), "aerospike"}, {"aerospike://as:3000/suci", "delta"}}) {
            var e = assertThrows(IllegalArgumentException.class, () -> new LakeEditions(c[0], c[1], tmp.resolve("work")));
            assertEquals(LakeEditions.AEROSPIKE_REFUSED, e.getMessage());
        }
    }

    /** What one append costs (the loader now reads the runtime's lake files on each): printed, for the port's record; no bound asserted. */
    @Test
    void perAppendCost(@TempDir Path tmp) {
        LakeEditions lake = new LakeEditions(tmp.resolve("lake").toString(), "delta", tmp.resolve("work"));
        UUID lib = UUID.randomUUID();
        int warm = 20, n = Integer.getInteger("suci.test.append.count", 60);
        for (int i = 0; i < warm; i++) {
            lake.append(lib, row(UUID.randomUUID().toString(), i));
        }
        long[] ms = new long[n];
        for (int i = 0; i < n; i++) {
            long t0 = System.nanoTime();
            lake.append(lib, row(UUID.randomUUID().toString(), i));
            ms[i] = (System.nanoTime() - t0) / 1000;
        }
        java.util.Arrays.sort(ms);
        long t0 = System.nanoTime();
        int refusals = 2000;
        for (int i = 0; i < refusals; i++) {
            var rt = lake.runtime();
            try {
                com.ash.suci.lake.config.Lakes.read(rt, com.ash.suci.lake.config.Lakes.sources(rt));
            } catch (RuntimeException e) {
                // as LoadConfig.refuseUnmanagedRoot: unreadable lake files are skipped
            }
        }
        long lakeFilesMicros = (System.nanoTime() - t0) / 1000 / refusals;
        System.out.println("PER-APPEND-COST delta appends=" + n + " median_us=" + ms[n / 2] + " p90_us=" + ms[n * 9 / 10]
                + " lake_files_read_us=" + lakeFilesMicros);
    }

    @ParameterizedTest
    @ValueSource(strings = {"delta", "iceberg"})
    void aCommitReportsEveryFileItWroteAndTheyAreMadeReadOnly(String format, @TempDir Path tmp) throws Exception {
        LakeEditions lake = new LakeEditions(tmp.resolve("lake").toString(), format, tmp.resolve("work"));
        UUID lib = UUID.randomUUID();
        lake.appendFiles(lib, row(UUID.randomUUID().toString(), 1));
        LakeEditions.Appended second = lake.appendFiles(lib, row(UUID.randomUUID().toString(), 2));
        String table = "library-" + lib + "/suci_editions/";
        assertTrue(second.files().stream().anyMatch(f -> f.endsWith(".parquet")), second.toString());
        if (format.equals("delta")) {
            assertEquals(java.util.List.of(table + "_delta_log/00000000000000000001.json"), second.files().subList(1, 2));
        } else {
            assertTrue(second.files().contains(table + "metadata/v3.metadata.json"), second.toString());
            assertTrue(second.files().stream().anyMatch(f -> f.contains("/snap-" + second.version() + "-")), second.toString());
            assertTrue(second.files().stream().anyMatch(f -> f.endsWith("-m0.avro")), second.toString());
        }
        for (String f : second.files()) {
            var facts = lake.files().facts(f).orElseThrow();
            assertEquals(Files.size(tmp.resolve("lake").resolve(f)), facts.bytes());
            assertEquals(64, facts.sha256().length());
        }
        lake.files().protect(second.files(), java.time.Instant.now());
        for (String f : second.files()) {
            assertTrue(!Files.isWritable(tmp.resolve("lake").resolve(f)), f + " is read-only");
        }
        assertTrue(lake.files().facts(table + "nothing.parquet").isEmpty());
        assertTrue(!lake.files().storeLock().objectLock(), "a folder has no Object Lock");
        assertThrows(LakeEditionException.class, () -> lake.files().facts("../../etc/passwd"));
        // later commits still work beside read-only files
        lake.appendFiles(lib, row(UUID.randomUUID().toString(), 3));
    }

    @ParameterizedTest
    @ValueSource(strings = {"delta", "iceberg"})
    void handOversLeftByAStoppedNodeAreSweptAtStart(String format, @TempDir Path tmp) throws Exception {
        Files.createDirectories(tmp.resolve("work/edition-123"));
        Files.writeString(tmp.resolve("work/edition-123/suci_editions.2026-12-18.jsonl"), "{}");
        Files.writeString(tmp.resolve("work/keep.txt"), "not ours");
        new LakeEditions(tmp.resolve("lake").toString(), format, tmp.resolve("work"));
        assertTrue(Files.notExists(tmp.resolve("work/edition-123")));
        assertTrue(Files.exists(tmp.resolve("work/keep.txt")));
    }

    @Test
    void refusesWhatIsNotAnEditionReference(@TempDir Path tmp) {
        assertThrows(LakeEditionException.class, () -> LakeEditions.versionOf("../../etc@1"));
        assertThrows(IllegalArgumentException.class,
                () -> new LakeEditions(tmp.resolve("x").toString(), "delta", tmp.resolve("w")).append(UUID.randomUUID(), Map.of()));
    }
}
