// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records;

import java.util.Arrays;

/**
 * A sealed sentence as stored (a reason, a title, a subject's identifiers, a note): AES-256-GCM under the row's own data key, bound to the
 * row's id, and that key wrapped by a key ring's master key, as tasks.note_enc is. Never printed.
 */
public record Sealed(byte[] enc, byte[] keyEnc) {

    public Sealed {
        enc = enc.clone();
        keyEnc = keyEnc.clone();
    }

    @Override
    public byte[] enc() {
        return enc.clone();
    }

    @Override
    public byte[] keyEnc() {
        return keyEnc.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Sealed s && Arrays.equals(enc, s.enc) && Arrays.equals(keyEnc, s.keyEnc);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(enc) + Arrays.hashCode(keyEnc);
    }

    @Override
    public String toString() {
        return "Sealed[••••]";
    }
}
