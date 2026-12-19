// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.keys;

/**
 * A key ring's master key (KEK): wraps and unwraps data keys. A KMS or HSM implementation calls the device, so the master key never
 * enters Sūci; {@link LocalMasterKey} is for development only.
 */
public interface MasterKey {

    byte[] wrap(byte[] dataKey);

    byte[] unwrap(byte[] wrapped);

    /** A fingerprint of the key, to tell whether two nodes hold the same one (null: the provider checks this itself). */
    default String checkValue() {
        return null;
    }
}
