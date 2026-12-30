// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.diff;

import com.ash.suci.app.search.IndexStep;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.diff.SideReader;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Opens a sealed passage for the diff the way the Librarian and the index open one: the Edition's data key, and the chunk's associated data
 * ({@link IndexStep#aad}), so a passage moved to another card or ordinal does not open. A destroyed key throws, which the diff reads as a
 * shred. The plain text lives only as long as the comparison that asked for it.
 */
final class EditionUnsealer implements SideReader.Unsealer {

    private final EditionKeys keys;

    EditionUnsealer(EditionKeys keys) {
        this.keys = keys;
    }

    @Override
    public String open(UUID card, int ordinal, String keyId, byte[] sealed) {
        EditionKey key = keys.open(keyId);
        return new String(Envelope.open(key.dataKey(), sealed, IndexStep.aad(card, ordinal, key.keyId())), StandardCharsets.UTF_8);
    }
}
