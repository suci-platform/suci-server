// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.identity;

import java.util.List;

/**
 * A person (or agent) as the server describes them now: what the console shows and what decides its menus. {@code admin} and
 * {@code powers} are the server's decision, never worked out by the console (as in Drishti: the console draws by the server's answer,
 * the server enforces on every call). {@code powers}: the RBAC permissions held anywhere (e.g. {@code content.read}, {@code acl.manage}).
 */
public record UserProfile(String username, String displayName, String kind, List<String> roles, List<String> powers, boolean admin,
                          boolean mustChangePassword) {

    public UserProfile {
        roles = List.copyOf(roles);
        powers = List.copyOf(powers);
    }
}
