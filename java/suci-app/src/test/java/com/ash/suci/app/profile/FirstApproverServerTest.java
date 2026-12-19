// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgIdentities;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * A fresh install, started outside production with the maker-checker switch at its default (on): it seeds the first administrator and the
 * first approver, and the approver can approve what the administrator proposes, so the first grant is never stuck.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class FirstApproverServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-xyz";
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;
    static HikariDataSource ds;

    @org.junit.jupiter.api.AfterAll
    static void cleanUp() throws Exception {
        if (ds != null) {
            ds.close();
        }
        if (testHome != null && java.nio.file.Files.exists(testHome)) {
            try (var all = java.nio.file.Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    java.nio.file.Files.deleteIfExists(f);
                }
            }
        }
    }

    @Autowired
    MockMvc mvc;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_fa_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed");
        new PgDirectory(ds).add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        new PgAccessControl(ds).addPrincipal("newbie", PrincipalKind.USER, "A new joiner");      // no account is seeded here: only a person to grant to
        registry.add("suci.node.id", () -> "fa-1");
        registry.add("suci.node.address", () -> "http://localhost:19497");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-fa-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            } catch (Exception ignored) {
                // a throwaway database on a test server
            }
        }));
    }

    static String token(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aFreshStartSeedsTheAdministratorAndTheFirstApproverWithTheirRoles() {
        var ids = new PgIdentities(ds);
        assertEquals(List.of("system-admin"), ids.verify("suci-dev-admin", "suci-dev-admin123").orElseThrow().roles());
        assertEquals(List.of("compliance-officer"), ids.verify("suci-dev-approver", "suci-dev-approver123").orElseThrow().roles());
        var ac = new PgAccessControl(ds);
        var now = AsOf.valid(Instant.now());
        assertTrue(ac.installationPermissions("suci-dev-approver", now).contains("change.approve"), "installation-wide, so it covers every node");
        assertFalse(ac.installationPermissions("suci-dev-approver", now).contains("role.assign"), "an approver is not a second administrator");
    }

    @Test
    void theApproverApprovesWhatTheAdministratorProposesThroughTheRealFlow() throws Exception {
        String body = mvc.perform(post("/api/v1/admin/roles/assignments").header("Authorization", token("suci-dev-admin")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"principal\":\"newbie\",\"role\":\"reader\",\"scope\":\"o=Bank\",\"reason\":\"first day on the Bank\"}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.state").value("PROPOSED")).andReturn().getResponse().getContentAsString();
        String id = json.readTree(body).get("changeId").asText();
        var ac = new PgAccessControl(ds);
        assertFalse(ac.rolesAt("newbie", CallNumber.parse("o=Bank"), AsOf.now()).contains("reader"), "nothing before approval");

        mvc.perform(post("/api/v1/admin/changes/" + id + "/approve").header("Authorization", token("suci-dev-admin")))
                .andExpect(status().isForbidden());                                                  // the proposer may not approve their own
        mvc.perform(post("/api/v1/admin/changes/" + id + "/approve").header("Authorization", token("suci-dev-approver")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("APPLIED")).andExpect(jsonPath("$.decidedBy").value("suci-dev-approver"));
        assertTrue(ac.rolesAt("newbie", CallNumber.parse("o=Bank"), AsOf.now()).contains("reader"));
    }
}
