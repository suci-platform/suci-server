// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.keys;

/** A data key in the clear, for one encryption or decryption; never stored or logged. {@code keyId} is what the Edition records. */
public record EditionKey(String keyId, byte[] dataKey) {

    @Override
    public String toString() {
        return "EditionKey[" + keyId + ", ••••]";
    }
}
