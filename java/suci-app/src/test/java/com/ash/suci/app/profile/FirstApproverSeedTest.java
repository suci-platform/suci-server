// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.oidc.OidcSettings;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgIdentities;
import com.ash.suci.persistence.SchemaFile;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.mock.env.MockEnvironment;

/** IdentitySeed on a fresh database of its own per test: the approver switch, and what production refuses. */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class FirstApproverSeedTest {

    String admin, user, pw, name;
    HikariDataSource ds;

    @BeforeEach
    void freshDatabase() throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_fs_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed");
    }

    @AfterEach
    void drop() throws Exception {
        ds.close();
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }

    SuciConfig config() {
        return SuciConfig.fromProperties(Map.of("node.id", "n1", "node.address", "http://n1:19497", "database.url", "jdbc:postgresql://h/d",
                "database.user", "u", "lake.root", "l", "auth.token-secret", "0123456789abcdef0123456789abcdef-x"));
    }

    IdentitySeed start(MockEnvironment env) {
        return new IdentitySeed(env, new PgIdentities(ds), config(), new PgAccessControl(ds), OidcSettings.from(env));
    }

    @Test
    void turningTheApproverOffSeedsOnlyTheAdministrator() {
        start(new MockEnvironment().withProperty("suci.identity.seed-approver", "false"));
        var ids = new PgIdentities(ds);
        assertTrue(ids.signsInWith("suci-dev-admin", "suci-dev-admin123"));
        assertFalse(ids.signsInWith("suci-dev-approver", "suci-dev-approver123"));
        assertTrue(new PgAccessControl(ds).holders("compliance-officer", com.ash.suci.core.access.AsOf.now()).isEmpty());
    }

    @Test
    void theApproverIsConfigurableAndNeverTheAdministratorsOwnName() {
        start(new MockEnvironment().withProperty("suci.identity.seed-approver-username", "second-pair").withProperty("suci.identity.seed-approver-password", "a-long-own-password")
                .withProperty("suci.identity.seed-approver-roles", "compliance-officer, auditor"));
        var ids = new PgIdentities(ds);
        assertEquals(java.util.List.of("auditor", "compliance-officer"), ids.verify("second-pair", "a-long-own-password").orElseThrow().roles());
        assertFalse(ids.signsInWith("suci-dev-approver", "suci-dev-approver123"));
    }

    @Test
    void productionRefusesWhileTheApproverSignsInWithItsPublishedPassword() {
        start(new MockEnvironment());                                             // a development start made both accounts
        var production = new MockEnvironment().withProperty("suci.profile", "production");
        var e = assertThrows(IllegalStateException.class, () -> start(production));
        assertTrue(e.getMessage().contains("'suci-dev-approver' still signs in with a published password"), e.getMessage());
        assertTrue(e.getMessage().contains("'suci-dev-admin' still signs in"), "the administrator is refused alongside: " + e.getMessage());
    }

    @Test
    void productionStartsOnceBothPublishedPasswordsAreChangedAndOnlyWarnsAboutTooFewApprovers() throws Exception {
        start(new MockEnvironment());
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("DELETE FROM principal_passwords WHERE principal_id IN ('suci-dev-admin', 'suci-dev-approver')");
        }
        start(new MockEnvironment().withProperty("suci.profile", "production"));       // refusals are the rule; fewer than two approvers is a warning
    }

    @Test
    void productionChecksEverySeededNameAgainstBothPublishedPasswordsNotOnlyTheBuiltInOnes() {
        // a first start that renamed both accounts but kept the published passwords (swapped, even): S9 gate 11
        start(new MockEnvironment().withProperty("suci.identity.seed-username", "ops-root").withProperty("suci.identity.seed-password", "suci-dev-approver123")
                .withProperty("suci.identity.seed-approver-username", "second-pair"));
        assertEquals(java.util.List.of("ops-root", "second-pair"), new PgIdentities(ds).seededUsernames(), "the seeded names are on record");
        var e = assertThrows(IllegalStateException.class, () -> start(new MockEnvironment().withProperty("suci.profile", "production")));
        assertTrue(e.getMessage().contains("'ops-root' still signs in with a published password"), e.getMessage());
        assertTrue(e.getMessage().contains("'second-pair' still signs in with a published password"), e.getMessage());
        assertFalse(e.getMessage().contains("suci-dev-admin"), "names nobody has are not reported: " + e.getMessage());
    }

    @Test
    void aDatabaseFirstStartedUnderProductionSeedsNobodyAndStarts() {
        start(new MockEnvironment().withProperty("suci.profile", "production"));
        assertEquals(java.util.List.of(), new PgIdentities(ds).seededUsernames());
        assertFalse(new PgIdentities(ds).signsInWith("suci-dev-admin", "suci-dev-admin123"), "production never creates the development accounts");
    }

    /** S18 review B1: under the demo mark the first two accounts are demo accounts, signing in only while the mark is on. */
    @Test
    void underTheDemoMarkTheFirstAccountsAreDemoAccounts() {
        MockEnvironment demo = new MockEnvironment().withProperty("suci.demo", "true").withProperty("suci.identity.seed-password", "first-admin-long-pass")
                .withProperty("suci.identity.seed-approver-password", "first-approver-long-pass");
        new IdentitySeed(demo, new PgIdentities(ds, true), config(), new PgAccessControl(ds), OidcSettings.from(demo));
        assertEquals(java.util.List.of("suci-dev-admin", "suci-dev-approver"), new PgIdentities(ds, true).demoUsernames());
        assertTrue(new PgIdentities(ds, true).verify("suci-dev-admin", "first-admin-long-pass").isPresent(), "under the mark it signs in");
        assertFalse(new PgIdentities(ds, false).verify("suci-dev-admin", "first-admin-long-pass").isPresent(), "without the mark it does not");
        assertFalse(new PgIdentities(ds, false).verify("suci-dev-approver", "first-approver-long-pass").isPresent(), "nor the approver");
    }

    /** S18 review B1: production never starts on a database holding demo sign-ins. */
    @Test
    void productionRefusesADatabaseThatHoldsDemoSignIns() {
        MockEnvironment demo = new MockEnvironment().withProperty("suci.demo", "true").withProperty("suci.identity.seed-password", "first-admin-long-pass")
                .withProperty("suci.identity.seed-approver-password", "first-approver-long-pass");
        new IdentitySeed(demo, new PgIdentities(ds, true), config(), new PgAccessControl(ds), OidcSettings.from(demo));
        var e = assertThrows(IllegalStateException.class, () -> start(new MockEnvironment().withProperty("suci.profile", "production")));
        assertTrue(e.getMessage().contains("this database holds demo sign-ins, and production never runs demo data. Fix: use a fresh database"),
                e.getMessage());
    }
}
