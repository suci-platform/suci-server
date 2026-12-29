// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import com.ash.suci.app.editions.EditionSettings;
import com.ash.suci.app.editions.LocalMasterKeys;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.core.keys.MasterKey;
import com.ash.suci.persistence.OutboxCursor;
import com.ash.suci.persistence.PgEditionKeys;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The feed's keys and what is made with them (S12 §1 "No gaps, no counts").
 *
 * <ul>
 * <li>Each subscription has its own random key, stored only wrapped by a key ring's master key ({@code key_enc}: the ring's id, then the wrapped
 * key), so a copy of the database alone opens nothing.</li>
 * <li>An event id is an HMAC of the position (and kind) under a key derived from it: ids of two subscriptions never match, and an id says nothing of
 * the position, so nobody can count what lies between two of them.</li>
 * <li>A cursor is AES-GCM over the position and the gap being waited out, under another derived key, bound to the subscription; it always has
 * the same length, so its size says nothing either.</li>
 * </ul>
 */
@Component
public class FeedCrypto {

    /** A subscription's two derived keys. */
    record Keys(byte[] ids, byte[] cursors) {
    }

    /** Where a subscription has read to, and the gap it waits out ({@link OutboxCursor.Pending}; null: none). */
    record Cursor(UUID subscription, long position, OutboxCursor.Pending pending) {
    }

    private static final int CURSOR_PLAIN = 1 + 8 + 1 + 8 + 8 + 1 + 8;
    private static final byte VERSION = 1;
    private final DataSource ds;
    private final BiFunction<String, String, MasterKey> masters;

    @Autowired
    public FeedCrypto(DataSource ds, EditionSettings settings) {
        this(ds, new LocalMasterKeys(settings.keysDir(), PgEditionKeys.checks(ds)));
    }

    FeedCrypto(DataSource ds, BiFunction<String, String, MasterKey> masters) {
        this.ds = ds;
        this.masters = masters;
    }

    /** A new subscription key and its sealed form for {@code key_enc}. */
    byte[] newSealedKey(Connection c) throws SQLException {
        String[] ring = ring(c);
        byte[] key = Envelope.newKey();
        byte[] wrapped = masters.apply(ring[1], ring[2]).wrap(key);
        byte[] id = ring[0].getBytes(StandardCharsets.UTF_8);
        if (id.length > 255) {
            throw new KeyException("a key ring id is too long for the feed");
        }
        return ByteBuffer.allocate(1 + id.length + wrapped.length).put((byte) id.length).put(id).put(wrapped).array();
    }

