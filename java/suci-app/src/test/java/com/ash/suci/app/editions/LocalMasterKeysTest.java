// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.editions;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyChecks;
import com.ash.suci.core.keys.KeyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Two nodes of one cluster and their LOCAL master keys: the second may use the ring only with the very key the first made. */
class LocalMasterKeysTest {

    /** The catalogue's record of fingerprints, shared by both "nodes" as the database is. */
    static final class Shared implements KeyChecks {
        final Map<String, String> recorded = new ConcurrentHashMap<>();

        @Override
        public Optional<String> expected(String ref) {
            return Optional.ofNullable(recorded.get(ref));
        }

        @Override
        public String record(String ref, String checkValue) {
            return recorded.computeIfAbsent(ref, r -> checkValue);
        }
    }

    @Test
    void aSecondNodeMustHoldTheSameKey(@TempDir Path one, @TempDir Path two) throws Exception {
        Shared db = new Shared();
        var first = new LocalMasterKeys(one, db);
        byte[] dataKey = Envelope.newKey();
        byte[] wrapped = first.apply("LOCAL", "dev-local").wrap(dataKey);
        assertTrue(Files.exists(one.resolve("dev-local.key")));
        assertEquals(16, db.recorded.get("dev-local").length(), "the first use records the key's fingerprint");

        // the second node has no key file: it must not make its own (that is how an Edition becomes unreadable on every other node)
        KeyException none = assertThrows(KeyException.class, () -> new LocalMasterKeys(two, db).apply("LOCAL", "dev-local"));
        assertTrue(none.getMessage().contains("made on another node"), none.getMessage());
        assertFalse(Files.exists(two.resolve("dev-local.key")), "and it made none");

        // a key file of its own (another key): refused, naming both fingerprints
        new LocalMasterKeys(two).apply("LOCAL", "dev-local");                                  // unchecked: writes a different key
        KeyException other = assertThrows(KeyException.class, () -> new LocalMasterKeys(two, db).apply("LOCAL", "dev-local"));
        assertTrue(other.getMessage().contains("is not the key ring's"), other.getMessage());

        // the right key, copied from the first node: it opens what the first wrapped
        Files.copy(one.resolve("dev-local.key"), two.resolve("dev-local.key"), StandardCopyOption.REPLACE_EXISTING);
        assertArrayEquals(dataKey, new LocalMasterKeys(two, db).apply("LOCAL", "dev-local").unwrap(wrapped));
    }

    @Test
    void aRefusalIsNotRemembered(@TempDir Path one, @TempDir Path two) throws Exception {
        Shared db = new Shared();
        new LocalMasterKeys(one, db).apply("LOCAL", "ring-a");
        var second = new LocalMasterKeys(two, db);
        assertThrows(KeyException.class, () -> second.apply("LOCAL", "ring-a"));
        Files.copy(one.resolve("ring-a.key"), two.resolve("ring-a.key"));
        second.apply("LOCAL", "ring-a");                                     // the operator copied the file: the same process now opens it
    }
}
