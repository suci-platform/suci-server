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

    @Test
    void handOversLeftByAStoppedNodeAreSweptAtStart(@TempDir Path tmp) throws Exception {
        Files.createDirectories(tmp.resolve("work/edition-123"));
        Files.writeString(tmp.resolve("work/edition-123/suci_editions.2026-12-18.jsonl"), "{}");
        Files.writeString(tmp.resolve("work/keep.txt"), "not ours");
        new LakeEditions(tmp.resolve("lake").toString(), "delta", tmp.resolve("work"));
        assertTrue(Files.notExists(tmp.resolve("work/edition-123")));
        assertTrue(Files.exists(tmp.resolve("work/keep.txt")));
    }

    @Test
    void refusesWhatIsNotAnEditionReference() {
        assertThrows(LakeEditionException.class, () -> LakeEditions.versionOf("../../etc@1"));
        assertThrows(IllegalArgumentException.class, () -> new LakeEditions("/tmp/x", "delta", Path.of("/tmp/w")).append(UUID.randomUUID(), Map.of()));
    }
}
