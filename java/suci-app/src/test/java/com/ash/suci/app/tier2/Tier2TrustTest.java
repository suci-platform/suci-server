// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.settings.OverrideRows;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Whom the Dock trusts for Tier 2 (Sprint 9 gate): production pins the model and keeps plaintext on this host; no Admin row moves either. */
class Tier2TrustTest {

    static final String PIN = "a".repeat(64);

    static MockEnvironment env(boolean production, String... kv) {
        MockEnvironment e = new MockEnvironment();
        if (production) {
            e.setProperty("suci.profile", "production");
        }
        for (int i = 0; i < kv.length; i += 2) {
            e.setProperty(Tier2Settings.PREFIX + kv[i], kv[i + 1]);
        }
        return e;
    }

    static Tier2Settings settings(MockEnvironment e) {
        return new Tier2Configuration().tier2Settings(e);
    }

    @Test
    void productionRefusesTier2WithoutAPinnedModel() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> settings(env(true, "enabled-under", "o=Bank",
                "endpoint", "127.0.0.1:19497", "labels", "person")));
        assertTrue(e.getMessage().contains("model-sha256"), e.getMessage());
        assertNotNull(settings(env(true, "enabled-under", "o=Bank", "endpoint", "127.0.0.1:19497", "labels", "person", "model-sha256", PIN)));
        assertNotNull(settings(env(false, "enabled-under", "o=Bank", "endpoint", "127.0.0.1:19497", "labels", "person")),
                "outside production it is a warning");
        assertNotNull(settings(env(true)), "Tier 2 off: nothing to trust");
    }

    @Test
    void productionRefusesPlaintextToAnotherHostUnlessTheNetworkIsSaidToBeTrusted() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> settings(env(true, "enabled-under", "o=Bank",
                "endpoint", "ml.internal.example:19497", "labels", "person", "model-sha256", PIN)));
        assertTrue(e.getMessage().contains("allow-plaintext-remote"), e.getMessage());
        assertNotNull(settings(env(true, "enabled-under", "o=Bank", "endpoint", "ml.internal.example:19497", "labels", "person", "model-sha256", PIN,
                "allow-plaintext-remote", "true")));
        for (String local : List.of("127.0.0.1:19497", "localhost:19497", "[::1]:19497", "dns:///127.0.0.2:1")) {
            assertTrue(Tier2Settings.loopback(local), local);
        }
        for (String remote : List.of("10.0.0.5:19497", "ml:19497", "127.example.com:1", "[2001:db8::1]:19497")) {
            assertFalse(Tier2Settings.loopback(remote), remote);
        }
    }

    @Test
    void noAdminOverrideRowSetsATier2Key() {
        for (String key : List.of("suci.extract.tier2.endpoint", "suci.extract.tier2.model-sha256", "suci.extract.tier2.allow-plaintext-remote",
                "suci.extract.tier2.enabled-under")) {
            String refusal = OverrideRows.refusal(key);
            assertNotNull(refusal, key);
            assertEquals(key + " cannot be changed in Admin: it is a launch setting (the settings files, the environment or an argument)", refusal);
        }
    }
}
