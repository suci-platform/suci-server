// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.profile;

import java.util.List;
import org.springframework.core.env.Environment;

/** The production profile (as Drishti's {@code ProductionProfile}): {@code suci.profile=production}; blank is development. */
public final class ProductionProfile {

    public static final String PROPERTY = "suci.profile";
    public static final String BUILT_IN_ADMIN = "suci-dev-admin";
    public static final String PUBLISHED_PASSWORD = "suci-dev-admin123";
    public static final String BUILT_IN_APPROVER = "suci-dev-approver";
    public static final String PUBLISHED_APPROVER_PASSWORD = "suci-dev-approver123";

    private ProductionProfile() {
    }

    public static boolean production(Environment env) {
        return "production".equalsIgnoreCase(env.getProperty(PROPERTY, "").strip());
    }

    public static String message(List<String> refusals) {
        return "the production profile refuses to start:\n  - " + String.join("\n  - ", refusals);
    }
}
