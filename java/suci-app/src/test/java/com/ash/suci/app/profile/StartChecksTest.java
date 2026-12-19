// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.profile;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Temporary space at start (Sprint 9 gate re-check): production refuses a role with no temp_file_limit unless told to accept it. */
class StartChecksTest {

    @Test
    void productionRefusesNoTemporarySpaceCeilingUnlessAllowed() {
        MockEnvironment production = new MockEnvironment().withProperty("suci.profile", "production");
        String why = StartChecks.refusal(production, "-1");
        assertNotNull(why);
        assertTrue(why.contains(StartChecks.ALLOW_UNLIMITED_TEMP), why);
        assertNull(StartChecks.refusal(production, "2097152kB"), "a ceiling is what production asks for");
        assertNull(StartChecks.refusal(production.withProperty(StartChecks.ALLOW_UNLIMITED_TEMP, "true"), "-1"), "accepted on purpose: a warning");
    }

    @Test
    void outsideProductionNoCeilingIsOnlyAWarning() {
        assertNull(StartChecks.refusal(new MockEnvironment(), "-1"));
        assertNull(StartChecks.refusal(new MockEnvironment().withProperty("suci.profile", "production"), null), "unreadable: not a refusal");
    }
}
