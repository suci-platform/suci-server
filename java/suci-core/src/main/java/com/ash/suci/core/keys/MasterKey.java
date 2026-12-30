// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.keys;

/**
 * A key ring's master key (KEK): wraps and unwraps data keys. A KMS or HSM implementation calls the device, so the master key never
 * enters Sūci; {@link LocalMasterKey} is for development only.
 */
public interface MasterKey {

    byte[] wrap(byte[] dataKey);

    byte[] unwrap(byte[] wrapped);

    /**
     * A 256-bit key derived from this master key for one use, named by {@code label} (HKDF-SHA-256, S14: the Librarian's question MAC). The
     * same label always gives the same key from the same master key, so a MAC made on one node checks on every other. A KMS or HSM ring
     * derives inside the device (an HMAC key operation) and never returns the master key; one that cannot derive refuses with one sentence.
     */
    default byte[] derive(String label) {
        throw new KeyException("this key ring's master key cannot derive keys");
    }

    /** A fingerprint of the key, to tell whether two nodes hold the same one (null: the provider checks this itself). */
    default String checkValue() {
        return null;
    }
}
