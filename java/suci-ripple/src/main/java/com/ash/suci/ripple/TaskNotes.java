// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.core.keys.MasterKey;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.BiFunction;

/**
 * A closed task's note, sealed (S16 §0): AES-256-GCM under the task's own data key, bound to its task id; {@code key_enc} is the key ring's id
 * and then the data key wrapped by the ring's master key, as a Librarian answer's is. Keeps no state; the master keys come from {@code masters}
 * (provider, master_ref), which the server caches.
 */
final class TaskNotes {

    /** A sealed note: {@code note_enc} and {@code key_enc}. Never printed. */
    record Sealed(byte[] note, byte[] key) {
        @Override
        public String toString() {
            return "Sealed[]";
        }
    }

    private final BiFunction<String, String, MasterKey> masters;

    TaskNotes(BiFunction<String, String, MasterKey> masters) {
        this.masters = masters;
    }

    Sealed seal(Connection c, UUID task, String note) throws SQLException {
        String ring, provider, ref;
        try (PreparedStatement ps = c.prepareStatement("SELECT ring_id, provider, master_ref FROM key_rings WHERE active ORDER BY nlevel(scope_path), created_at, ring_id LIMIT 1");
                ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new KeyException("there is no key ring to seal a task's note with");
            }
            ring = rs.getString(1);
            provider = rs.getString(2);
            ref = rs.getString(3);
        }
        byte[] key = Envelope.newKey();
        try {
            byte[] wrapped = masters.apply(provider, ref).wrap(key);
            byte[] id = ring.getBytes(StandardCharsets.UTF_8);
            if (id.length > 255) {
                throw new KeyException("a key ring id is too long for a task's note");
            }
            byte[] sealedKey = ByteBuffer.allocate(1 + id.length + wrapped.length).put((byte) id.length).put(id).put(wrapped).array();
            return new Sealed(Envelope.seal(key, note.getBytes(StandardCharsets.UTF_8), aad(task)), sealedKey);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    String open(Connection c, UUID task, byte[] note, byte[] sealedKey) throws SQLException {
        if (note == null || sealedKey == null || sealedKey.length < 2) {
            return null;
        }
        int n = sealedKey[0] & 0xff;
        String ring = new String(sealedKey, 1, n, StandardCharsets.UTF_8);
        String provider, ref;
        try (PreparedStatement ps = c.prepareStatement("SELECT provider, master_ref FROM key_rings WHERE ring_id = ?")) {
            ps.setString(1, ring);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new KeyException("the key ring of this task's note is gone");
                }
                provider = rs.getString(1);
                ref = rs.getString(2);
            }
        }
        byte[] key = masters.apply(provider, ref).unwrap(Arrays.copyOfRange(sealedKey, 1 + n, sealedKey.length));
        try {
            return new String(Envelope.open(key, note, aad(task)), StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    static String aad(UUID task) {
        return "suci-task/note/" + task;
    }
}
