// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.keys;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** HKDF-SHA-256 against RFC 5869, and the master key's derivation (S14: the Librarian's question MAC key). */
class HkdfTest {

    @Test
    void rfc5869TestCase3() {
        byte[] ikm = new byte[22];
        Arrays.fill(ikm, (byte) 0x0b);
        byte[] okm = Hkdf.sha256(ikm, new byte[0], "", 42);
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8", HexFormat.of().formatHex(okm));
    }

    @Test
    void aLocalMasterKeyDerivesOneStableKeyPerLabelAndNeverItself() {
        byte[] raw = new byte[32];
        Arrays.fill(raw, (byte) 7);
        LocalMasterKey k = new LocalMasterKey("ring", raw);
        byte[] a = k.derive("librarian-question/1");
        assertEquals(32, a.length);
        assertArrayEquals(a, new LocalMasterKey("ring", raw).derive("librarian-question/1"), "the same on every node holding the key");
        assertFalse(Arrays.equals(a, k.derive("librarian-question/2")), "another label, another key");
        assertFalse(Arrays.equals(a, raw), "never the master key itself");
        assertThrows(KeyException.class, () -> k.derive(" "));
        MasterKey device = new MasterKey() {
            @Override
            public byte[] wrap(byte[] dataKey) {
                return dataKey;
            }

            @Override
            public byte[] unwrap(byte[] wrapped) {
                return wrapped;
            }
        };
        assertThrows(KeyException.class, () -> device.derive("librarian-question/1"), "a ring that cannot derive refuses");
    }
}
