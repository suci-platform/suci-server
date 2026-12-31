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
import java.util.Set;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * At start (as Drishti's seed admin and {@code ProductionAccountsCheck}): outside production, creates the first administrator and the first approver when no
 * account has a password ({@code suci-dev-admin} / {@code suci-dev-admin123}, {@code suci-dev-approver} / {@code suci-dev-approver123} unless configured); under production, refuses to start while sign-in is
 * off or either account still signs in with its published password, and warns when fewer than two people hold system-admin or can approve changes.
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
            // every account a first start created, under whatever name it was configured with, against both published passwords
            Set<String> seeded = new TreeSet<>(identities.seededUsernames());
            seeded.add(ProductionProfile.BUILT_IN_ADMIN);
            seeded.add(ProductionProfile.BUILT_IN_APPROVER);
            for (String name : seeded) {
                if (identities.signsInWith(name, ProductionProfile.PUBLISHED_PASSWORD)
                        || identities.signsInWith(name, ProductionProfile.PUBLISHED_APPROVER_PASSWORD)) {
                    refusals.add("the account '" + name + "' still signs in with a published password. "
                            + "Fix: change its password or disable it, then start under production");
                }
            }
            if (!identities.demoUsernames().isEmpty()) {       // S18 review B1: demo sign-ins on this database
                refusals.add("this database holds demo sign-ins, and production never runs demo data. Fix: use a fresh database");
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
            var now = AsOf.valid(Instant.now());
            Set<String> approvers = new TreeSet<>();            // the roles that carry change.approve; installation-wide is what a grant anywhere needs
            for (String role : List.of("compliance-officer", "system-admin")) {
                for (String who : access.holders(role, now)) {
                    if (access.installationPermissions(who, now).contains("change.approve")) {
                        approvers.add(who);
                    }
                }
            }
            if (approvers.size() < 2) {
                LOG.warn("Production has {} active person(s) {} who can approve a change anywhere (change.approve over the whole installation): name at "
                        + "least two, because an approval needs a second person who is neither the proposer nor the subject", approvers.size(), approvers);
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
        List<Identities.SeedAccount> accounts = new ArrayList<>();
        accounts.add(new Identities.SeedAccount(user, env.getProperty("suci.identity.seed-display-name", "Sūci dev admin"), password, roles));
        // An approval needs a second person, so a lone administrator could propose grants that no one can ever approve: seed a first approver with it.
        if (Boolean.parseBoolean(env.getProperty("suci.identity.seed-approver", "true"))) {
            String approver = env.getProperty("suci.identity.seed-approver-username", ProductionProfile.BUILT_IN_APPROVER);
            List<String> approverRoles = Arrays.stream(env.getProperty("suci.identity.seed-approver-roles", "compliance-officer").split(","))
                    .map(String::strip).filter(r -> !r.isEmpty()).toList();
            if (approver.equals(user) || approverRoles.isEmpty()) {
                LOG.warn("Not creating a first approver: it needs its own username (not '{}') and at least one role", user);
            } else {
                accounts.add(new Identities.SeedAccount(approver, env.getProperty("suci.identity.seed-approver-display-name", "Sūci dev approver"),
                        env.getProperty("suci.identity.seed-approver-password", ProductionProfile.PUBLISHED_APPROVER_PASSWORD), approverRoles));
            }
        }
        if (identities.seedAccountsIfEmpty(accounts)) {
            for (Identities.SeedAccount a : accounts) {
                boolean published = ProductionProfile.PUBLISHED_PASSWORD.equals(a.password())
                        || ProductionProfile.PUBLISHED_APPROVER_PASSWORD.equals(a.password());
                if (published) {
                    LOG.warn("Created development account '{}' ({}) with the published password. Change it before any shared use.", a.username(), a.roles());
                } else {
                    LOG.info("Created the first account '{}' ({}) with the password from the configuration", a.username(), a.roles());
                }
            }
        }
    }
}
