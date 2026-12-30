// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Review B3: the health answer anyone may read says only the hosted embedder's path and residency. Its host, model and last failure (which
 * appears only while passages are embedded, so would show a hidden burst of publishing) are for administrators.
 */
class EmbedStatusTest {

    @Test
    void theHealthAnswerKeepsOnlyPathAndResidencyAndAdministratorsSeeTheRest() {
        EmbedStatus s = new EmbedStatus("in-server");
        s.hosted(Map.of("path", "hosted", "residency", "bank-cloud", "host", "gw.bank.example", "model", "gw-1024", "identitySha256", "a".repeat(64)));
        s.hostedFailed("The hosted embedder at gw.bank.example asked to wait (429).");
        @SuppressWarnings("unchecked")
        Map<String, Object> seen = (Map<String, Object>) s.report().get("hosted");
        assertEquals(Map.of("path", "hosted", "residency", "bank-cloud"), seen);
        String everything = s.report().toString();
        for (String hidden : new String[] {"gw.bank.example", "gw-1024", "problem", "429", "keptInside"}) {
            assertFalse(everything.contains(hidden), hidden + " in the public answer: " + everything);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> admin = (Map<String, Object>) s.administrators().get("hosted");
        assertEquals("gw.bank.example", admin.get("host"));
        assertEquals("gw-1024", admin.get("model"));
        assertTrue(admin.containsKey("problem") && admin.containsKey("problemAt"));
        assertTrue(s.administrators().containsKey("keptInside"));
    }
}
