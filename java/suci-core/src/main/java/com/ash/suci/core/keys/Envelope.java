// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.keys;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM, JDK only: {@code iv (12 bytes) || ciphertext || tag (16 bytes)}. The associated data binds a ciphertext to where it
 * belongs (an Edition's Call Number and key id; a data key's key id), so a blob moved elsewhere fails to decrypt.
 */
public final class Envelope {

    public static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12, TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private Envelope() {
    }

    public static byte[] newKey() {
        byte[] k = new byte[KEY_BYTES];
        RANDOM.nextBytes(k);
        return k;
    }

    public static byte[] seal(byte[] key, byte[] plain, String aad) {
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        byte[] ct = run(Cipher.ENCRYPT_MODE, key, iv, plain, aad);
        return ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array();
    }

    public static byte[] open(byte[] key, byte[] sealed, String aad) {
        if (sealed == null || sealed.length < IV_BYTES + TAG_BITS / 8) {
            throw new KeyException("not a sealed value");
        }
        byte[] iv = java.util.Arrays.copyOf(sealed, IV_BYTES);
        return run(Cipher.DECRYPT_MODE, key, iv, java.util.Arrays.copyOfRange(sealed, IV_BYTES, sealed.length), aad);
    }

    private static byte[] run(int mode, byte[] key, byte[] iv, byte[] in, String aad) {
        if (key == null || key.length != KEY_BYTES) {
            throw new KeyException("an AES-256 key has 32 bytes");
        }
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
            c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            return c.doFinal(in);
        } catch (javax.crypto.AEADBadTagException e) {
            throw new KeyException("the value does not open with this key here (tampered, moved or the wrong key)", e);
        } catch (GeneralSecurityException e) {
            throw new KeyException("AES-GCM failed: " + e.getMessage(), e);
        }
    }
}
