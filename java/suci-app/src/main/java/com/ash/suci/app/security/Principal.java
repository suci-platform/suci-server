// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.security;

import java.util.List;

/** Who a request acts for, set by {@link TokenFilter} (as Drishti's {@code Principal}): a person, or the console itself ({@code service}). */
public record Principal(String user, List<String> roles) {

    public static final String ATTRIBUTE = "suci.principal";

    public Principal {
        roles = List.copyOf(roles);
    }

    public boolean isService() {
        return roles.contains("service");
    }
}
