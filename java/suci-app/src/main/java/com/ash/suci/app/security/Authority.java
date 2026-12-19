// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.security;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.identity.Identities;
import com.ash.suci.core.identity.UserProfile;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * What a person may do at a node, now: the RBAC permissions their roles give over it. The development user (sign-in off) holds everything.
 * A power "somewhere" (the profile's powers) decides menus; this decides each action, at its node.
 */
@Component
public class Authority {

    private final AccessControl access;
    private final Identities identities;
    private final boolean signInOff;

    public Authority(AccessControl access, Identities identities, SuciConfig config) {
        this.access = access;
        this.identities = identities;
        this.signInOff = !config.auth().enabled();
    }

    /** The stand-in for every call while sign-in is off (development only). With sign-in on, that name is an ordinary account. */
    public boolean standIn(String user) {
        return signInOff && TokenFilter.DEV_USER.equals(user);
    }

    public UserProfile profile(String user) {
        if (standIn(user)) {
            return new UserProfile(user, "Development admin", "USER", List.of("*"), List.of("*"), true, false);
        }
        return identities.profile(user).orElseThrow(() -> new SuciException(ErrorCode.UNAUTHENTICATED, "session ended: sign in again"));
    }

    /**
     * Holds {@code permission} over {@code node}; for null, over the whole installation (a role assigned there, not at one Library): a
     * system-admin of one Library may not grant platform roles.
     */
    public boolean holds(String user, String permission, CallNumber node) {
        var powers = profile(user).powers();
        if (powers.contains("*")) {
            return true;
        }
        return node == null ? access.installationPermissions(user, now()).contains(permission) : access.permissionsAt(user, node, now()).contains(permission);
    }

    public void require(String user, String permission, CallNumber node) {
        if (!holds(user, permission, node)) {
            throw new SuciException(ErrorCode.FORBIDDEN, "this needs " + permission + (node == null ? " over the installation" : " over " + node));
        }
    }

    public Set<String> rolesAt(String user, CallNumber node) {
        return standIn(user) ? Set.of() : access.rolesAt(user, node, now());
    }

    public static AsOf now() {
        return AsOf.valid(Instant.now());
    }
}
