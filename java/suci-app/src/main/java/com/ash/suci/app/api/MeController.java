// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.identity.UserProfile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The person a request acts for, as the server knows them now. */
@RestController
@RequestMapping("/api/v1/me")
public class MeController {

    private final Authority authority;
    private final Entitlements entitlements;

    public MeController(Authority authority, Entitlements entitlements) {
        this.authority = authority;
        this.entitlements = entitlements;
    }

    /** As the server knows them now; with sign-in off, the development stand-in holds every power (as on Drishti's server). */
    @GetMapping
    public UserProfile me(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return authority.profile(entitlements.requireUser(p));
    }
}
