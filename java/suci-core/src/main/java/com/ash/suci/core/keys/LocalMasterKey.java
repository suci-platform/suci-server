// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.keys;

/** A master key held in memory (read from a key file): development and tests only; production rings use KMS or HSM. */
public final class LocalMasterKey implements MasterKey {

    private final String ref;
    private final byte[] key;

    public LocalMasterKey(String ref, byte[] key) {
        if (key.length != Envelope.KEY_BYTES) {
            throw new KeyException("a master key has 32 bytes");
        }
        this.ref = ref;
        this.key = key.clone();
    }

    @Override
    public byte[] wrap(byte[] dataKey) {
        return Envelope.seal(key, dataKey, "suci-kek:" + ref);
    }

    /** HMAC-SHA256 of a fixed label under the key, first 8 bytes in hex: tells keys apart, reveals nothing of them. */
    @Override
    public String checkValue() {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            return java.util.HexFormat.of().formatHex(mac.doFinal("suci-key-check/1".getBytes(java.nio.charset.StandardCharsets.UTF_8)), 0, 8);
        } catch (java.security.GeneralSecurityException e) {
            throw new KeyException("cannot fingerprint a master key: " + e.getMessage(), e);
        }
    }

    /** HKDF-SHA-256 of the key with a fixed salt and the label: never the key itself, and a different key for every label. */
    @Override
    public byte[] derive(String label) {
        if (label == null || label.isBlank()) {
            throw new KeyException("a derived key needs a label");
        }
        return Hkdf.sha256(key, "suci-kdf/1".getBytes(java.nio.charset.StandardCharsets.UTF_8), label, Envelope.KEY_BYTES);
    }

    @Override
    public byte[] unwrap(byte[] wrapped) {
        return Envelope.open(key, wrapped, "suci-kek:" + ref);
    }
}
