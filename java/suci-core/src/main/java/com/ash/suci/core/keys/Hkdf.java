// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.keys;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** HKDF-SHA-256 (RFC 5869), JDK only: one key derived per label, so a key made for one use never serves another. */
public final class Hkdf {

    private static final int HASH = 32;

    private Hkdf() {
    }

    /** {@code length} bytes (at most 255 × 32) derived from {@code ikm} with {@code salt} and the label {@code info}. */
    public static byte[] sha256(byte[] ikm, byte[] salt, String info, int length) {
        if (length < 1 || length > 255 * HASH) {
            throw new KeyException("HKDF-SHA-256 makes 1 to 8160 bytes");
        }
        byte[] prk = hmac(salt == null || salt.length == 0 ? new byte[HASH] : salt, ikm);
        try {
            byte[] label = info.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream out = new ByteArrayOutputStream(length);
            byte[] t = new byte[0];
            for (int i = 1; out.size() < length; i++) {
                byte[] in = new byte[t.length + label.length + 1];
                System.arraycopy(t, 0, in, 0, t.length);
                System.arraycopy(label, 0, in, t.length, label.length);
                in[in.length - 1] = (byte) i;
                t = hmac(prk, in);
                out.write(t, 0, Math.min(t.length, length - out.size()));
            }
            return out.toByteArray();
        } finally {
            Arrays.fill(prk, (byte) 0);
        }
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new KeyException("HMAC-SHA-256 failed: " + e.getMessage(), e);
        }
    }
}
