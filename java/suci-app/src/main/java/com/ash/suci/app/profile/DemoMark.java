// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.profile;

import java.util.List;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * The demo mark (S18 contract §0): {@code suci.demo}, off by default. On, the console shows "Demo data" on every page and in every export,
 * {@code /health} says so, and the passwords the pilot kit made for its demo people sign in. The production profile refuses to start with it
 * on, so demo data and demo sign-ins never run on an installation that is not marked demo.
 */
@Component
public class DemoMark {

    public static final String PROPERTY = "suci.demo";
    /** The words the console shows on every page and every export while the mark is on. */
    public static final String LABEL = "Demo data";

    private final boolean on, signIns;

    public DemoMark(Environment env) {
        this.on = on(env);
        this.signIns = demoSignIns(env);
        String refusal = refusal(env);
        if (refusal != null) {
            throw new IllegalStateException(ProductionProfile.message(List.of(refusal)));
        }
    }

    public static boolean on(Environment env) {
        return Boolean.parseBoolean(env.getProperty(PROPERTY, "false").strip());
    }

    /**
     * Whether the demo people's passwords sign in: only under the mark, never under production, and never on an installation that signs in
     * through an OpenID Connect provider (Entra ID is not part of the pilot; such an installation refuses the demo accounts).
     */
    public static boolean demoSignIns(Environment env) {
        return on(env) && !ProductionProfile.production(env) && !Boolean.parseBoolean(env.getProperty("suci.auth.oidc.enabled", "false").strip());
    }

    /** Why the production profile refuses this start over the demo mark, or null. */
    static String refusal(Environment env) {
        return ProductionProfile.production(env) && on(env)
                ? "the demo mark is on (" + PROPERTY + "=true), and production never runs demo data or demo sign-ins. Fix: remove it"
                : null;
    }

    public boolean on() {
        return on;
    }

    /** {@link #demoSignIns(Environment)} for this start. */
    public boolean signIns() {
        return signIns;
    }
}
