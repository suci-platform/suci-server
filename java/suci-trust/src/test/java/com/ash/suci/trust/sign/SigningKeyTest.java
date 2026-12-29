// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.trust.sign;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SigningKeyTest {

    static final byte[] DATA = "{\"sha256\":\"ab\"}".getBytes(StandardCharsets.UTF_8);

    @Test
    void bothHalvesMustHold() {
        SigningKey k = SigningKey.generate();
        byte[] sig = k.sign("suci-edition/1", DATA);
        var pub = k.publicKeys();
        assertTrue(SigningKey.verify(pub, "suci-edition/1", DATA, sig));
        assertFalse(SigningKey.verify(pub, "suci-receipt/1", DATA, sig), "a signature is for one purpose only");
        assertFalse(SigningKey.verify(pub, "suci-edition/1", "{\"sha256\":\"ac\"}".getBytes(StandardCharsets.UTF_8), sig));
        int mlLen = ((sig[1] & 0xff) << 8) | (sig[2] & 0xff);
        byte[] badMl = sig.clone();
        badMl[10] ^= 1;
        byte[] badEd = sig.clone();
        badEd[3 + mlLen + 2 + 5] ^= 1;
        assertFalse(SigningKey.verify(pub, "suci-edition/1", DATA, badMl), "a broken ML-DSA half fails, though Ed25519 holds");
        assertFalse(SigningKey.verify(pub, "suci-edition/1", DATA, badEd), "a broken Ed25519 half fails, though ML-DSA holds");
        assertFalse(SigningKey.verify(pub, "suci-edition/1", DATA, java.util.Arrays.copyOf(sig, sig.length + 1)));
        assertFalse(SigningKey.verify(pub, "suci-edition/1", DATA, new byte[] {1, 0}));
        var other = SigningKey.generate().publicKeys();
        assertFalse(SigningKey.verify(new SigningKey.PublicKeys(pub.keyId(), other.mlDsa(), other.ed25519()), "suci-edition/1", DATA, sig),
                "a public key swapped under the id is noticed");
    }

    @Test
    void theKeyFileIsMadeOnceAndKept(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("keys/signing-n1.key");
        SigningKey a = SigningKeyFile.loadOrCreate(f);
        SigningKey b = SigningKeyFile.loadOrCreate(f);
        assertEquals(a.keyId(), b.keyId());
        assertTrue(SigningKey.verify(a.publicKeys(), "p", DATA, b.sign("p", DATA)));
        if (f.getFileSystem().supportedFileAttributeViews().contains("posix")) {   // on Windows the folder's ACL protects it
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
        }
        assertFalse(a.toString().contains(java.util.Base64.getEncoder().encodeToString(a.encoded()).substring(0, 20)));
    }

    @Test
    void canonicalJsonIsOneSpelling() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("z", 3L);
        m.put("a", "Café \"x\"\n");
        m.put("m", null);
        m.put("b", true);
        assertEquals("{\"a\":\"Caf\\u00e9 \\\"x\\\"\\u000a\",\"b\":true,\"m\":null,\"z\":3}", Canonical.json(m));
    }
}
