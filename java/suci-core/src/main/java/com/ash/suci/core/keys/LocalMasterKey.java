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

    @Override
    public byte[] unwrap(byte[] wrapped) {
        return Envelope.open(key, wrapped, "suci-kek:" + ref);
    }
}
