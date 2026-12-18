// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.identity.AuthSession;
import com.ash.suci.core.identity.Identities;
import com.ash.suci.core.identity.UserProfile;
import java.time.Duration;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Sign-in sessions, kept by the server and shared by every console instance (as Drishti's {@code SessionController}): open after a
 * verified sign-in, checked on later requests (the user as they are now), ended at sign-out everywhere at once.
 */
@RestController
@RequestMapping("/api/v1/auth/sessions")
public class SessionController {

    /** @param seconds how long the session lasts (the console's cookie lifetime); at most {@code auth.session-hours} */
    public record NewSession(String username, Long seconds) {
    }

    /** @param admin the server's decision; the console draws its Admin pages by it, never by a role name of its own */
    public record SessionView(String id, Instant expiresAt, UserProfile user, boolean admin) {
    }

    private final Identities identities;
    private final Entitlements entitlements;
    private final Duration longest;

    public SessionController(Identities identities, Entitlements entitlements, SuciConfig config) {
        this.identities = identities;
        this.entitlements = entitlements;
        this.longest = Duration.ofHours(config.auth().sessionHours());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public SessionView open(@RequestBody NewSession req, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        entitlements.requireService(p);
        UserProfile u = identities.profile(req.username())
                .orElseThrow(() -> new SuciException(ErrorCode.FORBIDDEN, "the account '" + req.username() + "' may not sign in"));
        Duration length = req.seconds() == null ? longest : Duration.ofSeconds(Math.min(req.seconds(), longest.toSeconds()));
        AuthSession s = identities.openSession(u.username(), length);
        return new SessionView(s.id(), s.expiresAt(), u, u.admin());
    }

    /** The session and its user as they are now; 401 when it has ended, expired, or its user was deactivated. */
    @GetMapping("/{id}")
    public SessionView check(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        entitlements.requireService(p);
        AuthSession s = identities.session(id).orElseThrow(SessionController::ended);
        UserProfile u = identities.profile(s.username()).orElseThrow(SessionController::ended);
        return new SessionView(null, s.expiresAt(), u, u.admin());
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void end(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        entitlements.requireService(p);
        identities.endSession(id);
    }

    private static SuciException ended() {
        return new SuciException(ErrorCode.UNAUTHENTICATED, "session ended: sign in again");
    }
}
