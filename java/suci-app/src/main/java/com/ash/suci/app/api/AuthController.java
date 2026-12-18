// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.identity.Identities;
import com.ash.suci.core.identity.UserProfile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Verifies a sign-in for the console (its service identity): the console never sees a password hash (as Drishti's). */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    public record Login(String username, String password) {
    }

    private final Identities identities;
    private final Entitlements entitlements;

    public AuthController(Identities identities, Entitlements entitlements) {
        this.identities = identities;
        this.entitlements = entitlements;
    }

    /** The user as they are now when the password is right; 401 otherwise, without saying whether the user exists. */
    @PostMapping("/login")
    public UserProfile login(@RequestBody Login req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        entitlements.requireService(p);
        if (req == null || req.username() == null || req.password() == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "username and password are required");
        }
        return identities.verify(req.username(), req.password())
                .orElseThrow(() -> new SuciException(ErrorCode.UNAUTHENTICATED, "the name or the password is wrong"));
    }
}
