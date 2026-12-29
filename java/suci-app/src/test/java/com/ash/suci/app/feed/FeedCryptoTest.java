// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.keys.Envelope;
import com.ash.suci.persistence.OutboxCursor;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The feed's cursor and event-id crypto, without a database: what a client holds says nothing, and only its own subscription opens it. */
class FeedCryptoTest {

    static FeedCrypto.Keys keys() {
        byte[] k = Envelope.newKey();
        return new FeedCrypto.Keys(FeedCrypto.hmac(k, "ids".getBytes()), FeedCrypto.hmac(k, "cursors".getBytes()));
    }

    @Test
    void aCursorOpensOnlyWithItsOwnSubscriptionsKey() {
        FeedCrypto.Keys mine = keys(), theirs = keys();
        UUID sub = UUID.randomUUID();
        FeedCrypto.Cursor c = new FeedCrypto.Cursor(sub, 4242, new OutboxCursor.Pending(4243, 900, 901L));
        String sealed = FeedCrypto.seal(mine, c);
        assertEquals(c, FeedCrypto.open(mine, sealed));
        assertEquals(sub, FeedCrypto.subscriptionOf(sealed));
        assertNull(FeedCrypto.open(theirs, sealed), "another subscription's key opens nothing");
        char[] bent = sealed.toCharArray();
        bent[30] = bent[30] == 'A' ? 'B' : 'A';
        assertNull(FeedCrypto.open(mine, new String(bent)), "a changed cursor opens nothing");
        assertNull(FeedCrypto.open(mine, "%%%"));
        assertNull(FeedCrypto.open(mine, null));
    }

    @Test
    void aCursorHasOneLengthWhateverItHolds() {
        FeedCrypto.Keys k = keys();
        UUID sub = UUID.randomUUID();
        Set<Integer> lengths = new HashSet<>();
        Set<String> texts = new HashSet<>();
        for (long p : new long[] {0, 1, 99_999_999_999L}) {
            for (OutboxCursor.Pending pending : new OutboxCursor.Pending[] {null, new OutboxCursor.Pending(p + 1, 7, null), new OutboxCursor.Pending(p + 1, 7, 8L)}) {
                String s = FeedCrypto.seal(k, new FeedCrypto.Cursor(sub, p, pending));
                lengths.add(s.length());
                texts.add(s);
                assertEquals(pending, FeedCrypto.open(k, s).pending());
            }
        }
        assertEquals(1, lengths.size(), "the size of a cursor says nothing of the position or the gap");
        assertEquals(9, texts.size());
        assertNotEquals(FeedCrypto.seal(k, new FeedCrypto.Cursor(sub, 5, null)), FeedCrypto.seal(k, new FeedCrypto.Cursor(sub, 5, null)),
                "sealed afresh each time: two cursors at one place do not compare equal");
    }

    @Test
    void eventIdsAreStablePerSubscriptionAndSayNothingOfPositions() {
        FeedCrypto.Keys a = keys(), b = keys();
        assertEquals(FeedCrypto.eventId(a, 10, "volume.edition.changed"), FeedCrypto.eventId(a, 10, "volume.edition.changed"));
        assertNotEquals(FeedCrypto.eventId(a, 10, "volume.edition.changed"), FeedCrypto.eventId(b, 10, "volume.edition.changed"));
        assertNotEquals(FeedCrypto.eventId(a, 10, "volume.edition.changed"), FeedCrypto.eventId(a, 10, "edition.published"), "one row, two kinds, two ids");
        assertNotEquals(FeedCrypto.eventId(a, 10, "x"), FeedCrypto.eventId(a, 11, "x"));
        assertEquals(22, FeedCrypto.eventId(a, 10, "x").length());
    }

    @Test
    void aSnapshotPageCarriesItsCursorAndPlace() {
        FeedCrypto.Keys k = keys();
        UUID sub = UUID.randomUUID();
        FeedCrypto.Cursor c = new FeedCrypto.Cursor(sub, 77, null);
        String page = FeedCrypto.sealPage(k, c, "o_Bank.ou_Risk.cn_A");
        Map.Entry<FeedCrypto.Cursor, String> opened = FeedCrypto.openPage(k, page);
        assertEquals(c, opened.getKey());
        assertEquals("o_Bank.ou_Risk.cn_A", opened.getValue());
        assertNull(FeedCrypto.openPage(keys(), page));
        assertNull(FeedCrypto.open(k, page), "a page token is not a cursor");
        assertEquals(sub, FeedCrypto.subscriptionOf(page));
    }

    @Test
    void kindsParseByTheirWireNames() {
        assertEquals(Set.of(FeedKind.VOLUME_EDITION_CHANGED, FeedKind.ACL_CHANGED), FeedKind.parse("volume.edition.changed, acl.changed"));
        assertEquals(FeedKind.values().length, FeedKind.parse(null).size());
        assertThrows(IllegalArgumentException.class, () -> FeedKind.parse("everything"));
        assertTrue(FeedKind.logKinds(Set.of(FeedKind.VOLUME_EDITION_CHANGED)).containsAll(Set.of("PUBLISHED", "WINDOW_OPENED", "SHREDDED")));
        assertEquals(Set.of("HELD"), FeedKind.logKinds(Set.of(FeedKind.HELD)));
    }
}
