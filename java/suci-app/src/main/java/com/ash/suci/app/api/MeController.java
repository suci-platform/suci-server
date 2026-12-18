// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.app.security.TokenFilter;
import com.ash.suci.core.identity.Identities;
import com.ash.suci.core.identity.UserProfile;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The person a request acts for, as the server knows them now. */
@RestController
@RequestMapping("/api/v1/me")
public class MeController {

    private final Identities identities;
    private final Entitlements entitlements;

    public MeController(Identities identities, Entitlements entitlements) {
        this.identities = identities;
        this.entitlements = entitlements;
    }

    @GetMapping
    public UserProfile me(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return profileOf(identities, entitlements.requireUser(p));
    }

    /** The development user (sign-in off) holds every power, as on Drishti's server. */
    static UserProfile profileOf(Identities identities, String user) {
        if (TokenFilter.DEV_USER.equals(user)) {
            return new UserProfile(user, "Development admin", "USER", List.of("*"), List.of("*"), true, false);
        }
        return identities.profile(user).orElseThrow(() -> new SuciException(ErrorCode.UNAUTHENTICATED, "session ended: sign in again"));
    }
}
