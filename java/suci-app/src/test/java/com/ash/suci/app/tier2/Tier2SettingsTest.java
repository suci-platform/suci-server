// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class Tier2SettingsTest {

    static Tier2Settings of(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(Tier2Settings.PREFIX + kv[i], kv[i + 1]);
        }
        return Tier2Settings.from(m::get);
    }

    @Test
    void itIsOffByDefaultEverywhere() {
        Tier2Settings s = of();
        assertTrue(s.enabledUnder().isEmpty());
        assertFalse(s.enabledFor(CallNumber.parse("cn=Policy,ou=Risk,o=Bank")));
        assertEquals(384, s.windowWords());
        assertEquals(0.5, s.threshold());
    }

    @Test
    void itIsOnForTheNamedSubtreesOnly() {
        Tier2Settings s = of("enabled-under", "ou=Risk,o=Bank; ou=Legal,o=Bank", "endpoint", "127.0.0.1:19497", "labels", "person, organisation,person");
        assertTrue(s.enabledFor(CallNumber.parse("cn=Policy,ou=Credit,ou=Risk,o=Bank")));
        assertTrue(s.enabledFor(CallNumber.parse("cn=Brief,ou=Legal,o=Bank")));
        assertFalse(s.enabledFor(CallNumber.parse("cn=Memo,ou=Sales,o=Bank")));
        assertEquals(java.util.List.of("person", "organisation"), s.labels(), "in order, once");
    }

    @Test
    void whatCannotWorkIsRefusedAtStart() {
        assertThrows(IllegalArgumentException.class, () -> of("enabled-under", "ou=Risk,o=Bank", "labels", "person"));
        assertThrows(IllegalArgumentException.class, () -> of("enabled-under", "ou=Risk,o=Bank", "endpoint", "h:1"));
        assertThrows(IllegalArgumentException.class, () -> of("threshold", "1"));
        assertThrows(IllegalArgumentException.class, () -> of("window-words", "385"));
        assertThrows(IllegalArgumentException.class, () -> of("model-sha256", "abc"));
        assertThrows(IllegalArgumentException.class, () -> of("concurrency", "many"));
    }
}
