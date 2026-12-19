// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import com.ash.suci.core.keys.Envelope;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * How the evidence of an ENVELOPE Edition's call is kept: its prompt and answer sealed under the Edition's data key (AES-256-GCM, bound to
 * the call), and its request hash an HMAC under a key derived from it, so neither a database reader nor a dictionary of passages can tell
 * what was asked. When the key is crypto-shredded, nothing of it can be opened again. Protection NONE has no sealer.
 */
public interface Sealer {

    byte[] seal(byte[] plain, String aad);

    byte[] open(byte[] sealed, String aad);

    /** HMAC-SHA-256 (hex) of {@code data}. */
    String mac(byte[] data);

    /** A sealer over an Edition's data key. The HMAC key is derived from it, never the data key itself. */
    static Sealer of(byte[] dataKey) {
        byte[] macKey = hmac(dataKey, "suci-llm/request-mac/1".getBytes(StandardCharsets.UTF_8));
        return new Sealer() {
            @Override
            public byte[] seal(byte[] plain, String aad) {
                return Envelope.seal(dataKey, plain, aad);
            }

            @Override
            public byte[] open(byte[] sealed, String aad) {
                return Envelope.open(dataKey, sealed, aad);
            }

            @Override
            public String mac(byte[] data) {
                return java.util.HexFormat.of().formatHex(hmac(macKey, data));
            }

            @Override
            public String toString() {
                return "Sealer[edition key]";
            }
        };
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
