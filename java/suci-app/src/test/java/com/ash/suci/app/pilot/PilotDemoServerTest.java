// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.pilot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.app.profile.ProductionProfile;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgIdentities;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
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
 * S18 §0 and §2 on a server under the demo mark: health and the shell say so, the tour is in the sitemap, an administrator makes a demo
 * person's password once and it signs in, the sign-in page's list names people and roles and no password, the published passwords answer
 * nothing, and the same password does not sign in on a store without the mark.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class PilotDemoServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-pilot";
    static final String ADMIN_PASSWORD = "kit-made-" + UUID.randomUUID();
    static final String APPROVER_PASSWORD = "kit-made-" + UUID.randomUUID();
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;
    static HikariDataSource ds;

    @Autowired
    MockMvc mvc;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_s18demo_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed");
        new PgDirectory(ds).add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        PgAccessControl ac = new PgAccessControl(ds);
        ac.addPrincipal("priya", PrincipalKind.USER, "Priya");
        ac.assignRole("priya", "reader", CallNumber.parse("o=Bank"), Instant.now().minusSeconds(60), "setup");
        ac.addPrincipal("gone", PrincipalKind.USER, "Someone who left");
        ac.addPrincipal("bot", PrincipalKind.AGENT, "An agent");
        registry.add("suci.node.id", () -> "s18-demo-1");
        registry.add("suci.node.address", () -> "http://localhost:19498");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-s18-demo-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.demo", () -> "true");
        // as the pilot kit starts it: the first accounts get the kit's random passwords, never the published ones
        registry.add("suci.identity.seed-password", () -> ADMIN_PASSWORD);
        registry.add("suci.identity.seed-approver-password", () -> APPROVER_PASSWORD);
        Runtime.getRuntime().addShutdownHook(new Thread(PilotDemoServerTest::drop));
    }

    static void drop() {
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        } catch (Exception ignored) {
            // a throwaway database on a test server
        }
    }

    @AfterAll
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

    static String token(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    static String service() {
        return "Bearer " + Tokens.mint("console", List.of("service"), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void healthAndTheShellSayDemoAndTheTourIsInTheSitemap() throws Exception {
        mvc.perform(get("/api/v1/health/live")).andExpect(status().isOk()).andExpect(jsonPath("$.demo").value(true));
        mvc.perform(get("/api/v1/health/ready")).andExpect(jsonPath("$.demo").value(true)).andExpect(jsonPath("$.demoLabel").value("Demo data"));
        JsonNode shell = json.readTree(mvc.perform(get("/api/v1/shell").header("Authorization", token("priya"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertTrue(shell.path("demo").asBoolean());
        assertEquals("Demo data", shell.path("demoLabel").asText());
        assertTrue(shell.toString().contains("\"/tour\""), "the tour is in the reader's menus under the mark: " + shell);
    }

    @Test
    void noAccountAnswersToAPublishedPassword() {
        PgIdentities ids = new PgIdentities(ds, true);
        assertFalse(ids.signsInWith(ProductionProfile.BUILT_IN_ADMIN, ProductionProfile.PUBLISHED_PASSWORD));
        assertFalse(ids.signsInWith(ProductionProfile.BUILT_IN_APPROVER, ProductionProfile.PUBLISHED_APPROVER_PASSWORD));
        assertTrue(ids.signsInWith(ProductionProfile.BUILT_IN_ADMIN, ADMIN_PASSWORD), "the kit's own password for the first administrator");
    }

    @Test
    void anAdministratorMakesADemoPasswordOnceAndItSignsInOnlyUnderTheMark() throws Exception {
        String body = mvc.perform(post("/api/v1/admin/people/priya/demo-password").header("Authorization", token(ProductionProfile.BUILT_IN_ADMIN)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String password = json.readTree(body).path("password").asText();
        assertEquals(24, password.length());
        mvc.perform(post("/api/v1/auth/login").header("Authorization", service()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("username", "priya", "password", password))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.username").value("priya"));
        assertFalse(new PgIdentities(ds, false).signsInWith("priya", password), "without the mark a demo password is not there");
        // the password is in no audit line
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM audit_log WHERE action = 'principal.demo-password' AND target = 'priya'")) {
            rs.next();
            assertEquals(1, rs.getInt(1));
        }
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM audit_log WHERE coalesce(detail::text, '') || coalesce(target, '') LIKE '%" + password + "%'")) {
            rs.next();
            assertEquals(0, rs.getInt(1));
        }
        // the sign-in page's list: names and roles, never a password
        String people = mvc.perform(get("/api/v1/auth/demo-people").header("Authorization", service())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertTrue(people.contains("\"priya\"") && people.contains("reader"), people);
        assertFalse(people.contains(password) || people.toLowerCase(java.util.Locale.ROOT).contains("password"), people);
        // any later ordinary password change takes the demo mark away
        new PgIdentities(ds, true).setPassword("priya", "an-ordinary-one-0123", false);
        assertTrue(new PgIdentities(ds, false).signsInWith("priya", "an-ordinary-one-0123"));
    }

    @Test
    void theDemoDoorsRefuseReadersAgentsAndPeopleWhoAreNotThere() throws Exception {
        mvc.perform(post("/api/v1/admin/people/gone/demo-password").header("Authorization", token("priya"))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/people/bot/demo-password").header("Authorization", token(ProductionProfile.BUILT_IN_ADMIN)))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/admin/people/nobody/demo-password").header("Authorization", token(ProductionProfile.BUILT_IN_ADMIN)))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/auth/demo-people").header("Authorization", token("priya"))).andExpect(status().isForbidden());
        // the refusal of someone without role.assign is audited DENIED (S18 review, non-blocking 12)
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM audit_log WHERE action = 'principal.demo-password' AND principal_id = 'priya' "
                     + "AND target = 'gone' AND outcome = 'DENIED'")) {
            rs.next();
            assertEquals(1, rs.getInt(1));
        }
    }

    /** S18 review B2: the door takes no Idempotency-Key, so no stored reply ever holds a password in clear. */
    @Test
    void theDemoPasswordDoorTakesNoIdempotencyKeyAndNoReplyIsKept() throws Exception {
        String body = mvc.perform(post("/api/v1/admin/people/marc/demo-password").header("Authorization", token(ProductionProfile.BUILT_IN_ADMIN))
                .header("Idempotency-Key", "demo-password-once")).andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertTrue(body.contains("a demo password is made once and never kept, so this request takes no Idempotency-Key"), body);
        assertFalse(body.contains("\"password\""), body);
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM idempotency_keys WHERE row_to_json(idempotency_keys)::text ILIKE '%\"password\"%'")) {
            rs.next();
            assertEquals(0, rs.getInt(1), "no stored reply holds a password");
        }
    }
}
