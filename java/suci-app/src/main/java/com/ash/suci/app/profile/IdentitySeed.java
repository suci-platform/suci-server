// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.profile;

import com.ash.suci.app.oidc.OidcSettings;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.identity.Identities;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * At start (as Drishti's seed admin and {@code ProductionAccountsCheck}): outside production, creates the first administrator when no account
 * has a password ({@code suci-dev-admin} / {@code suci-dev-admin123} unless configured); under production, refuses to start while sign-in is
 * off or that account still signs in with its published password, and warns when fewer than two people hold system-admin.
 */
@Component
public class IdentitySeed {

    private static final Logger LOG = LoggerFactory.getLogger(IdentitySeed.class);

    public IdentitySeed(Environment env, Identities identities, SuciConfig config, AccessControl access, OidcSettings oidc) {
        if (ProductionProfile.production(env)) {
            List<String> refusals = new ArrayList<>();
            if (!config.auth().enabled()) {
                refusals.add("sign-in is off (suci.auth.enabled=false). Fix: remove it; production always signs in");
            }
            if (identities.signsInWith(ProductionProfile.BUILT_IN_ADMIN, ProductionProfile.PUBLISHED_PASSWORD)) {
                refusals.add("the account '" + ProductionProfile.BUILT_IN_ADMIN + "' still signs in with its published password. "
                        + "Fix: change its password or disable it, then start under production");
            }
            if (oidc.enabled() && !oidc.requireMfa()) {
                refusals.add("sign-in with the provider does not require multi-factor sign-in (suci.auth.oidc.require-mfa=false). Fix: remove it");
            }
            if (oidc.enabled() && !oidc.issuer().startsWith("https://")) {
                refusals.add("the provider's issuer is not https (suci.auth.oidc.issuer)");
            }
            if (!refusals.isEmpty()) {
                throw new IllegalStateException(ProductionProfile.message(refusals));
            }
            var admins = access.holders("system-admin", AsOf.valid(Instant.now()));
            if (admins.size() < 2) {          // system-admin holds every right: one person alone is a single point of trust
                LOG.warn("Production has {} system administrator(s) {}: name at least two, so that no one person holds every right alone "
                        + "and four-eyes approvals always have a second person", admins.size(), admins);
            }
            return;
        }
        if (!Boolean.parseBoolean(env.getProperty("suci.identity.seed-admin", "true"))) {
            return;
        }
        String user = env.getProperty("suci.identity.seed-username", ProductionProfile.BUILT_IN_ADMIN);
        String password = env.getProperty("suci.identity.seed-password", ProductionProfile.PUBLISHED_PASSWORD);
        List<String> roles = Arrays.stream(env.getProperty("suci.identity.seed-roles", "system-admin").split(",")).map(String::strip)
                .filter(r -> !r.isEmpty()).toList();
        if (identities.seedIfEmpty(user, env.getProperty("suci.identity.seed-display-name", "Sūci dev admin"), password, roles)) {
            if (ProductionProfile.PUBLISHED_PASSWORD.equals(password)) {
                LOG.warn("Created development admin '{}' with the published password. Change it before any shared use.", user);
            } else {
                LOG.info("Created the first administrator '{}' with the password from the configuration (suci.identity.seed-password)", user);
            }
        }
    }
}
