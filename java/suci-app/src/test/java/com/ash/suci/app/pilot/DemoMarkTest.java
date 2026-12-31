// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.pilot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.profile.DemoMark;
import com.ash.suci.app.security.Principal;
import com.ash.suci.app.shell.Sitemap;
import com.ash.suci.core.identity.UserProfile;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** S18 §0: the demo mark is off by default, production refuses it with one sentence, and without it the tour and the pilot's doors are not there. */
class DemoMarkTest {

    @Test
    void offByDefaultAndProductionRefusesItWithOneSentence() {
        assertFalse(new DemoMark(new MockEnvironment()).on());
        MockEnvironment prod = new MockEnvironment().withProperty("suci.profile", "production").withProperty("suci.demo", "true");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new DemoMark(prod));
        assertTrue(e.getMessage().contains("the demo mark is on (suci.demo=true)"), e.getMessage());
        assertEquals(2, e.getMessage().split("\n").length, "the profile's heading and one sentence: " + e.getMessage());
        assertTrue(new DemoMark(new MockEnvironment().withProperty("suci.demo", "true")).signIns());
        assertFalse(DemoMark.demoSignIns(new MockEnvironment().withProperty("suci.demo", "true").withProperty("suci.auth.oidc.enabled", "true")),
                "an installation that signs in through a provider refuses the demo accounts");
        assertFalse(DemoMark.demoSignIns(new MockEnvironment()));
    }

    @Test
    void withoutTheMarkTheTourIsNotInTheSitemapAndTheShellCarriesNoLabel() throws Exception {
        UserProfile reader = new UserProfile("priya", "Priya", "USER", List.of("reader"), List.of("content.read"), false, false);
        var off = new Sitemap(new DemoMark(new MockEnvironment())).modelFor(reader);
        assertFalse(off.demo());
        assertNull(off.demoLabel());
        assertFalse(off.toString().contains("/tour"), off.toString());
        var on = new Sitemap(new DemoMark(new MockEnvironment().withProperty("suci.demo", "true"))).modelFor(reader);
        assertTrue(on.demo());
        assertTrue(on.toString().contains("/tour"));
    }

    @Test
    void withoutTheMarkThePilotDoorsAnswerNotFound() {
        PilotController c = new PilotController(new DemoMark(new MockEnvironment()), null, null, null, null);
        Principal admin = new Principal("suci-dev-admin", List.of());
        SuciException e = assertThrows(SuciException.class, () -> c.demoPassword("priya", admin, null));
        assertEquals(404, e.errorCode().httpStatus());
        assertThrows(SuciException.class, () -> c.demoPeople(new Principal("console", List.of("service"))));
    }
}