    /** The derived keys of a sealed subscription key. */
    Keys open(byte[] sealed) {
        int n = sealed[0] & 0xff;
        String ringId = new String(sealed, 1, n, StandardCharsets.UTF_8);
        String[] ring;
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT provider, master_ref FROM key_rings WHERE ring_id = ?")) {
            ps.setString(1, ringId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new KeyException("the feed's key ring is gone");
                }
                ring = new String[] {ringId, rs.getString(1), rs.getString(2)};
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the feed's key ring could not be read", e);
        }
        byte[] key = masters.apply(ring[1], ring[2]).unwrap(Arrays.copyOfRange(sealed, 1 + n, sealed.length));
        try {
            return new Keys(hmac(key, "suci-feed/event-id/1".getBytes(StandardCharsets.UTF_8)), hmac(key, "suci-feed/cursor/1".getBytes(StandardCharsets.UTF_8)));
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** The installation's ring (the one over the whole installation), else the oldest active one: {ring id, provider, master ref}. */
    private static String[] ring(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT ring_id, provider, master_ref FROM key_rings WHERE active "
                + "ORDER BY nlevel(scope_path), created_at, ring_id LIMIT 1"); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new KeyException("no key ring");
            }
            return new String[] {rs.getString(1), rs.getString(2), rs.getString(3)};
        }
    }

    /** The event id of {@code kind} at {@code position}: 128 bits of HMAC-SHA-256, base64url. */
    static String eventId(Keys keys, long position, String kind) {
        byte[] k = kind.getBytes(StandardCharsets.UTF_8);
        byte[] mac = hmac(keys.ids(), ByteBuffer.allocate(8 + k.length).putLong(position).put(k).array());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(mac, 16));
    }

    static String seal(Keys keys, Cursor cursor) {
        OutboxCursor.Pending p = cursor.pending();
        ByteBuffer plain = ByteBuffer.allocate(CURSOR_PLAIN).put(VERSION).putLong(cursor.position());
        if (p == null) {
            plain.put((byte) 0).putLong(0).putLong(0).put((byte) 0).putLong(0);
        } else {
            plain.put((byte) 1).putLong(p.position()).putLong(p.seenBy()).put((byte) (p.barrier() == null ? 0 : 1))
                    .putLong(p.barrier() == null ? 0 : p.barrier());
        }
        byte[] sealed = Envelope.seal(keys.cursors(), plain.array(), aad(cursor.subscription()));
        ByteBuffer out = ByteBuffer.allocate(16 + sealed.length).putLong(cursor.subscription().getMostSignificantBits())
                .putLong(cursor.subscription().getLeastSignificantBits()).put(sealed);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(out.array());
    }

    /** The subscription a cursor (or a snapshot's page token) names, before it is opened (null: not one). */
    static UUID subscriptionOf(String text) {
        byte[] raw = decode(text, 4096);
        if (raw == null || raw.length < 16) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(raw);
        return new UUID(b.getLong(), b.getLong());
    }

    /** Opens a cursor of this subscription; null when it is not one (tampered, another subscription's, or not a cursor). */
    static Cursor open(Keys keys, String text) {
        byte[] raw = decode(text);
        if (raw == null || raw.length < 16) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(raw);
        UUID sub = new UUID(b.getLong(), b.getLong());
        byte[] plain;
        try {
            plain = Envelope.open(keys.cursors(), Arrays.copyOfRange(raw, 16, raw.length), aad(sub));
        } catch (KeyException e) {
            return null;
        }
        if (plain.length != CURSOR_PLAIN || plain[0] != VERSION) {
            return null;
        }
        ByteBuffer p = ByteBuffer.wrap(plain, 1, plain.length - 1);
        long position = p.getLong();
        boolean pending = p.get() == 1;
        long pos = p.getLong(), seen = p.getLong();
        boolean barrier = p.get() == 1;
        long bar = p.getLong();
        return new Cursor(sub, position, pending ? new OutboxCursor.Pending(pos, seen, barrier ? Long.valueOf(bar) : null) : null);
    }

    /** A snapshot's next page: the cursor the snapshot gave, and the last document sent (its ltree path), sealed as a cursor is. */
    static String sealPage(Keys keys, Cursor cursor, String after) {
        byte[] c = Base64.getUrlDecoder().decode(seal(keys, cursor));
        byte[] a = after.getBytes(StandardCharsets.UTF_8);
        byte[] sealed = Envelope.seal(keys.cursors(), ByteBuffer.allocate(4 + c.length + a.length).putInt(c.length).put(c).put(a).array(),
                "suci-feed-page/1:" + cursor.subscription());
        ByteBuffer out = ByteBuffer.allocate(16 + sealed.length).putLong(cursor.subscription().getMostSignificantBits())
                .putLong(cursor.subscription().getLeastSignificantBits()).put(sealed);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(out.array());
    }

    /** A snapshot page token opened: the snapshot's cursor and the last document sent; null when it is not one of this subscription. */
    static Map.Entry<Cursor, String> openPage(Keys keys, String text) {
        byte[] raw = decode(text, 4096);
        if (raw == null || raw.length < 16) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(raw);
        UUID sub = new UUID(b.getLong(), b.getLong());
        byte[] plain;
        try {
            plain = Envelope.open(keys.cursors(), Arrays.copyOfRange(raw, 16, raw.length), "suci-feed-page/1:" + sub);
        } catch (KeyException e) {
            return null;
        }
        ByteBuffer p = ByteBuffer.wrap(plain);
        int n = p.getInt();
        if (n < 0 || n > plain.length - 4) {
            return null;
        }
        byte[] c = new byte[n];
        p.get(c);
        Cursor cursor = open(keys, Base64.getUrlEncoder().withoutPadding().encodeToString(c));
        if (cursor == null || !cursor.subscription().equals(sub)) {
            return null;
        }
        return Map.entry(cursor, new String(plain, 4 + n, plain.length - 4 - n, StandardCharsets.UTF_8));
    }

    private static String aad(UUID subscription) {
        return "suci-feed-cursor/1:" + subscription;
    }

    private static byte[] decode(String text) {
        return decode(text, 512);
    }

    private static byte[] decode(String text, int most) {
        if (text == null || text.isBlank() || text.length() > most) {
            return null;
        }
        try {
            return Base64.getUrlDecoder().decode(text.strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
