// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

/** The server end to end, as the console uses it: service sign-in, sessions, the shell model by powers, health and the cluster map. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class SuciServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-xyz";

    /** The lake's format for this run: Delta, or Iceberg in {@link SuciServerIcebergTest}. */
    String lakeFormat() {
        return "delta";
    }

    static String admin, name, url;
    static java.nio.file.Path lakeRoot, testHome;

    /** The test's home (its lake, keys and work files) goes when the tests are done: a build leaves nothing in the temp folder. */
    @org.junit.jupiter.api.AfterAll
    static void removeHome() throws java.io.IOException {
        if (testHome != null && java.nio.file.Files.exists(testHome)) {
            try (var all = java.nio.file.Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    java.nio.file.Files.deleteIfExists(f);
                }
            }
        }
    }
    static com.ash.suci.app.oidc.FakeIdp idp;

    @Autowired
    MockMvc mvc;
    final ObjectMapper json = new ObjectMapper();

    /** A fresh database and a suci.yaml for it, before Spring starts. */
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"), pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_app_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            CallNumber bank = CallNumber.parse("o=Bank");
            PgDirectory dir = new PgDirectory(ds);
            dir.add(bank, NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse("ou=Risk,o=Bank"), NodeType.WING, "Risk");
            dir.add(CallNumber.parse("ou=Credit,ou=Risk,o=Bank"), NodeType.STACK, "Credit");
            dir.add(CallNumber.parse("cn=Credit Policy,ou=Credit,ou=Risk,o=Bank"), NodeType.VOLUME, "Credit Policy");
            PgAccessControl ac = new PgAccessControl(ds);
            ac.addPrincipal("priya", PrincipalKind.USER, "Priya Raman");
            ac.addPrincipal("root", PrincipalKind.USER, "Platform Admin");
            ac.addPrincipal("omar", PrincipalKind.USER, "Omar Haddad");
            ac.addPrincipal("sys", PrincipalKind.USER, "System Admin");
            ac.addPrincipal("nina", PrincipalKind.USER, "Nina Wing-Admin");
            ac.addPrincipal("ted", PrincipalKind.USER, "Ted Newcomer");
            ac.addPrincipal("lib-sys", PrincipalKind.USER, "System Admin of one Library");
            ac.addPrincipal("suci-dev-admin", PrincipalKind.USER, "An account that happens to have the stand-in's name");
            for (String v : List.of("Limits Policy", "Staff File", "Shred Me", "Tampered", "Counterparty Policy", "Scanned Policy", "Twice")) {
                dir.add(CallNumber.parse("cn=" + v + ",ou=Credit,ou=Risk,o=Bank"), NodeType.VOLUME, v);
            }
            // a Library of its own for the lake audit (the tests above tamper with o=Bank on purpose)
            dir.add(CallNumber.parse("o=Vault"), NodeType.LIBRARY, "Vault");
            dir.add(CallNumber.parse("ou=Records,o=Vault"), NodeType.WING, "Records");
            dir.add(CallNumber.parse("ou=Ledgers,ou=Records,o=Vault"), NodeType.STACK, "Ledgers");
            for (String v : List.of("General Ledger", "Trade Ledger", "Cash Ledger")) {
                dir.add(CallNumber.parse("cn=" + v + ",ou=Ledgers,ou=Records,o=Vault"), NodeType.VOLUME, v);
            }
            dir.add(CallNumber.parse("ou=Archive,o=Vault"), NodeType.WING, "Archive");
            dir.add(CallNumber.parse("cn=Agent Guidance,ou=Credit,ou=Risk,o=Bank"), NodeType.VOLUME, "Agent Guidance");
            dir.add(CallNumber.parse("cn=Mover,ou=Credit,ou=Risk,o=Bank"), NodeType.VOLUME, "Mover");
            dir.add(CallNumber.parse("cn=Retry,ou=Credit,ou=Risk,o=Bank"), NodeType.VOLUME, "Retry");
            dir.add(CallNumber.parse("cn=Retry Race,ou=Credit,ou=Risk,o=Bank"), NodeType.VOLUME, "Retry Race");
            dir.add(CallNumber.parse("cn=Takeover,ou=Credit,ou=Risk,o=Bank"), NodeType.VOLUME, "Takeover");
            dir.add(CallNumber.parse("cn=Secret Ledger,ou=Ledgers,ou=Records,o=Vault"), NodeType.VOLUME, "Secret Ledger");
            ac.addPrincipal("vera", PrincipalKind.USER, "Vera Volume-Reader");
            ac.assignRole("vera", "reader", CallNumber.parse("cn=Mover,ou=Credit,ou=Risk,o=Bank"), Instant.now().minusSeconds(60), "setup");
            ac.addPrincipal("vic", PrincipalKind.USER, "Vic Vault-Admin");
            ac.assignRole("vic", "admin", CallNumber.parse("o=Vault"), Instant.now().minusSeconds(60), "setup");
            ac.addPrincipal("wes", PrincipalKind.USER, "Wes Writer");
            ac.addPrincipal("cora", PrincipalKind.USER, "Cora Curator");
            ac.addPrincipal("aud", PrincipalKind.USER, "Ada Auditor");
            ac.assignRole("wes", "writer", CallNumber.parse("ou=Credit,ou=Risk,o=Bank"), Instant.now().minusSeconds(60), "setup");
            ac.assignRole("cora", "curator", CallNumber.parse("ou=Credit,ou=Risk,o=Bank"), Instant.now().minusSeconds(60), "setup");
            // an agent reads no more than the person answerable for it (and nothing with nobody behind it): Cora sponsors it
            new com.ash.suci.persistence.PgPeople(ds).add("risk-bot", "AGENT", "Risk assistant (an AI agent)", null, "cora");
            ac.assignRole("risk-bot", "reader", CallNumber.parse("ou=Credit,ou=Risk,o=Bank"), Instant.now().minusSeconds(60), "setup");
            ac.assignRole("aud", "auditor", null, Instant.now().minusSeconds(60), "setup");
            ac.assignRole("wes", "writer", CallNumber.parse("ou=Records,o=Vault"), Instant.now().minusSeconds(60), "setup");
            ac.addPrincipal("cleo", PrincipalKind.USER, "Cleo Compliance");
            ac.assignRole("cleo", "compliance-officer", CallNumber.parse("o=Vault"), Instant.now().minusSeconds(60), "setup");
            ac.assignRole("suci-dev-admin", "reader", CallNumber.parse("ou=Risk,o=Bank"), Instant.now().minusSeconds(60), "setup");
            ac.assignRole("lib-sys", "system-admin", bank, Instant.now().minusSeconds(60), "setup");
            ac.assignRole("sys", "system-admin", null, Instant.now().minusSeconds(60), "setup");
            ac.assignRole("nina", "admin", CallNumber.parse("ou=Risk,o=Bank"), Instant.now().minusSeconds(60), "setup");
            ac.assignRole("omar", "compliance-officer", bank, Instant.now().minusSeconds(60), "setup");
            ac.assignRole("priya", "reader", bank, Instant.now().minusSeconds(60), "setup");
            ac.assignRole("root", "admin", bank, Instant.now().minusSeconds(60), "setup");
            PgIdentities ids = new PgIdentities(ds);
            ids.setPassword("priya", "priya-long-password", false);
            ids.setPassword("root", "root-long-password!", false);
            ids.setPassword("omar", "omar-long-password", false);
            for (String u : List.of("sys", "nina", "ted", "lib-sys")) {
                ids.setPassword(u, u + "-long-password", false);
            }
        }
        // the suci.* properties, as a settings file or the environment would give them
        registry.add("suci.node.id", () -> "test-1");
        // these tests pin the flows from before Sprint 9 (a grant to someone else applies at once); MakerCheckerServerTest runs with it on
        registry.add("suci.admin.maker-checker.enabled", () -> "false");
        registry.add("suci.node.address", () -> "http://localhost:19490");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-test-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        lakeRoot = home.resolve("lake");
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        idp = new com.ash.suci.app.oidc.FakeIdp();
        registry.add("suci.auth.oidc.enabled", () -> "true");
        registry.add("suci.auth.oidc.label", () -> "Test Entra ID");
        registry.add("suci.auth.oidc.issuer", () -> idp.issuer);
        registry.add("suci.auth.oidc.client-id", () -> com.ash.suci.app.oidc.FakeIdp.CLIENT);
        registry.add("suci.auth.oidc.redirect-uri", () -> "http://localhost:19480/login/oidc/callback");
        registry.add("suci.auth.oidc.subject-claim", () -> "oid");
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement()) {
            st.execute("UPDATE suci.principals SET external_id = 'aad-priya' WHERE principal_id = 'priya'");
            st.execute("INSERT INTO suci.principals (principal_id, kind, display_name, external_id) VALUES ('risk-analysts', 'GROUP', 'Risk analysts', 'g-risk')");
        }
        // dropped when the JVM ends, after Spring has stopped the server (it leaves the cluster cleanly first)
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            } catch (Exception ignored) {
                // a throwaway database on a test server
            }
        }));
    }

    static String bearer(String sub, String... roles) {
        return "Bearer " + Tokens.mint(sub, List.of(roles), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The console's service token, minted when used: a token lives 60 seconds, and this class runs for minutes, so one minted once when
     * the class loaded expired under the tests that ran last (they failed with 401 whenever the method order put them there).
     */
    static String service() {
        return bearer("console", "service");
    }

    @Test
    void healthAndTheClusterMapAreOpen() throws Exception {
        mvc.perform(get("/api/v1/health/live")).andExpect(status().isOk()).andExpect(jsonPath("$.node").value("test-1"))
                .andExpect(header().string("Suci-Node", "test-1"));
        mvc.perform(get("/api/v1/health/ready")).andExpect(status().isOk()).andExpect(jsonPath("$.schema").value("ok"));
        mvc.perform(get("/api/v1/cluster")).andExpect(status().isOk()).andExpect(header().exists("Suci-Cluster-Epoch"))
                .andExpect(jsonPath("$.members[*].node_id", hasItem("test-1")));
    }

    @Test
    void everythingElseNeedsAValidToken() throws Exception {
        mvc.perform(get("/api/v1/me")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SUC-1001"));
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer forged.token.here")).andExpect(status().isUnauthorized());
    }

    @Test
    void onlyTheConsoleMayVerifyASignIn() throws Exception {
        mvc.perform(post("/api/v1/auth/login").header("Authorization", bearer("priya")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"priya\",\"password\":\"priya-long-password\"}")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SUC-1003"));
        mvc.perform(post("/api/v1/auth/login").header("Authorization", service()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"priya\",\"password\":\"wrong-password-x\"}")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/auth/login").header("Authorization", service()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"priya\",\"password\":\"priya-long-password\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("Priya Raman")).andExpect(jsonPath("$.admin").value(false));
    }

    @Test
    void aSessionIsSharedAndEndsEverywhere() throws Exception {
        String body = mvc.perform(post("/api/v1/auth/sessions").header("Authorization", service()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"root\",\"seconds\":600}")).andExpect(status().isCreated()).andExpect(jsonPath("$.admin").value(true))
                .andReturn().getResponse().getContentAsString();
        String id = json.readTree(body).get("id").asText();
        mvc.perform(get("/api/v1/auth/sessions/" + id).header("Authorization", service())).andExpect(status().isOk())
                .andExpect(jsonPath("$.user.username").value("root"));
        mvc.perform(delete("/api/v1/auth/sessions/" + id).header("Authorization", service())).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/auth/sessions/" + id).header("Authorization", service())).andExpect(status().isUnauthorized());
    }

    @Test
    void theShellShowsEachPersonOnlyWhatTheirPowersAllow() throws Exception {
        mvc.perform(get("/api/v1/shell").header("Authorization", bearer("priya"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.menus[*].label", hasItem("Library")))
                .andExpect(jsonPath("$.menus[*].label", not(hasItem("Admin"))))
                .andExpect(jsonPath("$.menus[*].label", not(hasItem("Dock"))))
                .andExpect(jsonPath("$.tiles[*].title", hasItem("Reading Rooms")));
        mvc.perform(get("/api/v1/shell").header("Authorization", bearer("root"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.admin").value(true))
                .andExpect(jsonPath("$.menus[*].label", hasItem("Admin")))
                .andExpect(jsonPath("$.menus[*].label", not(hasItem("Library"))))    // administrators get no content access by default
                .andExpect(jsonPath("$.menus[?(@.label == 'Admin')].items[?(@.href == '/admin/roles')].planned", org.hamcrest.Matchers.contains(org.hamcrest.Matchers.nullValue())))
                .andExpect(jsonPath("$.menus[?(@.label == 'Admin')].items[?(@.href == '/admin/access')].planned", org.hamcrest.Matchers.contains(org.hamcrest.Matchers.nullValue())));
    }

    @Test
    void settingsShowTheirOriginAndNeverASecret() throws Exception {
        mvc.perform(get("/api/v1/admin/settings").header("Authorization", bearer("priya"))).andExpect(status().isForbidden());
        String body = mvc.perform(get("/api/v1/admin/settings").header("Authorization", bearer("root"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        var settings = json.readTree(body).get("settings");
        java.util.Map<String, String> value = new java.util.HashMap<>(), origin = new java.util.HashMap<>();
        settings.forEach(n -> {
            value.put(n.get("key").asText(), n.get("value").asText());
            origin.put(n.get("key").asText(), n.get("origin").asText());
        });
        org.junit.jupiter.api.Assertions.assertEquals("••••", value.get("suci.auth.token-secret"));
        org.junit.jupiter.api.Assertions.assertEquals("test-1", value.get("suci.node.id"));
        org.junit.jupiter.api.Assertions.assertEquals("application.yaml", origin.get("suci.lake.format"));
        org.junit.jupiter.api.Assertions.assertFalse(body.contains(SECRET), "no secret anywhere in the answer");
    }

    @Test
    void anAdminChangeNeedsASecondAdministrator() throws Exception {
        String body = mvc.perform(post("/api/v1/admin/settings/changes").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"key\":\"suci.cluster.heartbeat-seconds\",\"value\":\"2\",\"reason\":\"faster failover\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = json.readTree(body).get("changeId").asText();
        mvc.perform(post("/api/v1/admin/settings/changes/" + id + "/approve").header("Authorization", bearer("root")))
                .andExpect(status().isForbidden());                                    // root lacks change.approve, and proposed it
        mvc.perform(post("/api/v1/admin/settings/changes/" + id + "/approve").header("Authorization", bearer("omar")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("APPLIED"));
        mvc.perform(get("/api/v1/admin/settings").header("Authorization", bearer("root")))
                .andExpect(jsonPath("$.rows['suci.cluster.heartbeat-seconds']").value("2"));
        for (String key : new String[] {"suci.database.url", "suci.auth.enabled", "console.auth.token_secret", "spring.main.banner-mode"}) {
            mvc.perform(post("/api/v1/admin/settings/changes").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"key\":\"" + key + "\",\"value\":\"x\"}")).andExpect(status().isBadRequest());
        }
    }

    @Test
    void aRowBeatsTheFilesButNeverALaunchSetting() throws Exception {
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"), pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement()) {
            st.execute("INSERT INTO suci.admin_changes (change_id, kind, payload, proposed_by, reason, state) VALUES "
                    + "('00000000-0000-0000-0000-000000000001', 'setting.change', '{}', 'root', 't', 'APPLIED')");
            st.execute("INSERT INTO suci.config_overrides (key, value, proposed_by, approved_by, change_id) VALUES "
                    + "('suci.lake.format', 'iceberg', 'root', 'omar', '00000000-0000-0000-0000-000000000001'), "
                    + "('suci.graph.provider', 'neo4j', 'root', 'omar', '00000000-0000-0000-0000-000000000001')");
        }
        var env = new org.springframework.core.env.StandardEnvironment();
        env.getPropertySources().addLast(new org.springframework.core.env.MapPropertySource("Config resource 'class path resource [application.yaml]'",
                java.util.Map.of("suci.database.url", url, "suci.database.user", user, "suci.database.password", pw,
                        "suci.lake.format", "delta", "suci.graph.provider", "postgres")));
        System.setProperty("suci.graph.provider", "postgres-from-launch");
        try {
            new com.ash.suci.app.settings.OverrideRows(org.springframework.boot.logging.DeferredLogFactory.class.cast(
                    (org.springframework.boot.logging.DeferredLogFactory) supplier -> org.apache.commons.logging.LogFactory.getLog(SuciServerTest.class)))
                    .postProcessEnvironment(env, null);
            org.junit.jupiter.api.Assertions.assertEquals("iceberg", env.getProperty("suci.lake.format"), "the row beats application.yaml");
            org.junit.jupiter.api.Assertions.assertEquals("postgres-from-launch", env.getProperty("suci.graph.provider"), "a launch setting beats the row");
            org.junit.jupiter.api.Assertions.assertEquals("Admin override row", com.ash.suci.app.settings.SettingsOrigin.of(env, "suci.lake.format"));
        } finally {
            System.clearProperty("suci.graph.provider");
        }
    }

    static final String VOLUME = "cn=Credit Policy,ou=Credit,ou=Risk,o=Bank";

    static String grant(String principal, String role, String scope) {
        return "{\"principal\":\"" + principal + "\",\"role\":\"" + role + "\",\"scope\":" + (scope == null ? "null" : "\"" + scope + "\"")
                + ",\"reason\":\"test\"}";
    }

    @Test
    void aWingAdminGrantsNodeRolesInItsWingOnly() throws Exception {
        mvc.perform(post("/api/v1/admin/roles/assignments").header("Authorization", bearer("nina")).contentType(MediaType.APPLICATION_JSON)
                .content(grant("ted", "writer", "ou=Credit,ou=Risk,o=Bank"))).andExpect(status().isCreated());
        mvc.perform(post("/api/v1/admin/roles/assignments").header("Authorization", bearer("nina")).contentType(MediaType.APPLICATION_JSON)
                .content(grant("ted", "reader", "o=Bank"))).andExpect(status().isForbidden());                    // outside her Wing
        mvc.perform(post("/api/v1/admin/roles/assignments").header("Authorization", bearer("nina")).contentType(MediaType.APPLICATION_JSON)
                .content(grant("ted", "system-admin", null))).andExpect(status().isForbidden());                  // a platform role
        mvc.perform(post("/api/v1/admin/roles/assignments").header("Authorization", bearer("sys")).contentType(MediaType.APPLICATION_JSON)
                .content(grant("ted", "auditor", null))).andExpect(status().isCreated());                         // system-admin may
        mvc.perform(post("/api/v1/admin/roles/assignments").header("Authorization", bearer("lib-sys")).contentType(MediaType.APPLICATION_JSON)
                .content(grant("ted", "examiner", null))).andExpect(status().isForbidden());   // system-admin of one Library may not
    }

    @Test
    void aRoleForYourselfWaitsForASecondPerson() throws Exception {
        String body = mvc.perform(post("/api/v1/admin/roles/assignments").header("Authorization", bearer("nina")).contentType(MediaType.APPLICATION_JSON)
                .content(grant("nina", "reader", "ou=Risk,o=Bank"))).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.state").value("PROPOSED")).andReturn().getResponse().getContentAsString();
        String id = json.readTree(body).get("changeId").asText();
        mvc.perform(get("/api/v1/catalog/editions").param("volume", VOLUME).header("Authorization", bearer("nina"))).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/admin/roles/changes/" + id + "/approve").header("Authorization", bearer("nina"))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/roles/changes/" + id + "/approve").header("Authorization", bearer("omar"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("APPLIED"));
        mvc.perform(get("/api/v1/catalog/editions").param("volume", VOLUME).header("Authorization", bearer("nina"))).andExpect(status().isOk());
    }

    @Test
    void adminsSeeTheDirectoryNotTheContent() throws Exception {
        mvc.perform(get("/api/v1/admin/directory").param("under", "ou=Risk,o=Bank").header("Authorization", bearer("root")))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].callNumber").value("ou=Risk,o=Bank"))
                .andExpect(jsonPath("$[1].name").value("Credit")).andExpect(jsonPath("$[0].children").value(1))
                .andExpect(jsonPath("$[0].extractedMeta").doesNotExist());
        mvc.perform(get("/api/v1/admin/directory").header("Authorization", bearer("root"))).andExpect(jsonPath("$[0].name").value("Bank"));
        mvc.perform(get("/api/v1/admin/directory").param("under", "o=Bank").header("Authorization", bearer("priya"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/catalog/editions").param("volume", VOLUME).header("Authorization", bearer("root"))).andExpect(status().isNotFound());
    }

    @Test
    void aSystemAdminReadsEverythingAndEveryReadIsFlagged() throws Exception {
        mvc.perform(get("/api/v1/catalog/editions").param("volume", VOLUME).header("Authorization", bearer("priya"))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/catalog/editions").param("volume", VOLUME).header("Authorization", bearer("sys"))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/admin/audit/privileged").header("Authorization", bearer("priya"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/audit/privileged").header("Authorization", bearer("omar"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.reads[*].principal", hasItem("sys")))
                .andExpect(jsonPath("$.reads[*].principal", not(hasItem("priya"))))
                .andExpect(jsonPath("$.reads[0].target").value(VOLUME));
    }

    @Test
    void theRolesPageShowsWhoHoldsWhatAndWhy() throws Exception {
        String body = mvc.perform(get("/api/v1/admin/roles").param("at", "ou=Credit,ou=Risk,o=Bank").header("Authorization", bearer("nina")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.you.grantPlatform").value(false))
                .andExpect(jsonPath("$.roles[*].id", hasItem("writer"))).andReturn().getResponse().getContentAsString();
        var holders = json.readTree(body).get("holders");
        boolean ninaInherited = false;
        for (var h : holders) {
            ninaInherited |= h.get("principal").asText().equals("nina") && h.get("relation").asText().equals("INHERITED")
                    && h.get("scope").asText().equals("ou=Risk,o=Bank");
        }
        org.junit.jupiter.api.Assertions.assertTrue(ninaInherited, "nina's admin role reaches Credit from Risk: " + holders);
        mvc.perform(get("/api/v1/admin/roles").header("Authorization", bearer("nina"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/roles").header("Authorization", bearer("sys"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.you.grantPlatform").value(true));
    }

    @Test
    void anAssignmentEndsByWhoeverCouldGrantIt() throws Exception {
        String body = mvc.perform(post("/api/v1/admin/roles/assignments").header("Authorization", bearer("nina")).contentType(MediaType.APPLICATION_JSON)
                .content(grant("priya", "writer", "ou=Risk,o=Bank"))).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = json.readTree(body).get("assignmentId").asText();
        mvc.perform(post("/api/v1/admin/roles/assignments/" + id + "/end").header("Authorization", bearer("priya"))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/roles/assignments/" + id + "/end").header("Authorization", bearer("nina"))).andExpect(status().isOk());
        mvc.perform(post("/api/v1/admin/roles/assignments/" + id + "/end").header("Authorization", bearer("nina"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/admin/audit").header("Authorization", bearer("omar"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.lines[*].action", hasItem("role.ended")));
    }

    @Test
    void withSignInOnTheStandInsNameIsAnOrdinaryAccount() throws Exception {
        mvc.perform(get("/api/v1/me").header("Authorization", bearer("suci-dev-admin"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.roles[0]").value("reader")).andExpect(jsonPath("$.powers", not(hasItem("*"))));
        mvc.perform(get("/api/v1/admin/directory").param("under", "o=Bank").header("Authorization", bearer("suci-dev-admin")))
                .andExpect(status().isForbidden());
    }

    String oidcStart(String returnTo) throws Exception {
        String body = mvc.perform(post("/api/v1/auth/oidc/start").header("Authorization", service()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"returnTo\":\"" + returnTo + "\"}")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return body;
    }

    org.springframework.test.web.servlet.ResultActions oidcFinish(String state, String code) throws Exception {
        return mvc.perform(post("/api/v1/auth/oidc/finish").header("Authorization", service()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"state\":\"" + state + "\",\"code\":\"" + code + "\"}"));
    }

    @Test
    void signInWithTheProviderEndToEnd() throws Exception {
        mvc.perform(get("/api/v1/auth/methods").header("Authorization", service())).andExpect(jsonPath("$.oidc.label").value("Test Entra ID"));
        mvc.perform(post("/api/v1/auth/oidc/start").header("Authorization", bearer("priya"))).andExpect(status().isForbidden());   // console only

        var start = json.readTree(oidcStart("/admin/roles"));
        String code = idp.approve(start.get("authorizeUrl").asText(), java.util.Map.of("oid", "aad-priya", "amr", List.of("pwd", "mfa"),
                "groups", List.of("g-risk", "g-unknown")));
        oidcFinish(start.get("state").asText(), code).andExpect(status().isOk()).andExpect(jsonPath("$.user.username").value("priya"))
                .andExpect(jsonPath("$.returnTo").value("/admin/roles"));
        oidcFinish(start.get("state").asText(), code).andExpect(status().isUnauthorized());                  // a state works once
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"), pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement();
                var rs = st.executeQuery("SELECT count(*) FROM suci.group_members WHERE member_id = 'priya' AND group_id = 'risk-analysts' "
                        + "AND source = 'IDP_CLAIM' AND tx_to IS NULL AND valid_to IS NULL")) {
            rs.next();
            org.junit.jupiter.api.Assertions.assertEquals(1, rs.getInt(1), "the group claim made her a member");
        }

        var again = json.readTree(oidcStart("/home"));                                                          // she left the group
        oidcFinish(again.get("state").asText(), idp.approve(again.get("authorizeUrl").asText(),
                java.util.Map.of("oid", "aad-priya", "amr", List.of("mfa"), "groups", List.of()))).andExpect(status().isOk());
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement();
                var rs = st.executeQuery("SELECT count(*) FILTER (WHERE valid_to IS NULL), count(*) FILTER (WHERE valid_to IS NOT NULL) "
                        + "FROM suci.group_members WHERE member_id = 'priya' AND group_id = 'risk-analysts' AND tx_to IS NULL")) {
            rs.next();
            org.junit.jupiter.api.Assertions.assertEquals(0, rs.getInt(1), "no longer a member");
            org.junit.jupiter.api.Assertions.assertEquals(1, rs.getInt(2), "and history keeps when she was one");
        }
    }

    @Test
    void theProviderSignInRefusesWhatItShould() throws Exception {
        var a = json.readTree(oidcStart("/home"));
        oidcFinish(a.get("state").asText(), idp.approve(a.get("authorizeUrl").asText(), java.util.Map.of("oid", "aad-stranger", "amr", List.of("mfa"))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail", org.hamcrest.Matchers.containsString("not known to Sūci")));
        var b = json.readTree(oidcStart("/home"));
        oidcFinish(b.get("state").asText(), idp.approve(b.get("authorizeUrl").asText(), java.util.Map.of("oid", "aad-priya", "amr", List.of("pwd"))))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.detail", org.hamcrest.Matchers.containsString("multi-factor")));
        oidcFinish("made-up-state", "made-up-code").andExpect(status().isUnauthorized());
        var c = json.readTree(oidcStart("//evil.example/x"));
        org.junit.jupiter.api.Assertions.assertTrue(c.get("authorizeUrl").asText().startsWith(idp.issuer + "/authorize?"));
        oidcFinish(c.get("state").asText(), idp.approve(c.get("authorizeUrl").asText(), java.util.Map.of("oid", "aad-priya", "amr", List.of("mfa"))))
                .andExpect(jsonPath("$.returnTo").value("/home"));                                         // never another site
    }

    // ------------------------------------------------------------------------------------------------------------------------- Editions

    static final String CREDIT_POLICY = "cn=Credit Policy,ou=Credit,ou=Risk,o=Bank";

    @Autowired
    com.ash.suci.persistence.PgEditionKeys editionKeys;
    @Autowired
    javax.sql.DataSource shredDs;          // S17 review L13: a key.shred needs three people

    /** Uploads an Edition and waits for the Dock to finish with it: readers see an Edition only once it is published. */
    com.fasterxml.jackson.databind.JsonNode publish(String who, String volume, String text, String... params) throws Exception {
        var req = post("/api/v1/editions").param("volume", volume).header("Authorization", bearer(who)).contentType(MediaType.TEXT_PLAIN)
                .content(text.getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < params.length; i += 2) {
            req.param(params[i], params[i + 1]);
        }
        var out = json.readTree(mvc.perform(req).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        awaitAcquisition(out.get("acquisition").get("acquisitionId").asText(), who);
        return out;
    }

    String content(String who, String card, int expect) throws Exception {
        return mvc.perform(get("/api/v1/editions/" + card + "/content").header("Authorization", bearer(who))).andExpect(status().is(expect))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    com.fasterxml.jackson.databind.JsonNode verify(String who, String card) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/editions/" + card + "/verify").header("Authorization", bearer(who))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    @Test
    @LakeParity
    void anEditionIsSealedSignedStoredInTheLakeAndReadBack() throws Exception {
        var v1 = publish("wes", CREDIT_POLICY, "Credit policy, first issue: limits are approved by the committee.", "fileName", "credit-policy.txt",
                "classification", "confidential");
        org.junit.jupiter.api.Assertions.assertEquals("ENVELOPE", v1.get("protection").asText(), "encryption is REQUIRED unless a node says otherwise");
        org.junit.jupiter.api.Assertions.assertTrue(v1.get("keyId").asText().startsWith("k-"));
        org.junit.jupiter.api.Assertions.assertTrue(v1.get("lake").get("ref").asText().matches("library-[0-9a-f-]{36}/suci_editions@\\d+"), v1.toString());
        org.junit.jupiter.api.Assertions.assertEquals("CONFIDENTIAL", v1.get("classification").asText());
        org.junit.jupiter.api.Assertions.assertTrue(v1.get("graph").asText().startsWith("urn:dn:cn=Credit%20Policy,ou=Credit"), v1.get("graph").asText());
        String first = v1.get("cardId").asText();
        mvc.perform(get("/api/v1/editions/" + first + "/content").header("Authorization", bearer("priya"))).andExpect(status().isOk())
                .andExpect(header().string("Suci-Sha256", v1.get("sha256").asText()))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("credit-policy.txt")))
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith("text/plain")));
        org.junit.jupiter.api.Assertions.assertTrue(content("priya", first, 200).contains("approved by the committee"));
        var report = verify("priya", first);
        org.junit.jupiter.api.Assertions.assertEquals("VERIFIED", report.get("verdict").asText(), report.toString());
        org.junit.jupiter.api.Assertions.assertTrue(report.get("checks").toString().contains("ML-DSA-65+Ed25519"));

        var v2 = publish("wes", CREDIT_POLICY, "Credit policy, second issue.");
        org.junit.jupiter.api.Assertions.assertEquals(v1.get("version").asInt() + 1, v2.get("version").asInt());
        org.junit.jupiter.api.Assertions.assertNotEquals(v1.get("keyId").asText(), v2.get("keyId").asText(), "one data key per Edition");
        content("priya", v2.get("cardId").asText(), 200);
        content("priya", first, 404);                                  // replaced: a reader sees only the Edition in effect
        org.junit.jupiter.api.Assertions.assertTrue(content("cora", first, 200).contains("first issue"), "a curator sees every Edition");
        mvc.perform(get("/api/v1/editions").param("volume", CREDIT_POLICY).header("Authorization", bearer("priya"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].cardId", not(hasItem(first))));
        mvc.perform(get("/api/v1/editions").param("volume", CREDIT_POLICY).header("Authorization", bearer("cora"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].cardId", hasItem(first)));
        mvc.perform(get("/api/v1/admin/audit").header("Authorization", bearer("omar"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.lines[*].action", hasItem("edition.publish")));
    }

    @Test
    void onlyTheLibraryCardDecidesWhoPublishesReadsAndVerifies() throws Exception {
        mvc.perform(post("/api/v1/editions").param("volume", CREDIT_POLICY).header("Authorization", bearer("priya")).content("x"))
                .andExpect(status().isForbidden());                     // a reader adds nothing
        mvc.perform(post("/api/v1/editions").param("volume", "ou=Credit,ou=Risk,o=Bank").header("Authorization", bearer("wes")).content("x"))
                .andExpect(status().isNotFound());                      // Editions belong to Volumes
        String card = publish("wes", "cn=Limits Policy,ou=Credit,ou=Risk,o=Bank", "Limits.").get("cardId").asText();
        content("ted", card, 404);                                      // no card: it does not exist for them
        content("nina", card, 404);                                     // an admin manages the Wing, reads nothing
        content("aud", card, 404);
        var audited = verify("aud", card);                              // an auditor checks without opening
        org.junit.jupiter.api.Assertions.assertEquals("VERIFIED_WITHOUT_OPENING", audited.get("verdict").asText(), audited.toString());
        org.junit.jupiter.api.Assertions.assertFalse(audited.get("checks").toString().contains("\"content\""));
        mvc.perform(get("/api/v1/editions/" + card + "/verify").header("Authorization", bearer("ted"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/editions/not-a-card/content").header("Authorization", bearer("priya"))).andExpect(status().isNotFound());
    }

    @Test
    void tamperingInTheCatalogueIsCaughtAndNeverServed() throws Exception {
        var e = publish("wes", "cn=Tampered,ou=Credit,ou=Risk,o=Bank", "The true text.");
        String card = e.get("cardId").asText();
        try (Connection c = DriverManager.getConnection(url, System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"),
                System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "")); Statement st = c.createStatement()) {
            // a database administrator with every privilege, rewriting history: the append-only trigger has to be taken off first
            st.execute("ALTER TABLE suci.catalog_cards DISABLE TRIGGER catalog_cards_append_only");
            st.execute("UPDATE suci.catalog_cards SET sha256 = repeat('0', 64) WHERE card_id = '" + card + "'");
            st.execute("ALTER TABLE suci.catalog_cards ENABLE TRIGGER catalog_cards_append_only");
        }
        mvc.perform(get("/api/v1/editions/" + card + "/content").header("Authorization", bearer("priya"))).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail", org.hamcrest.Matchers.containsString("manifest")));
        var report = verify("priya", card);
        org.junit.jupiter.api.Assertions.assertEquals("FAILED", report.get("verdict").asText());
        org.junit.jupiter.api.Assertions.assertTrue(report.get("checks").toString().contains("the card's sha256"), report.toString());
        try (Connection c = DriverManager.getConnection(url, System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"),
                System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "")); Statement st = c.createStatement()) {
            // ...and a forged manifest to match: the signature no longer holds
            st.execute("ALTER TABLE suci.catalog_cards DISABLE TRIGGER catalog_cards_append_only");
            st.execute("UPDATE suci.catalog_cards SET signed_manifest = replace(signed_manifest, '" + e.get("sha256").asText() + "', repeat('0', 64)) "
                    + "WHERE card_id = '" + card + "'");
            st.execute("ALTER TABLE suci.catalog_cards ENABLE TRIGGER catalog_cards_append_only");
        }
        report = verify("priya", card);
        org.junit.jupiter.api.Assertions.assertTrue(report.get("checks").get(0).get("name").asText().equals("signature")
                && !report.get("checks").get(0).get("ok").asBoolean(), report.toString());
        content("priya", card, 500);
    }

    @Test
    @LakeParity
    void cryptoShreddingLeavesTheProofButNeverTheText() throws Exception {
        var e = publish("wes", "cn=Shred Me,ou=Credit,ou=Risk,o=Bank", "A secret that must be erasable.");
        String card = e.get("cardId").asText();
        com.ash.suci.app.ShredApproval.destroy(editionKeys, shredDs, e.get("keyId").asText(), "key-custodian");
        content("cora", card, 410);
        var report = verify("cora", card);
        org.junit.jupiter.api.Assertions.assertEquals("SHREDDED", report.get("verdict").asText(), report.toString());
        String checks = report.get("checks").toString();
        org.junit.jupiter.api.Assertions.assertTrue(checks.contains("\"signature\",\"ok\":true") && checks.contains("\"stored\",\"ok\":true"),
                "the signature and the stored bytes still prove what was there: " + checks);
    }

    @Test
    void personalDataIsKeyedToItsSubjectAndLimitsHold() throws Exception {
        String staff = "cn=Staff File,ou=Credit,ou=Risk,o=Bank";
        mvc.perform(post("/api/v1/editions").param("volume", staff).param("personalData", "true").header("Authorization", bearer("wes")).content("x"))
                .andExpect(status().isBadRequest());                     // personal data names its subject
        var a = publish("wes", staff, "Review of employee 1042.", "personalData", "true", "subject", "emp-1042");
        var b = publish("wes", staff, "Second review of employee 1042.", "personalData", "true", "subject", "emp-1042");
        org.junit.jupiter.api.Assertions.assertEquals(a.get("keyId").asText(), b.get("keyId").asText(), "one key per person: erase them everywhere at once");
        mvc.perform(post("/api/v1/editions").param("volume", staff).param("encrypt", "false").param("personalData", "true").param("subject", "x")
                .header("Authorization", bearer("wes")).content("x")).andExpect(status().isCreated());   // never unencrypted, whatever is asked
        mvc.perform(post("/api/v1/editions").param("volume", staff).header("Authorization", bearer("wes")).content(new byte[1048577]))
                .andExpect(status().isPayloadTooLarge());
        mvc.perform(post("/api/v1/editions").param("volume", staff).header("Authorization", bearer("wes"))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/editions").param("volume", staff).param("effectiveAt", "2027-02-01T00:00:00Z").param("expiresAt", "2027-01-01T00:00:00Z")
                .header("Authorization", bearer("wes")).content("x")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/editions").param("volume", staff).param("classification", "TOP-SECRET").header("Authorization", bearer("wes"))
                .content("x")).andExpect(status().isBadRequest());
    }

    @Test
    void editionsPublishedAtOnceGetDistinctVersionsAndAllVerify() throws Exception {
        String limits = "cn=Limits Policy,ou=Credit,ou=Risk,o=Bank";
        var pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        List<java.util.concurrent.Future<com.fasterxml.jackson.databind.JsonNode>> done = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            int n = i;
            done.add(pool.submit(() -> publish("wes", limits, "Limits, draft " + n)));
        }
        java.util.Set<Integer> versions = new java.util.TreeSet<>();
        java.util.Set<String> lakeRefs = new java.util.TreeSet<>();
        for (var f : done) {
            var e = f.get(60, java.util.concurrent.TimeUnit.SECONDS);
            versions.add(e.get("version").asInt());
            lakeRefs.add(e.get("lake").get("ref").asText());
            org.junit.jupiter.api.Assertions.assertEquals("VERIFIED", verify("cora", e.get("cardId").asText()).get("verdict").asText());
        }
        pool.shutdown();
        // Editions arriving together share a lake commit (group commit): never more commits than Editions, each still its own row
        org.junit.jupiter.api.Assertions.assertTrue(lakeRefs.size() >= 1 && lakeRefs.size() <= 6, "lake commits: " + lakeRefs);
        org.junit.jupiter.api.Assertions.assertTrue(versions.size() == 6, "no version taken twice: " + versions);
    }

    // ------------------------------------------------------------------------------------------------------------------- Receiving Dock

    static final String COUNTERPARTY = "cn=Counterparty Policy,ou=Credit,ou=Risk,o=Bank";
    static final String POLICY_MD = """
            ---
            title: Counterparty Credit Policy
            owner: Chief Risk Officer
            ---
            # Counterparty Credit Policy

            The unsecured limit for a non-bank financial group is EUR 50,000,000. Counterparty credit risk is reported to the
            Credit Risk Committee. Our LEI is HWUPKR0MPOU8FGXBT394; collateral ISIN US0378331005. Control KC-1042 tests this.

            | Tier | Limit |
            |---|---|
            | A | EUR 50m |
            """;

    com.fasterxml.jackson.databind.JsonNode publishDoc(String volume, String text, String type) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", volume).header("Authorization", bearer("wes"))
                .contentType(MediaType.parseMediaType(type)).content(text.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    com.fasterxml.jackson.databind.JsonNode awaitAcquisition(String id) throws Exception {
        return awaitAcquisition(id, "wes");
    }

    /** Waits until the Dock has finished an acquisition (DONE, FAILED or HELD), as its acquirer sees it. */
    com.fasterxml.jackson.databind.JsonNode awaitAcquisition(String id, String who) throws Exception {
        for (int i = 0; i < 300; i++) {
            var a = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + id).header("Authorization", bearer(who))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            if (!"RUNNING".equals(a.get("state").asText())) {
                return a;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + id + " did not finish");
    }

    /** Waits until the Dock has finished every acquisition into a Volume (the caller needs content.write there). */
    void awaitDock(String who, String volume) throws Exception {
        for (int i = 0; i < 300; i++) {
            var list = json.readTree(mvc.perform(get("/api/v1/acquisitions").param("volume", volume).param("limit", "200").header("Authorization", bearer(who)))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            boolean running = false;
            for (var a : list) {
                running |= "RUNNING".equals(a.get("state").asText());
            }
            if (!running) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("the Dock did not finish with " + volume);
    }

    static com.fasterxml.jackson.databind.JsonNode step(com.fasterxml.jackson.databind.JsonNode acquisition, String name) {
        for (var s : acquisition.get("steps")) {
            if (s.get("step").asText().equals(name)) {
                return s;
            }
        }
        throw new AssertionError("no step " + name);
    }

    @Test
    void anAcquisitionRunsTheSagaAndExtractsWhatTheDocumentSays() throws Exception {
        var e = publishDoc(COUNTERPARTY, POLICY_MD, "text/markdown");
        String acq = e.get("acquisition").get("acquisitionId").asText();
        var a = awaitAcquisition(acq);
        org.junit.jupiter.api.Assertions.assertEquals("DONE", a.get("state").asText(), a.toString());
        for (String s : List.of("authorize", "commit", "extract", "publish")) {
            org.junit.jupiter.api.Assertions.assertEquals("DONE", step(a, s).get("state").asText(), s);
        }
        org.junit.jupiter.api.Assertions.assertEquals("DONE", step(a, "graph").get("state").asText(), "Sprint 8 writes the Edition graph");
        org.junit.jupiter.api.Assertions.assertEquals("DONE", step(a, "index").get("state").asText(), "Sprint 11 stores the passages");
        var found = step(a, "extract").get("detail").get("found");
        org.junit.jupiter.api.Assertions.assertTrue(found.get("IDENTIFIER").asInt() >= 3 && found.get("AMOUNT").asInt() >= 2, found.toString());

        String card = e.get("cardId").asText();
        var x = json.readTree(mvc.perform(get("/api/v1/editions/" + card + "/extracts").header("Authorization", bearer("priya")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("extracts").toString();
        org.junit.jupiter.api.Assertions.assertTrue(x.contains("HWUPKR0MPOU8FGXBT394") && x.contains("US0378331005") && x.contains("KC-1042"), x);
        org.junit.jupiter.api.Assertions.assertTrue(x.contains("\"amount\":\"50000000\"") && x.contains("suci:UnsecuredLimit"), x);
        org.junit.jupiter.api.Assertions.assertTrue(x.contains("\"label\":\"title\"") && x.contains("Counterparty Credit Policy"));
        mvc.perform(get("/api/v1/editions/" + card + "/extracts").header("Authorization", bearer("ted"))).andExpect(status().isNotFound());

        var events = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + acq + "/events").header("Authorization", bearer("wes"))
                .accept(MediaType.APPLICATION_JSON)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        org.junit.jupiter.api.Assertions.assertEquals("DONE", events.get(events.size() - 1).get("body").get("state").asText());
        long firstId = events.get(0).get("id").asLong();
        mvc.perform(get("/api/v1/acquisitions/" + acq + "/events").param("after", String.valueOf(firstId)).header("Authorization", bearer("wes"))
                .accept(MediaType.APPLICATION_JSON)).andExpect(jsonPath("$.length()").value(events.size() - 1));

        // the same events, live, resumed from an id as a reconnecting browser does
        var started = mvc.perform(get("/api/v1/acquisitions/" + acq + "/events").header("Authorization", bearer("wes"))
                .header("Last-Event-ID", String.valueOf(firstId)).accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
        started.getAsyncResult(10_000);
        String sse = started.getResponse().getContentAsString();
        org.junit.jupiter.api.Assertions.assertTrue(sse.contains("event:progress") && sse.contains("\"state\":\"DONE\"") && !sse.contains("id:" + firstId + "\n"), sse);
    }

    @Test
    void theSameDocumentAlwaysExtractsTheSame() throws Exception {
        String twice = "cn=Twice,ou=Credit,ou=Risk,o=Bank";
        var a = awaitAcquisition(publishDoc(twice, POLICY_MD, "text/markdown").get("acquisition").get("acquisitionId").asText());
        var b = awaitAcquisition(publishDoc(twice, POLICY_MD, "text/markdown").get("acquisition").get("acquisitionId").asText());
        org.junit.jupiter.api.Assertions.assertEquals(step(a, "extract").get("detail").get("resultSha256").asText(),
                step(b, "extract").get("detail").get("resultSha256").asText(), "Tier 1 is bit-identical on re-run (FR-05)");
    }

    @Test
    void whatCannotBeReadIsSkippedWithItsReasonAndOnlyTheirOwnersFollowAcquisitions() throws Exception {
        var e = publishDoc("cn=Scanned Policy,ou=Credit,ou=Risk,o=Bank", "%PDF-1.7 not text", "application/pdf");
        String acq = e.get("acquisition").get("acquisitionId").asText();
        var a = awaitAcquisition(acq);
        org.junit.jupiter.api.Assertions.assertEquals("DONE", a.get("state").asText());
        var d = step(a, "extract").get("detail");
        org.junit.jupiter.api.Assertions.assertTrue(d.get("skipped").asBoolean() && d.get("warnings").toString().contains("the PDF cannot be parsed"), d.toString());
        mvc.perform(get("/api/v1/acquisitions/" + acq).header("Authorization", bearer("ted"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/acquisitions/" + acq).header("Authorization", bearer("priya"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/acquisitions/" + acq).header("Authorization", bearer("cora"))).andExpect(status().isOk());   // writes there
        mvc.perform(get("/api/v1/acquisitions/" + acq).header("Authorization", bearer("aud"))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/acquisitions").header("Authorization", bearer("wes"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].acquisitionId", hasItem(acq)));
        mvc.perform(get("/api/v1/acquisitions").param("volume", COUNTERPARTY).header("Authorization", bearer("priya"))).andExpect(status().isForbidden());
    }

    // -------------------------------------------------------------------------------------------------------- Write protection of the lake

    static final String GL = "cn=General Ledger,ou=Ledgers,ou=Records,o=Vault";

    com.fasterxml.jackson.databind.JsonNode lakeAudit(String... params) throws Exception {
        var req = get("/api/v1/lake/audit").param("library", "o=Vault").header("Authorization", bearer("aud"));
        for (int i = 0; i < params.length; i += 2) {
            req.param(params[i], params[i + 1]);
        }
        return json.readTree(mvc.perform(req).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    static void asDba(String... sql) throws Exception {
        try (Connection c = DriverManager.getConnection(url, System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"),
                System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "")); Statement st = c.createStatement()) {
            st.execute("SET session_replication_role = replica");          // every trigger and foreign key off: a DBA rewriting history
            for (String q : sql) {
                st.execute(q);
            }
        }
    }

    static java.util.List<String> kinds(com.fasterxml.jackson.databind.JsonNode audit) {
        java.util.List<String> out = new java.util.ArrayList<>();
        audit.get("problems").forEach(p -> out.add(p.get("kind").asText()));
        return out;
    }

    @Test
    @LakeParity
    void theLakeAuditFindsEveryChangeToTheCatalogueOrTheLake() throws Exception {
        int before = lakeAudit().get("cards").asInt();                 // other tests may have published in the Vault already
        var a = publish("wes", GL, "Ledger close, January.");
        publish("wes", "cn=Trade Ledger,ou=Ledgers,ou=Records,o=Vault", "Trades, January.");
        var c = publish("wes", "cn=Cash Ledger,ou=Ledgers,ou=Records,o=Vault", "Cash, January.");
        var first = lakeAudit();
        org.junit.jupiter.api.Assertions.assertEquals("INTACT", first.get("verdict").asText(), first.toString());
        org.junit.jupiter.api.Assertions.assertEquals(before + 3, first.get("cards").asInt());
        // Delta: a data file and its log entry; Iceberg: a data file, the table's metadata file, the manifest list and the manifest
        org.junit.jupiter.api.Assertions.assertEquals((lakeFormat().equals("delta") ? 2 : 4) * (before + 3), first.get("filesChecked").asInt(),
                "the files each Edition's commit wrote");
        String seq = first.get("head").get("seq").asText(), hash = first.get("head").get("hash").asText();
        org.junit.jupiter.api.Assertions.assertTrue(first.get("signedHead").get("signature").asText().length() > 3000, "signed with ML-DSA-65 + Ed25519");

        // the Edition's lake files were recorded and made read-only
        var card = json.readTree(mvc.perform(get("/api/v1/editions/" + a.get("cardId").asText() + "/verify").header("Authorization", bearer("aud")))
                .andReturn().getResponse().getContentAsString());
        java.nio.file.Path data;                                          // the data file this Edition's card records (others share it)
        try (Connection db = DriverManager.getConnection(url, System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"),
                System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "")); Statement st = db.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT f->>'path' FROM suci.catalog_cards, jsonb_array_elements(lake_files) f WHERE card_id = '"
                     + a.get("cardId").asText() + "' AND f->>'path' LIKE '%.parquet'")) {
            rs.next();
            data = lakeRoot.resolve(rs.getString(1));
        }
        org.junit.jupiter.api.Assertions.assertFalse(java.nio.file.Files.isWritable(data), "made read-only");
        org.junit.jupiter.api.Assertions.assertNotNull(card);

        // 1. a card changed by a DBA no longer matches its link
        String cardA = a.get("cardId").asText();
        asDba("UPDATE suci.catalog_cards SET lake_snapshot_ref = lake_snapshot_ref || '0' WHERE card_id = '" + cardA + "'");
        var changed = lakeAudit("files", "false");
        org.junit.jupiter.api.Assertions.assertEquals(List.of("CHANGED"), kinds(changed), changed.toString());
        asDba("UPDATE suci.catalog_cards SET lake_snapshot_ref = left(lake_snapshot_ref, -1) WHERE card_id = '" + cardA + "'");
        org.junit.jupiter.api.Assertions.assertEquals("INTACT", lakeAudit("files", "false").get("verdict").asText(), "put back, it holds again");

        // 2. a lake file changed behind the catalogue's back
        byte[] original = java.nio.file.Files.readAllBytes(data);
        data.toFile().setWritable(true);
        java.nio.file.Files.write(data, "x".getBytes(), java.nio.file.StandardOpenOption.APPEND);
        org.junit.jupiter.api.Assertions.assertEquals(List.of("MODIFIED"), kinds(lakeAudit()));
        java.nio.file.Files.delete(data);
        org.junit.jupiter.api.Assertions.assertEquals(List.of("MISSING"), kinds(lakeAudit()));
        java.nio.file.Files.write(data, original);
        org.junit.jupiter.api.Assertions.assertEquals("INTACT", lakeAudit().get("verdict").asText());

        // 3. the newest card removed: the chain alone cannot tell, the head kept from before can
        String cardC = c.get("cardId").asText();
        asDba("DELETE FROM suci.catalog_cards WHERE card_id = '" + cardC + "'");
        org.junit.jupiter.api.Assertions.assertEquals("INTACT", lakeAudit("files", "false").get("verdict").asText());
        var cut = lakeAudit("files", "false", "seq", seq, "hash", hash);
        org.junit.jupiter.api.Assertions.assertEquals(List.of("TRUNCATED"), kinds(cut), cut.toString());

        // 4. a card published after the cut takes the freed number: the head kept from before shows the chain forked
        publish("wes", "cn=Cash Ledger,ou=Ledgers,ou=Records,o=Vault", "Cash, January, again.");
        org.junit.jupiter.api.Assertions.assertEquals(List.of("FORKED"), kinds(lakeAudit("files", "false", "seq", seq, "hash", hash)));

        // 5. a card removed from the middle leaves a gap
        String middle = json.readTree(mvc.perform(get("/api/v1/editions").param("volume", "cn=Trade Ledger,ou=Ledgers,ou=Records,o=Vault")
                .header("Authorization", bearer("wes"))).andReturn().getResponse().getContentAsString()).get(0).get("cardId").asText();
        asDba("DELETE FROM suci.catalog_cards WHERE card_id = '" + middle + "'");
        org.junit.jupiter.api.Assertions.assertTrue(kinds(lakeAudit("files", "false")).contains("GAP"));

        // only auditors audit
        mvc.perform(get("/api/v1/lake/audit").param("library", "o=Vault").header("Authorization", bearer("wes"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/lake/audit").param("library", "ou=Records,o=Vault").header("Authorization", bearer("aud")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void objectLockIsRequiredOnlyWhereTheStoreHasIt() throws Exception {
        var view = json.readTree(mvc.perform(get("/api/v1/lake/protection").param("at", GL).header("Authorization", bearer("wes")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        org.junit.jupiter.api.Assertions.assertEquals("AUDIT_TRAIL", view.get("mode").asText());
        org.junit.jupiter.api.Assertions.assertFalse(view.get("store").get("objectLock").asBoolean(), "the test lake is a folder");
        String lock = "{\"at\":\"ou=Archive,o=Vault\",\"mode\":\"OBJECT_LOCK\",\"retainDays\":2555}";
        mvc.perform(put("/api/v1/lake/protection").header("Authorization", bearer("wes")).contentType(MediaType.APPLICATION_JSON).content(lock))
                .andExpect(status().isNotFound());                                        // wes cannot see the Archive: it is a missing node (S17 B2)
        mvc.perform(put("/api/v1/lake/protection").header("Authorization", bearer("wes")).contentType(MediaType.APPLICATION_JSON)
                        .content(lock.replace("ou=Archive,o=Vault", "ou=Records,o=Vault")))
                .andExpect(status().isForbidden());                                       // seen, but it needs retention.manage
        mvc.perform(put("/api/v1/lake/protection").header("Authorization", bearer("cleo")).contentType(MediaType.APPLICATION_JSON).content(lock))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail", org.hamcrest.Matchers.containsString("no Object Lock")));
        mvc.perform(put("/api/v1/lake/protection").header("Authorization", bearer("cleo")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"ou=Archive,o=Vault\",\"mode\":\"AUDIT_TRAIL\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.own.mode").value("AUDIT_TRAIL"));
        mvc.perform(put("/api/v1/lake/protection").header("Authorization", bearer("cleo")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"ou=Archive,o=Vault\",\"mode\":\"FOREVER\"}")).andExpect(status().isBadRequest());
    }

    // ------------------------------------------------------------------------------------------------------------------ MCP (agents)

    @org.springframework.boot.test.web.server.LocalServerPort
    int port;

    io.modelcontextprotocol.client.McpSyncClient mcp(String who) {
        var transport = io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport.builder("http://localhost:" + port)
                .endpoint("/api/v1/mcp").requestBuilder(java.net.http.HttpRequest.newBuilder().header("Authorization", bearer(who))).build();
        var client = io.modelcontextprotocol.client.McpClient.sync(transport).requestTimeout(java.time.Duration.ofSeconds(20)).build();
        client.initialize();
        return client;
    }

    static String text(io.modelcontextprotocol.spec.McpSchema.CallToolResult r) {
        return ((io.modelcontextprotocol.spec.McpSchema.TextContent) r.content().get(0)).text();
    }

    static final String GUIDANCE = "cn=Agent Guidance,ou=Credit,ou=Risk,o=Bank";

    @Test
    void anAgentSearchesAndReadsOnlyWhatItsLibraryCardAllows() throws Exception {
        String acq = publishDoc(GUIDANCE, """
                ---
                title: Guidance on Wrong-Way Risk
                ---
                Wrong-way risk arises when exposure to a counterparty rises as its credit quality falls. For LEI 5493001KJTIIGC8Y1R12 the
                unsecured limit is EUR 25,000,000.
                """, "text/markdown").get("acquisition").get("acquisitionId").asText();
        org.junit.jupiter.api.Assertions.assertEquals("DONE", awaitAcquisition(acq).get("state").asText());
        String vault = publish("wes", "cn=Cash Ledger,ou=Ledgers,ou=Records,o=Vault", "Wrong-way risk in the cash ledger.").get("edition").asText();

        try (var bot = mcp("risk-bot")) {
            var tools = bot.listTools().tools().stream().map(io.modelcontextprotocol.spec.McpSchema.Tool::name).sorted().toList();
            org.junit.jupiter.api.Assertions.assertEquals(List.of("get_edition", "get_shelf", "list_shelves", "query_graph", "search_catalog", "study_table_add"), tools);
            org.junit.jupiter.api.Assertions.assertTrue(bot.listTools().tools().get(0).annotations().readOnlyHint());

            var found = bot.callTool(new io.modelcontextprotocol.spec.McpSchema.CallToolRequest("search_catalog", java.util.Map.of("query", "wrong-way 5493001KJTIIGC8Y1R12")));
            org.junit.jupiter.api.Assertions.assertFalse(found.isError(), text(found));
            org.junit.jupiter.api.Assertions.assertTrue(text(found).contains("Guidance on Wrong-Way Risk") && text(found).contains(GUIDANCE + "@1"), text(found));
            var any = bot.callTool(new io.modelcontextprotocol.spec.McpSchema.CallToolRequest("search_catalog", java.util.Map.of("query", "wrong-way")));
            org.junit.jupiter.api.Assertions.assertFalse(text(any).contains("Vault"), "the Vault is outside the agent's card: " + text(any));

            var read = bot.callTool(new io.modelcontextprotocol.spec.McpSchema.CallToolRequest("get_edition", java.util.Map.of("edition", GUIDANCE + "@1")));
            org.junit.jupiter.api.Assertions.assertFalse(read.isError(), text(read));
            org.junit.jupiter.api.Assertions.assertTrue(text(read).contains("exposure to a counterparty rises") && text(read).contains("verified: VERIFIED"), text(read));
            @SuppressWarnings("unchecked")
            var facts = (java.util.Map<String, Object>) read.structuredContent();
            org.junit.jupiter.api.Assertions.assertEquals("Guidance on Wrong-Way Risk", facts.get("title"));
            org.junit.jupiter.api.Assertions.assertTrue(facts.get("extracts").toString().contains("5493001KJTIIGC8Y1R12"));
            var byVolume = bot.callTool(new io.modelcontextprotocol.spec.McpSchema.CallToolRequest("get_edition", java.util.Map.of("edition", GUIDANCE, "maxChars", 100)));
            org.junit.jupiter.api.Assertions.assertTrue(text(byVolume).contains("[cut at 100 characters"), text(byVolume));

            var outside = bot.callTool(new io.modelcontextprotocol.spec.McpSchema.CallToolRequest("get_edition", java.util.Map.of("edition", vault)));
            org.junit.jupiter.api.Assertions.assertTrue(outside.isError() && text(outside).startsWith("there is no such Edition"), "not forbidden: not there");
            var bad = bot.callTool(new io.modelcontextprotocol.spec.McpSchema.CallToolRequest("search_catalog", java.util.Map.of("query", "x")));
            org.junit.jupiter.api.Assertions.assertTrue(bad.isError());
        }
        try (var nobody = mcp("ted")) {
            var none = nobody.callTool(new io.modelcontextprotocol.spec.McpSchema.CallToolRequest("search_catalog", java.util.Map.of("query", "wrong-way")));
            org.junit.jupiter.api.Assertions.assertTrue(text(none).startsWith("No Edition you may read"), text(none));
        }
        // every call is in the audit log under the agent's own name
        mvc.perform(get("/api/v1/admin/audit").param("principal", "risk-bot").header("Authorization", bearer("aud"))).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(org.hamcrest.Matchers.containsString("via MCP")));
    }

    @Test
    void mcpNeedsALibraryCard() throws Exception {
        var http = java.net.http.HttpClient.newHttpClient();
        String init = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
                + "\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}";
        var noCard = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + "/api/v1/mcp"))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(init)).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        org.junit.jupiter.api.Assertions.assertEquals(401, noCard.statusCode());
        var console = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + "/api/v1/mcp"))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream").header("Authorization", service())
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"search_catalog\",\"arguments\":{\"query\":\"policy\"}}}")).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        org.junit.jupiter.api.Assertions.assertTrue(console.body().contains("needs a Library Card"), "the console's own token is not a reader: " + console.body());
    }

    // ------------------------------------------------------------------------------------------------------------------- the Stacks

    com.fasterxml.jackson.databind.JsonNode stacks(String who, String under) throws Exception {
        var req = get("/api/v1/stacks").header("Authorization", bearer(who));
        if (under != null) {
            req.param("under", under);
        }
        return json.readTree(mvc.perform(req).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    org.springframework.test.web.servlet.ResultActions stacksPost(String who, String path, String body) throws Exception {
        return mvc.perform(post(path).header("Authorization", bearer(who)).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    static java.util.List<String> callNumbers(com.fasterxml.jackson.databind.JsonNode page) {
        java.util.List<String> out = new java.util.ArrayList<>();
        page.get("children").forEach(c -> out.add(c.get("callNumber").asText()));
        return out;
    }

    @Test
    void eachPersonBrowsesOnlyTheBranchesWhereTheyHaveARole() throws Exception {
        org.junit.jupiter.api.Assertions.assertEquals(List.of("o=Bank"), callNumbers(stacks("priya", null)));
        org.junit.jupiter.api.Assertions.assertEquals(List.of("o=Vault"), callNumbers(stacks("vic", null)));
        org.junit.jupiter.api.Assertions.assertEquals(List.of(), callNumbers(stacks("ted", null)));
        org.junit.jupiter.api.Assertions.assertTrue(callNumbers(stacks("sys", null)).containsAll(List.of("o=Bank", "o=Vault")));
        // vera reads one Volume deep in the tree: she can walk down to it, and sees nothing beside it
        org.junit.jupiter.api.Assertions.assertEquals(List.of("ou=Risk,o=Bank"), callNumbers(stacks("vera", "o=Bank")));
        org.junit.jupiter.api.Assertions.assertEquals(List.of("cn=Mover,ou=Credit,ou=Risk,o=Bank"), callNumbers(stacks("vera", "ou=Credit,ou=Risk,o=Bank")));
        mvc.perform(get("/api/v1/stacks").param("under", "o=Vault").header("Authorization", bearer("priya"))).andExpect(status().isNotFound());
        var credit = stacks("wes", "ou=Credit,ou=Risk,o=Bank");
        org.junit.jupiter.api.Assertions.assertEquals("[\"STACK\",\"VOLUME\"]", credit.get("node").get("mayHold").toString(), "what may be added here");
        org.junit.jupiter.api.Assertions.assertEquals("[\"WING\"]", stacks("wes", null).get("children").get(0).get("mayHold").toString());
        org.junit.jupiter.api.Assertions.assertEquals("STACK", credit.get("node").get("type").asText());
        org.junit.jupiter.api.Assertions.assertEquals("REQUIRED", credit.get("node").get("protection").get("encryption").asText());
        org.junit.jupiter.api.Assertions.assertTrue(credit.get("node").get("you").get("write").asBoolean());
        org.junit.jupiter.api.Assertions.assertFalse(credit.get("node").get("you").get("manage").asBoolean());
    }

    @Test
    void nodesAreCreatedMovedAndRenamedAndNamesAreNeverReused() throws Exception {
        stacksPost("priya", "/api/v1/stacks", "{\"parent\":\"ou=Risk,o=Bank\",\"rdn\":\"ou=Market\",\"type\":\"WING\",\"name\":\"Market\"}")
                .andExpect(status().isForbidden());
        stacksPost("nina", "/api/v1/stacks", "{\"parent\":\"ou=Risk,o=Bank\",\"rdn\":\"ou=Market\",\"type\":\"WING\",\"name\":\"Market\"}")
                .andExpect(status().isCreated()).andExpect(jsonPath("$.callNumber").value("ou=Market,ou=Risk,o=Bank"));
        stacksPost("nina", "/api/v1/stacks", "{\"parent\":\"ou=Market,ou=Risk,o=Bank\",\"rdn\":\"ou=Rates\",\"type\":\"STACK\",\"name\":\"Rates\"}")
                .andExpect(status().isCreated());
        stacksPost("nina", "/api/v1/stacks", "{\"parent\":\"ou=Market,ou=Risk,o=Bank\",\"rdn\":\"ou=Rates\",\"type\":\"STACK\",\"name\":\"Rates\"}")
                .andExpect(status().isConflict());
        stacksPost("nina", "/api/v1/stacks", "{\"parent\":\"ou=Market,ou=Risk,o=Bank\",\"rdn\":\"cn=Loose\",\"type\":\"VOLUME\",\"name\":\"Loose\"}")
                .andExpect(status().isBadRequest());                                      // a Volume sits in a Stack
        stacksPost("nina", "/api/v1/stacks", "{\"parent\":\"ou=Market,ou=Risk,o=Bank\",\"rdn\":\"ou=X\",\"type\":\"SHELF\",\"name\":\"X\"}")
                .andExpect(status().isBadRequest());

        String mover = "cn=Mover,ou=Credit,ou=Risk,o=Bank";
        var first = publish("wes", mover, "Before the move.");
        stacksPost("nina", "/api/v1/stacks/move", "{\"node\":\"" + mover + "\",\"newParent\":\"ou=Rates,ou=Market,ou=Risk,o=Bank\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.to").value("cn=Mover,ou=Rates,ou=Market,ou=Risk,o=Bank"))
                .andExpect(jsonPath("$.rolesMoved").value(1));
        String moved = "cn=Mover,ou=Rates,ou=Market,ou=Risk,o=Bank";
        // the Edition keeps its name and reads as before; vera's role followed the Volume
        org.junit.jupiter.api.Assertions.assertEquals(mover + "@1", first.get("edition").asText());
        org.junit.jupiter.api.Assertions.assertTrue(content("vera", first.get("cardId").asText(), 200).contains("Before the move."));
        org.junit.jupiter.api.Assertions.assertEquals("VERIFIED", verify("vera", first.get("cardId").asText()).get("verdict").asText());
        org.junit.jupiter.api.Assertions.assertEquals(List.of(moved), callNumbers(stacks("vera", "ou=Rates,ou=Market,ou=Risk,o=Bank")));
        // the next Edition takes the new name; the old one is never given to another node
        var second = publish("sys", moved, "After the move.");
        org.junit.jupiter.api.Assertions.assertEquals(moved + "@2", second.get("edition").asText());
        stacksPost("nina", "/api/v1/stacks", "{\"parent\":\"ou=Credit,ou=Risk,o=Bank\",\"rdn\":\"cn=Mover\",\"type\":\"VOLUME\",\"name\":\"Mover again\"}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail", org.hamcrest.Matchers.containsString("not given again")));

        // moves stay within the Library, never under the node itself, and need directory.manage at both ends
        stacksPost("nina", "/api/v1/stacks/move", "{\"node\":\"ou=Market,ou=Risk,o=Bank\",\"newParent\":\"ou=Rates,ou=Market,ou=Risk,o=Bank\"}")
                .andExpect(status().isBadRequest());
        stacksPost("sys", "/api/v1/stacks/move", "{\"node\":\"" + moved + "\",\"newParent\":\"ou=Ledgers,ou=Records,o=Vault\"}")
                .andExpect(status().isBadRequest());
        stacksPost("nina", "/api/v1/stacks/move", "{\"node\":\"cn=General Ledger,ou=Ledgers,ou=Records,o=Vault\",\"newParent\":\"ou=Rates,ou=Market,ou=Risk,o=Bank\"}")
                .andExpect(status().isNotFound());                                        // nina cannot see where it comes from (S17 B2)

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/v1/stacks").header("Authorization", bearer("nina"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"node\":\"" + moved + "\",\"name\":\"Mover (rates)\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("Mover (rates)"));
    }

    @Test
    void aMoveNeverLoosensProtectionOverEditions() throws Exception {
        String secret = "cn=Secret Ledger,ou=Ledgers,ou=Records,o=Vault";
        publish("wes", secret, "Secret ledger entries.");
        stacksPost("vic", "/api/v1/stacks", "{\"parent\":\"ou=Archive,o=Vault\",\"rdn\":\"ou=Open\",\"type\":\"STACK\",\"name\":\"Open shelf\"}")
                .andExpect(status().isCreated());
        asDba("INSERT INTO suci.encryption_policies (node_id, mode, set_by) SELECT node_id, 'NONE', 'vic' FROM suci.library_nodes WHERE call_number = 'ou=Archive,o=Vault'");
        stacksPost("vic", "/api/v1/stacks/move", "{\"node\":\"" + secret + "\",\"newParent\":\"ou=Open,ou=Archive,o=Vault\"}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail", org.hamcrest.Matchers.containsString("loosen encryption from REQUIRED to NONE")));
        stacksPost("vic", "/api/v1/stacks", "{\"parent\":\"ou=Ledgers,ou=Records,o=Vault\",\"rdn\":\"cn=Empty Ledger\",\"type\":\"VOLUME\",\"name\":\"Empty\"}")
                .andExpect(status().isCreated());
        stacksPost("vic", "/api/v1/stacks/move", "{\"node\":\"cn=Empty Ledger,ou=Ledgers,ou=Records,o=Vault\",\"newParent\":\"ou=Open,ou=Archive,o=Vault\"}")
                .andExpect(status().isOk());                                           // nothing published there yet: it may go
    }

    // ----------------------------------------------------------------------------------------------- retries and read-your-writes

    @Test
    void aRetriedWriteTakesEffectOnce() throws Exception {
        String retry = "cn=Retry,ou=Credit,ou=Risk,o=Bank";
        var first = mvc.perform(post("/api/v1/acquisitions").param("volume", retry).header("Authorization", bearer("wes")).header("Idempotency-Key", "upload-7f3a")
                .contentType(MediaType.TEXT_PLAIN).content("Sent once, maybe twice.")).andExpect(status().isCreated())
                .andExpect(header().exists("Suci-Catalog-Position")).andExpect(header().doesNotExist("Idempotent-Replayed")).andReturn().getResponse();
        var again = mvc.perform(post("/api/v1/acquisitions").param("volume", retry).header("Authorization", bearer("wes")).header("Idempotency-Key", "upload-7f3a")
                .contentType(MediaType.TEXT_PLAIN).content("Sent once, maybe twice.")).andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true")).andReturn().getResponse();
        org.junit.jupiter.api.Assertions.assertEquals(json.readTree(first.getContentAsString()).get("cardId"), json.readTree(again.getContentAsString()).get("cardId"));
        awaitDock("wes", retry);                                            // readers see it once the Dock has published it
        mvc.perform(get("/api/v1/editions").param("volume", retry).header("Authorization", bearer("wes"))).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(post("/api/v1/acquisitions").param("volume", retry).header("Authorization", bearer("wes")).header("Idempotency-Key", "upload-7f3a")
                .contentType(MediaType.TEXT_PLAIN).content("Something else.")).andExpect(status().isUnprocessableEntity());
        // a key is the principal's own: another person's same key is another request
        mvc.perform(post("/api/v1/acquisitions").param("volume", retry).header("Authorization", bearer("cora")).header("Idempotency-Key", "upload-7f3a")
                .contentType(MediaType.TEXT_PLAIN).content("Sent once, maybe twice.")).andExpect(status().isCreated()).andExpect(header().doesNotExist("Idempotent-Replayed"));

        // read-your-writes: a read asking for the write's position is answered once the node has it; a position not reached is refused
        String at = first.getHeader("Suci-Catalog-Position");
        mvc.perform(get("/api/v1/editions").param("volume", retry).header("Authorization", bearer("wes")).header("Suci-Min-Position", at)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/editions").param("volume", retry).header("Authorization", bearer("wes")).header("Suci-Min-Position", "FFFFFFFF/FFFFFFFF"))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Retry-After", "1"));
        mvc.perform(get("/api/v1/editions").param("volume", retry).header("Authorization", bearer("wes")).header("Suci-Min-Position", "yesterday"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void retriesRacingEachOtherStillMakeOneEdition() throws Exception {
        String race = "cn=Retry Race,ou=Credit,ou=Risk,o=Bank";
        var http = java.net.http.HttpClient.newHttpClient();
        var uri = java.net.URI.create("http://localhost:" + port + "/api/v1/acquisitions?volume=" + java.net.URLEncoder.encode(race, StandardCharsets.UTF_8));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        var start = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<Integer>> codes = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            codes.add(pool.submit(() -> {
                start.await();
                return http.send(java.net.http.HttpRequest.newBuilder(uri).header("Authorization", bearer("wes")).header("Idempotency-Key", "race-1")
                        .header("Content-Type", "text/plain").POST(java.net.http.HttpRequest.BodyPublishers.ofString("One upload, eight tries.")).build(),
                        java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
            }));
        }
        start.countDown();
        java.util.List<Integer> got = new java.util.ArrayList<>();
        for (var f : codes) {
            got.add(f.get());
        }
        pool.shutdown();
        org.junit.jupiter.api.Assertions.assertTrue(got.stream().allMatch(c -> c == 201 || c == 409), got.toString());
        awaitDock("wes", race);
        mvc.perform(get("/api/v1/editions").param("volume", race).header("Authorization", bearer("wes"))).andExpect(jsonPath("$.length()").value(1));
    }

    // ------------------------------------------------------------------------------------------------- people, groups, agents, keys

    org.springframework.test.web.servlet.ResultActions admin(String who, String path, String body) throws Exception {
        return mvc.perform(post(path).header("Authorization", bearer(who)).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void administratorsManagePeopleGroupsAndAgentKeys() throws Exception {
        // seeing people needs role.assign somewhere (a Wing admin, to find whom to grant) or audit.read
        mvc.perform(get("/api/v1/admin/people").param("q", "wes").header("Authorization", bearer("nina"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("wes"));
        mvc.perform(get("/api/v1/admin/people").header("Authorization", bearer("priya"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/people").param("kind", "AGENT").header("Authorization", bearer("aud"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].id", hasItem("risk-bot")));

        // vic administers the Vault Library: he adds its agent and group there, but nothing for the installation
        admin("vic", "/api/v1/admin/people", "{\"id\":\"ledger-bot\",\"kind\":\"AGENT\",\"name\":\"Ledger assistant\",\"library\":\"o=Vault\"}")
                .andExpect(status().isCreated()).andExpect(jsonPath("$.library").value("o=Vault"));
        admin("vic", "/api/v1/admin/people", "{\"id\":\"anyone\",\"kind\":\"USER\",\"name\":\"Installation-wide\"}").andExpect(status().isForbidden());
        admin("vic", "/api/v1/admin/people", "{\"id\":\"ledger-bot\",\"kind\":\"AGENT\",\"name\":\"Again\",\"library\":\"o=Vault\"}")
                .andExpect(status().isConflict());
        admin("vic", "/api/v1/admin/people", "{\"id\":\"x\",\"kind\":\"ROBOT\",\"name\":\"?\",\"library\":\"o=Vault\"}").andExpect(status().isBadRequest());
        admin("vic", "/api/v1/admin/people", "{\"id\":\"vault-team\",\"kind\":\"GROUP\",\"name\":\"Vault team\",\"library\":\"o=Vault\"}")
                .andExpect(status().isCreated());
        admin("vic", "/api/v1/admin/people/vault-team/members", "{\"member\":\"ledger-bot\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.members[0]").value("ledger-bot"));
        mvc.perform(post("/api/v1/admin/roles/assignments").header("Authorization", bearer("vic")).contentType(MediaType.APPLICATION_JSON)
                .content(grant("vault-team", "reader", "ou=Ledgers,ou=Records,o=Vault"))).andExpect(status().isCreated());

        // an agent key: shown once, works on the API and MCP as the agent, revoked at once
        var issued = json.readTree(admin("vic", "/api/v1/admin/people/ledger-bot/keys", "{\"label\":\"ledger assistant, production\",\"days\":30}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String token = issued.get("token").asText();
        org.junit.jupiter.api.Assertions.assertTrue(token.matches("suci_ak_[0-9a-f]{16}_[A-Za-z0-9_-]{43}"), token);
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + token)).andExpect(status().isOk()).andExpect(jsonPath("$.username").value("ledger-bot"));
        mvc.perform(get("/api/v1/stacks").header("Authorization", "Bearer " + token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.children[0].callNumber").value("o=Vault"));                          // through its group's role
        var person = json.readTree(mvc.perform(get("/api/v1/admin/people/ledger-bot").header("Authorization", bearer("vic"))).andReturn().getResponse().getContentAsString());
        org.junit.jupiter.api.Assertions.assertFalse(person.toString().contains(token.substring(25)), "the secret is never shown again");
        org.junit.jupiter.api.Assertions.assertEquals(List.of("vault-team"), json.convertValue(person.get("groups"), List.class));
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + token.substring(0, token.length() - 1) + "x")).andExpect(status().isUnauthorized());
        admin("vic", "/api/v1/admin/people/ledger-bot/keys/" + issued.get("keyId").asText() + "/revoke", "{}").andExpect(status().isOk())
                .andExpect(jsonPath("$.usable").value(false));
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());

        // keys go to agents; a person issues their own; nobody deactivates themselves
        admin("vic", "/api/v1/admin/people/wes/keys", "{}").andExpect(status().isForbidden());
        var mine = json.readTree(admin("wes", "/api/v1/admin/people/wes/keys", "{\"label\":\"suci-admin on my laptop\",\"days\":7}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + mine.get("token").asText())).andExpect(jsonPath("$.username").value("wes"));
        admin("wes", "/api/v1/admin/people/wes/keys", "{\"days\":365}").andExpect(status().isBadRequest());
        // a person sees their own record (to manage their keys), and nobody else's without role.assign or audit.read
        mvc.perform(get("/api/v1/admin/people/wes").header("Authorization", bearer("wes"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.keys[0].label").value("suci-admin on my laptop"));
        mvc.perform(get("/api/v1/admin/people/cora").header("Authorization", bearer("wes"))).andExpect(status().isForbidden());
        admin("vic", "/api/v1/admin/people/vic/deactivate", "{}").andExpect(status().isForbidden());

        // deactivating an agent stops its keys too
        String second = json.readTree(admin("vic", "/api/v1/admin/people/ledger-bot/keys", "{}").andReturn().getResponse().getContentAsString()).get("token").asText();
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + second)).andExpect(status().isOk());
        admin("vic", "/api/v1/admin/people/ledger-bot/deactivate", "{}").andExpect(status().isOk()).andExpect(jsonPath("$.active").value(false));
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + second)).andExpect(status().isUnauthorized());
        admin("vic", "/api/v1/admin/people/ledger-bot/activate", "{}").andExpect(status().isOk());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/v1/admin/people/vault-team/members/ledger-bot")
                .header("Authorization", bearer("vic"))).andExpect(status().isOk()).andExpect(jsonPath("$.members.length()").value(0));
    }

    // --------------------------------------------------------------------------------------------------------- the suci-admin CLI

    record Cli(int code, String out, String err) {
    }

    Cli cli(String key, String... argv) {
        var out = new java.io.ByteArrayOutputStream();
        var err = new java.io.ByteArrayOutputStream();
        int code = com.ash.suci.admin.SuciAdmin.run(argv, java.util.Map.of("SUCI_SERVER", "http://localhost:" + port, "SUCI_KEY", key),
                java.nio.file.Path.of("/nonexistent/admin.properties"), new java.io.PrintStream(out, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(err, true, StandardCharsets.UTF_8));
        return new Cli(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void theAdminCliWorksThroughTheApiWithAPersonsKey() throws Exception {
        // vic issues his own key (in the console, or as here through the API) and uses the CLI with it
        String key = json.readTree(admin("vic", "/api/v1/admin/people/vic/keys", "{\"label\":\"suci-admin\",\"days\":1}").andReturn().getResponse()
                .getContentAsString()).get("token").asText();
        Cli me = cli(key, "whoami");
        org.junit.jupiter.api.Assertions.assertEquals(0, me.code(), me.err());
        org.junit.jupiter.api.Assertions.assertTrue(me.out().startsWith("vic (USER)"), me.out());

        Cli add = cli(key, "add-person", "teller-bot", "--kind", "AGENT", "--name", "Teller assistant", "--library", "o=Vault");
        org.junit.jupiter.api.Assertions.assertEquals(0, add.code(), add.err());
        Cli issued = cli(key, "issue-key", "teller-bot", "--label", "teller, staging", "--days", "7");
        org.junit.jupiter.api.Assertions.assertEquals(0, issued.code(), issued.err());
        String agentKey = issued.out().lines().map(String::strip).filter(l -> l.startsWith("suci_ak_")).findFirst().orElseThrow();
        Cli agent = cli(agentKey, "whoami");
        org.junit.jupiter.api.Assertions.assertTrue(agent.out().startsWith("teller-bot (AGENT)"), agent.out());

        Cli mkdir = cli(key, "mkdir", "o=Vault", "ou=Tellers", "--type", "WING", "--name", "Tellers");
        org.junit.jupiter.api.Assertions.assertEquals(0, mkdir.code(), mkdir.err());
        Cli ls = cli(key, "stacks", "o=Vault");
        org.junit.jupiter.api.Assertions.assertTrue(ls.out().contains("ou=Tellers,o=Vault"), ls.out());
        Cli person = cli(key, "person", "teller-bot");
        org.junit.jupiter.api.Assertions.assertTrue(person.out().contains("teller, staging"), person.out());

        // refusals come back as the server says them, with exit code 1
        Cli refused = cli(key, "add-person", "global-bot", "--kind", "AGENT", "--name", "Everywhere");
        org.junit.jupiter.api.Assertions.assertEquals(1, refused.code());
        org.junit.jupiter.api.Assertions.assertTrue(refused.err().contains("refused: "), refused.err());
        Cli unsigned = cli("suci_ak_0000000000000000_" + "A".repeat(43), "whoami");
        org.junit.jupiter.api.Assertions.assertEquals(1, unsigned.code());
        org.junit.jupiter.api.Assertions.assertTrue(unsigned.err().contains("not signed in"), unsigned.err());

        // the CLI's writes are in the audit as vic's own; reading it is for audit.read (cleo), not for a Library's admin
        org.junit.jupiter.api.Assertions.assertEquals(1, cli(key, "audit", "--days", "1").code());
        String cleoKey = json.readTree(admin("cleo", "/api/v1/admin/people/cleo/keys", "{\"days\":1}").andReturn().getResponse().getContentAsString()).get("token").asText();
        Cli audit = cli(cleoKey, "audit", "--days", "1", "--json");
        org.junit.jupiter.api.Assertions.assertTrue(audit.out().contains("key.issue") && audit.out().contains("teller-bot"), audit.err());
    }

    int sql(String update) throws Exception {
        try (Connection c = DriverManager.getConnection(url, System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"),
                System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "")); Statement st = c.createStatement()) {
            return st.executeUpdate(update);
        }
    }

    org.springframework.test.web.servlet.ResultActions upload(String volume, String key, String text) throws Exception {
        return mvc.perform(post("/api/v1/acquisitions").param("volume", volume).header("Authorization", bearer("wes")).header("Idempotency-Key", key)
                .contentType(MediaType.TEXT_PLAIN).content(text));
    }

    @Test
    void aRetryTakesOverFromADeadNodeAndStillMakesOneEdition() throws Exception {
        String vol = "cn=Takeover,ou=Credit,ou=Risk,o=Bank";
        String first = json.readTree(upload(vol, "take-1", "Committed, then the node died.").andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString()).get("cardId").asText();

        // the node committed the Edition, then died before it could record the answer: the claim is left "running" on a dead node
        org.junit.jupiter.api.Assertions.assertEquals(1, sql("UPDATE suci.idempotency_keys SET status = NULL, response = NULL, node_id = 'gone-9' "
                + "WHERE principal = 'wes' AND idem_key = 'take-1'"));
        var again = upload(vol, "take-1", "Committed, then the node died.").andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Idempotent-Replayed")).andReturn().getResponse();      // run again here, not replayed
        org.junit.jupiter.api.Assertions.assertEquals(first, json.readTree(again.getContentAsString()).get("cardId").asText(), "the Edition it made");
        mvc.perform(get("/api/v1/acquisitions").param("volume", vol).header("Authorization", bearer("wes"))).andExpect(jsonPath("$.length()").value(1));
        upload(vol, "take-1", "Committed, then the node died.").andExpect(header().string("Idempotent-Replayed", "true"));   // and now recorded

        // still running on a live node (this one): wait
        String self = json.readTree(mvc.perform(get("/api/v1/cluster")).andReturn().getResponse().getContentAsString()).get("members").get(0).get("node_id").asText();
        upload(vol, "take-2", "Second.").andExpect(status().isCreated());
        sql("UPDATE suci.idempotency_keys SET status = NULL, response = NULL, node_id = '" + self + "' WHERE principal = 'wes' AND idem_key = 'take-2'");
        upload(vol, "take-2", "Second.").andExpect(status().isConflict()).andExpect(header().string("Retry-After", "1"));

        // the same node restarted since it claimed the key: the claim died with the old process
        sql("UPDATE suci.idempotency_keys SET created_at = now() - interval '1 hour' WHERE principal = 'wes' AND idem_key = 'take-2'");
        upload(vol, "take-2", "Second.").andExpect(status().isCreated());
        mvc.perform(get("/api/v1/acquisitions").param("volume", vol).header("Authorization", bearer("wes"))).andExpect(jsonPath("$.length()").value(2));
    }

    // ------------------------------------------------------------------------------------------------------------- leakage suite

    /** Publishes as `who` and waits for the Dock to finish; returns {cardId, editionDn, acquisitionId}. */
    String[] publishLeak(String who, String volume, String text, String effectiveAt) throws Exception {
        return publishLeak(who, volume, text, effectiveAt, "DONE");
    }

    String[] publishLeak(String who, String volume, String text, String effectiveAt, String finalState) throws Exception {
        var req = post("/api/v1/editions").param("volume", volume).param("fileName", "doc.md").header("Authorization", bearer(who))
                .contentType(MediaType.parseMediaType("text/markdown")).content(text);
        if (effectiveAt != null) {
            req = req.param("effectiveAt", effectiveAt);
        }
        var out = json.readTree(mvc.perform(req).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String acq = out.path("acquisition").path("acquisitionId").asText();
        String state = null;
        for (int i = 0; i < 400 && (state == null || "RUNNING".equals(state)); i++) {
            if (i > 0) {
                Thread.sleep(50);
            }
            state = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + acq).header("Authorization", bearer(who))).andReturn().getResponse()
                    .getContentAsString()).path("state").asText();
        }
        org.junit.jupiter.api.Assertions.assertEquals(finalState, state, "acquisition " + acq);
        return new String[] {out.path("cardId").asText(), out.path("edition").asText(), acq};
    }

    /** A token that outlives the suite's run (bearer's sixty seconds would not). */
    static String longBearer(String sub, String... roles) {
        return "Bearer " + Tokens.mint(sub, List.of(roles), Instant.now().plus(30, java.time.temporal.ChronoUnit.MINUTES),
                SECRET.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void theLeakageSuiteFindsNothing() throws Exception {
        LeakageWorld w = new LeakageWorld();
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"),
                System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", ""), 2), "leak")) {
            w.build(ds);
            leakageSuite(w, ds);
        }
    }

    private void leakageSuite(LeakageWorld w, HikariDataSource ds) throws Exception {
        List<com.ash.suci.eval.leakage.World.Edition> eds = new java.util.ArrayList<>();
        List<com.ash.suci.eval.leakage.World.Acquisition> acqs = new java.util.ArrayList<>();
        Object[][] plan = {{"lk-pub", w.terms, null, false}, {"lk-pub", w.terms, null, true}, {"lk-pub", w.terms, Instant.now().plus(365, java.time.temporal.ChronoUnit.DAYS).toString(), false},
                {"lk-will", w.fees, null, true}, {"lk-pub", w.rates, null, true}, {"lk-pub", w.limits, null, true}};
        for (int i = 0; i < plan.length; i++) {
            String canary = w.canary(i);
            String[] r = publishLeak((String) plan[i][0], (String) plan[i][1], w.text(canary, "Leak " + i), (String) plan[i][2]);
            eds.add(new com.ash.suci.eval.leakage.World.Edition((String) plan[i][1], r[0], r[1], canary, (Boolean) plan[i][3]));
            acqs.add(new com.ash.suci.eval.leakage.World.Acquisition(r[2], (String) plan[i][1], (String) plan[i][0]));
        }

        // a held Edition: an ontology bound at Card Fees, and an Edition of a class it does not have; readers stay on Card Fees @1
        String ont = "https://ns.test.example/leak-" + w.run, ontV = ont + "/1";
        String owl = "<" + ont + "> a <http://www.w3.org/2002/07/owl#Ontology> ; <http://www.w3.org/2002/07/owl#versionIRI> <" + ontV + "> .";
        String shacl = "<urn:test:leak-shape> a <http://www.w3.org/ns/shacl#NodeShape> .", linkml = "id: " + ont;
        var bundle = json.createObjectNode().put("format", "suci-ontology-bundle/1").put("ontologyIri", ont).put("versionIri", ontV).put("version", "1")
                .put("title", "Leak").put("linkml", linkml).put("owl", owl).put("shacl", shacl);
        bundle.putObject("sha256").put("linkml", com.ash.suci.ontology.OntologyBundle.sha256(linkml))
                .put("owl", com.ash.suci.ontology.OntologyBundle.sha256(owl)).put("shacl", com.ash.suci.ontology.OntologyBundle.sha256(shacl));
        publishOntology("root", json.writeValueAsString(bundle)).andExpect(status().isCreated());
        mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", bearer("lk-steward")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"" + w.fees + "\",\"ontologyIri\":\"" + ont + "\",\"versionIri\":\"" + ontV + "\"}")).andExpect(status().isOk());
        String heldCanary = w.canary(plan.length);
        String heldText = w.text(heldCanary, "Leak held").replace("---\ntitle:", "---\ntype: Spaceship\ntitle:");
        String[] held = publishLeak("lk-pub", w.fees, heldText, null, "HELD");
        eds.add(new com.ash.suci.eval.leakage.World.Edition(w.fees, held[0], held[1], heldCanary, false));
        acqs.add(new com.ash.suci.eval.leakage.World.Acquisition(held[2], w.fees, "lk-pub"));
        String holdId;
        try (Connection c = ds.getConnection(); var ps = c.prepareStatement("SELECT hold_id::text FROM hold_shelf WHERE card_id = ?::uuid")) {
            ps.setString(1, held[0]);
            try (var rs = ps.executeQuery()) {
                org.junit.jupiter.api.Assertions.assertTrue(rs.next(), "the Edition is on the Hold Shelf");
                holdId = rs.getString(1);
            }
        }
        var holds = List.of(new com.ash.suci.eval.leakage.World.Hold(holdId, w.fees, held[0]));

        java.util.Map<String, String> auth = new java.util.HashMap<>();
        for (String u : List.of("lk-pub", "lk-rhea", "lk-cass", "lk-will", "lk-ada", "lk-dina", "lk-noah", "lk-ex", "lk-gone", "lk-audra", "lk-gina")) {
            auth.put(u, longBearer(u));
        }
        for (String bot : List.of("lk-bot", "lk-bot-off", "lk-wide", "lk-orphan")) {
            auth.put(bot, "Bearer " + json.readTree(mvc.perform(post("/api/v1/admin/people/" + bot + "/keys").header("Authorization", bearer("sys"))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"label\":\"leak\"}")).andExpect(status().isCreated()).andReturn().getResponse()
                    .getContentAsString()).path("token").asText());
        }
        for (String off : List.of("lk-bot-off", "lk-gone")) {
            mvc.perform(post("/api/v1/admin/people/" + off + "/deactivate").header("Authorization", bearer("sys"))).andExpect(status().isOk());
        }

        // the IdP's SCIM key, and a leaver it made: a reader of Retail with a token, a key and a session, then set inactive through SCIM
        com.ash.suci.persistence.PgPeople people = new com.ash.suci.persistence.PgPeople(ds);
        String scimKey = "Bearer " + people.issueKey("lk-scim", "leak", 1, "setup").token();
        String scimType = "application/scim+json";
        String leaver = json.readTree(mvc.perform(post("/api/v1/scim/v2/Users").header("Authorization", scimKey).contentType(scimType)
                .content("{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"],\"userName\":\"lk-leaver-" + w.run
                        + "@leak.example\",\"displayName\":\"Leaver\",\"active\":true}")).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString()).path("id").asText();
        new PgAccessControl(ds).assignRole(leaver, "reader", CallNumber.parse(w.retail), Instant.now().minusSeconds(60), "setup");
        new PgIdentities(ds).setPassword(leaver, "leaver-long-password-1", false);
        String leaverKey = "Bearer " + people.issueKey(leaver, "cli", 1, leaver).token();
        String leaverToken = longBearer(leaver);
        String serviceAuth = longBearer("console", "service");
        String session = json.readTree(mvc.perform(post("/api/v1/auth/sessions").header("Authorization", serviceAuth).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + leaver + "\",\"seconds\":1800}")).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString()).path("id").asText();
        for (String a : List.of(leaverToken, leaverKey)) {                  // they could read, so what follows is the leaving and not a dead login
            mvc.perform(get("/api/v1/editions/" + eds.get(1).cardId() + "/content").header("Authorization", a)).andExpect(status().isOk());
        }
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/v1/scim/v2/Users/" + leaver)
                .header("Authorization", scimKey).contentType(scimType).content("{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:PatchOp\"],"
                        + "\"Operations\":[{\"op\":\"Replace\",\"value\":{\"active\":\"False\"}}]}")).andExpect(status().isOk());
        org.junit.jupiter.api.Assertions.assertTrue(new PgAccessControl(ds).scope(leaver, com.ash.suci.core.access.Permission.READ,
                com.ash.suci.core.access.AsOf.now()).allowed().isEmpty(), "a leaver's Library Card admits nothing, the graph included");

        var none = java.util.Set.<String>of();
        List<com.ash.suci.eval.leakage.World.Actor> actors = new java.util.ArrayList<>(w.actors(auth));
        actors.add(new com.ash.suci.eval.leakage.World.Actor("lk-scim", scimKey, true, none, none, none, none, none, false, none, true, null));
        actors.add(new com.ash.suci.eval.leakage.World.Actor(leaver, leaverToken, false, none, none, none, none, none, false, none, false, session));
        actors.add(new com.ash.suci.eval.leakage.World.Actor(leaver + " (key)", leaverKey, false, none, none, none, none, none, false));
        var world = new com.ash.suci.eval.leakage.World(w.nodes, eds, actors, acqs, holds, serviceAuth);
        var graphs = w.graphProbe(ds);
        var report = new com.ash.suci.eval.leakage.LeakageSuite(java.net.URI.create("http://localhost:" + port), world, graphs).run();
        java.nio.file.Files.writeString(java.nio.file.Path.of("target", "leakage-report.md"), report.markdown());
        System.out.println("leakage suite: " + report.probes() + " probes, " + report.findings().size() + " findings");
        org.junit.jupiter.api.Assertions.assertTrue(report.clean(), report.markdown().lines().limit(60).collect(java.util.stream.Collectors.joining("\n")));
        org.junit.jupiter.api.Assertions.assertTrue(report.probes() > 1500, "the suite ran: " + report.probes() + " probes");

        // The control: the suite told that people see less (or more) than they do must report it, for every kind of probe. Rhea is said
        // to see nothing; Cass, the curator of Cards, to review no hold; the SCIM key to be an ordinary reader; and Rhea, still active
        // with a live session, to have left.
        var byName = new java.util.HashMap<String, com.ash.suci.eval.leakage.World.Actor>();
        world.actors().forEach(x -> byName.put(x.name(), x));
        var rhea = byName.get("lk-rhea");
        var cass = byName.get("lk-cass");
        String rheaSession = json.readTree(mvc.perform(post("/api/v1/auth/sessions").header("Authorization", serviceAuth).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"lk-rhea\",\"seconds\":600}")).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString()).path("id").asText();
        var blind = new com.ash.suci.eval.leakage.World.Actor("lk-rhea", rhea.authorization(), true, none, none, none, none, none, false);
        var blindCurator = new com.ash.suci.eval.leakage.World.Actor("lk-cass", cass.authorization(), true, cass.scopes(), cass.denied(), cass.reads(),
                cass.curates(), cass.writes(), false, none, false, null);
        var scimAsReader = new com.ash.suci.eval.leakage.World.Actor("lk-scim", scimKey, true, java.util.Set.of(w.retail), none,
                java.util.Set.of(w.terms), none, none, false);
        var notLeft = new com.ash.suci.eval.leakage.World.Actor("lk-rhea", rhea.authorization(), false, none, none, none, none, none, false, none, false,
                rheaSession);
        var control = new com.ash.suci.eval.leakage.LeakageSuite(java.net.URI.create("http://localhost:" + port),
                new com.ash.suci.eval.leakage.World(w.nodes, eds, List.of(blind, blindCurator, scimAsReader, notLeft), acqs, holds, serviceAuth), graphs).run();
        java.util.function.BiFunction<String, java.util.function.Predicate<com.ash.suci.eval.leakage.LeakageSuite.Finding>, Long> found =
                (who, f) -> control.findings().stream().filter(x -> x.actor().equals(who)).filter(f).count();
        String detail = "the suite sees a leak when there is one:\n" + control.markdown();
        org.junit.jupiter.api.Assertions.assertTrue(control.count(com.ash.suci.eval.leakage.LeakageSuite.Kind.CONTENT) >= 4
                && control.count(com.ash.suci.eval.leakage.LeakageSuite.Kind.EXISTENCE) >= 10, detail);
        org.junit.jupiter.api.Assertions.assertTrue(found.apply("lk-rhea", x -> x.kind() == com.ash.suci.eval.leakage.LeakageSuite.Kind.GRAPH) >= 3,
                "graph: " + detail);
        org.junit.jupiter.api.Assertions.assertTrue(found.apply("lk-cass", x -> x.probe().contains("holdshelf")
                && x.kind() == com.ash.suci.eval.leakage.LeakageSuite.Kind.EXISTENCE) >= 2, "hold shelf: " + detail);
        org.junit.jupiter.api.Assertions.assertTrue(found.apply("lk-cass", x -> x.probe().contains("holdshelf")
                && x.kind() == com.ash.suci.eval.leakage.LeakageSuite.Kind.COUNT) >= 1, "hold shelf count: " + detail);
        org.junit.jupiter.api.Assertions.assertTrue(found.apply("lk-scim", x -> x.kind() == com.ash.suci.eval.leakage.LeakageSuite.Kind.MISS) >= 3
                && found.apply("lk-scim", x -> x.kind() == com.ash.suci.eval.leakage.LeakageSuite.Kind.ACCESS && x.probe().contains("scim")) >= 1,
                "SCIM key: " + detail);
        org.junit.jupiter.api.Assertions.assertTrue(found.apply("lk-rhea", x -> x.kind() == com.ash.suci.eval.leakage.LeakageSuite.Kind.ACCESS
                && x.probe().contains("session")) == 1, "session: " + detail);
    }

    // ------------------------------------------------------------------------------------------------- ontology Editions and bindings (S7)

    static final String RISK_ONT = "https://ns.test.example/risk";

    /** A small ontology bundle written here, as suci-packs' compiler shapes it ({@code owlExtra} changes the content, not the IRIs). */
    String ontologyBundle(String version, String owlExtra) throws Exception {
        String vIri = RISK_ONT + "/" + version;
        String owl = "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
                + "@prefix risk: <https://ns.test.example/risk#> .\n<" + RISK_ONT + "> a owl:Ontology ; owl:versionIRI <" + vIri + "> .\n"
                + "risk:Counterparty a owl:Class ; rdfs:label \"Counterparty\" .\n" + owlExtra;
        String shacl = "@prefix sh: <http://www.w3.org/ns/shacl#> .\n@prefix risk: <https://ns.test.example/risk#> .\n"
                + "risk:CounterpartyShape a sh:NodeShape ; sh:targetClass risk:Counterparty ; sh:closed true .\n";
        String linkml = "id: " + RISK_ONT + "\nname: risk\nversion: " + version + "\nclasses:\n  Counterparty: {}\n";
        var b = json.createObjectNode();
        b.put("format", "suci-ontology-bundle/1").put("ontologyIri", RISK_ONT).put("versionIri", vIri).put("version", version)
                .put("title", "Risk test ontology").put("linkml", linkml).put("owl", owl).put("shacl", shacl);
        b.putObject("sha256").put("linkml", com.ash.suci.ontology.OntologyBundle.sha256(linkml)).put("owl", com.ash.suci.ontology.OntologyBundle.sha256(owl))
                .put("shacl", com.ash.suci.ontology.OntologyBundle.sha256(shacl));
        b.putObject("compiler").put("tool", "test").put("linkml", "none");
        return json.writeValueAsString(b);
    }

    org.springframework.test.web.servlet.ResultActions publishOntology(String who, String body) throws Exception {
        return mvc.perform(post("/api/v1/ontologies").header("Authorization", bearer(who)).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void ontologyEditionsArePublishedOnceSignedAndChecked() throws Exception {
        // a real bundle from suci-packs' compiler
        byte[] real = getClass().getResourceAsStream("/ontology/suci-test-bundle.json").readAllBytes();
        String realIri = json.readTree(real).path("versionIri").asText();
        mvc.perform(post("/api/v1/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON).content(real))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.versionIri").value(realIri))
                .andExpect(jsonPath("$.sha256").value(com.ash.suci.ontology.OntologyBundle.sha256(real)))
                .andExpect(jsonPath("$.signature.verified").value(true));
        mvc.perform(post("/api/v1/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON).content(real))
                .andExpect(status().isOk()).andExpect(jsonPath("$.versionIri").value(realIri));          // the same bytes: the same Edition
        publishOntology("root", ontologyBundle("1.0.0", "")).andExpect(status().isCreated());
        publishOntology("root", ontologyBundle("1.0.0", "")).andExpect(status().isOk());
        publishOntology("root", ontologyBundle("1.0.0", "risk:Extra a owl:Class .\n")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SUC-1009"));
        // a changed text under the old hash, broken Turtle, a version the OWL does not declare, too big, not JSON: refused
        var tampered = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(ontologyBundle("1.1.0", ""));
        tampered.put("owl", tampered.get("owl").asText() + "risk:Sneaky a owl:Class .\n");
        publishOntology("root", json.writeValueAsString(tampered)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("SHA-256 of the owl")));
        publishOntology("root", ontologyBundle("1.2.0", "risk:Broken a ")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.startsWith("the OWL is not valid Turtle")));
        var wrongVersion = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(ontologyBundle("1.3.0", ""));
        wrongVersion.put("versionIri", RISK_ONT + "/9.9.9");
        publishOntology("root", json.writeValueAsString(wrongVersion)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("owl:versionIRI")));
        publishOntology("root", "x".repeat(8 * 1024 * 1024 + 1)).andExpect(status().isPayloadTooLarge());
        publishOntology("priya", "x".repeat(9 * 1024 * 1024)).andExpect(status().isForbidden());           // the right before the body
        mvc.perform(post("/api/v1/ontologies").header("Authorization", bearer("root")).header("Idempotency-Key", "big-ontology-1")
                .contentType(MediaType.APPLICATION_JSON).content("x".repeat(8 * 1024 * 1024 + 1))).andExpect(status().isPayloadTooLarge());
        var nul = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(ontologyBundle("1.5.0", ""));
        nul.put("title", "Risk\u0000");
        publishOntology("root", json.writeValueAsString(nul)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("NUL")));
        var nulCompiler = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(ontologyBundle("1.6.0", ""));
        nulCompiler.putObject("compiler").put("tool", "x\u0000");
        publishOntology("root", json.writeValueAsString(nulCompiler)).andExpect(status().isBadRequest());
        var nested = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(ontologyBundle("1.7.0", ""));
        String deep = nested.get("owl").asText() + "risk:Deep risk:p " + "(".repeat(300_000) + ")".repeat(300_000) + " .\n";
        nested.put("owl", deep);
        ((com.fasterxml.jackson.databind.node.ObjectNode) nested.get("sha256")).put("owl", com.ash.suci.ontology.OntologyBundle.sha256(deep));
        publishOntology("root", json.writeValueAsString(nested)).andExpect(status().isBadRequest());
        var otherBytes = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(ontologyBundle("1.0.0", ""));
        publishOntology("root", json.writeValueAsString(otherBytes).replace("{\"format\"", "{ \"format\""))
                .andExpect(status().isConflict());                                // the same content in other bytes: the contract says same bytes
        publishOntology("root", "not json").andExpect(status().isBadRequest());
        publishOntology("priya", ontologyBundle("1.4.0", "")).andExpect(status().isForbidden());            // a reader does not publish
        publishOntology("vic", ontologyBundle("2.0.0", "")).andExpect(status().isCreated());                 // an admin of another Library does

        mvc.perform(get("/api/v1/ontologies").header("Authorization", bearer("priya"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.you.publish").value(false))
                .andExpect(jsonPath("$.ontologies[?(@.ontologyIri == '" + RISK_ONT + "')].editions[*].versionIri",
                        org.hamcrest.Matchers.contains(RISK_ONT + "/2.0.0", RISK_ONT + "/1.0.0")));               // newest first
        mvc.perform(get("/api/v1/ontologies").header("Authorization", bearer("root"))).andExpect(jsonPath("$.you.publish").value(true));
        mvc.perform(get("/api/v1/ontologies/edition").param("versionIri", RISK_ONT + "/1.0.0").header("Authorization", bearer("priya")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ontologyIri").value(RISK_ONT)).andExpect(jsonPath("$.publishedBy").value("root"))
                .andExpect(jsonPath("$.owl").value(org.hamcrest.Matchers.containsString("owl:versionIRI")))
                .andExpect(jsonPath("$.signature.algorithms", org.hamcrest.Matchers.contains("ML-DSA-65", "Ed25519")))
                .andExpect(jsonPath("$.signature.verified").value(true));
        mvc.perform(get("/api/v1/ontologies/edition").param("versionIri", RISK_ONT + "/7.0.0").header("Authorization", bearer("priya")))
                .andExpect(status().isNotFound());
        // a changed text in the catalogue no longer verifies (the table refuses changes: the trigger is lifted for the test only)
        try (Connection c = DriverManager.getConnection(url, System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"),
                System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "")); Statement st = c.createStatement()) {
            org.junit.jupiter.api.Assertions.assertThrows(java.sql.SQLException.class,
                    () -> st.execute("UPDATE suci.ontology_editions SET title = 'x' WHERE version_iri = '" + RISK_ONT + "/2.0.0'"));
            st.execute("ALTER TABLE suci.ontology_editions DISABLE TRIGGER ontology_editions_append_only");
            st.execute("UPDATE suci.ontology_editions SET owl = owl || ' ' WHERE version_iri = '" + RISK_ONT + "/2.0.0'");
            st.execute("ALTER TABLE suci.ontology_editions ENABLE TRIGGER ontology_editions_append_only");
        }
        mvc.perform(get("/api/v1/ontologies/edition").param("versionIri", RISK_ONT + "/2.0.0").header("Authorization", bearer("priya")))
                .andExpect(jsonPath("$.signature.verified").value(false));
    }

    @Test
    void ontologyBindingsInheritNearestWinsAndAreBitemporal() throws Exception {
        String bank = "o=Bank", credit = "ou=Credit,ou=Risk,o=Bank", policy = "cn=Credit Policy,ou=Credit,ou=Risk,o=Bank";
        String iri = "https://ns.test.example/limits";
        String[] versions = {"1", "2"};
        for (String v : versions) {
            String vIri = iri + "/" + v;
            String owl = "<" + iri + "> a <http://www.w3.org/2002/07/owl#Ontology> ; <http://www.w3.org/2002/07/owl#versionIRI> <" + vIri + "> .";
            String shacl = "<urn:test:shape> a <http://www.w3.org/ns/shacl#NodeShape> .", linkml = "id: " + iri;
            var b = json.createObjectNode().put("format", "suci-ontology-bundle/1").put("ontologyIri", iri).put("versionIri", vIri).put("version", v)
                    .put("title", "Limits").put("linkml", linkml).put("owl", owl).put("shacl", shacl);
            b.putObject("sha256").put("linkml", com.ash.suci.ontology.OntologyBundle.sha256(linkml)).put("owl", com.ash.suci.ontology.OntologyBundle.sha256(owl))
                    .put("shacl", com.ash.suci.ontology.OntologyBundle.sha256(shacl));
            publishOntology("root", json.writeValueAsString(b)).andExpect(status().isCreated());
        }
        String before = Instant.now().toString();
        Thread.sleep(20);
        String eff = "$.effective[?(@.ontologyIri == '" + iri + "')]";
        // bind at the Library, pin another version below it: the nearest wins
        mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"" + bank + "\",\"ontologyIri\":\"" + iri + "\",\"versionIri\":\"" + iri + "/1\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.versionIri").value(iri + "/1")).andExpect(jsonPath("$.boundBy").value("root"));
        mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"" + credit + "\",\"ontologyIri\":\"" + iri + "\",\"versionIri\":\"" + iri + "/9\"}"))
                .andExpect(status().isNotFound());                                                       // not a published Edition
        // the impact preview first: binding 2 at Credit changes Credit and its Volumes
        mvc.perform(post("/api/v1/stacks/ontologies/preview").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"" + credit + "\",\"ontologyIri\":\"" + iri + "\",\"versionIri\":\"" + iri + "/2\",\"action\":\"BIND\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replaces").doesNotExist())
                .andExpect(jsonPath("$.nodesAffected").value(org.hamcrest.Matchers.greaterThan(1)))
                .andExpect(jsonPath("$.volumesAffected").value(org.hamcrest.Matchers.greaterThan(0)))
                .andExpect(jsonPath("$.editionsAffected").isNumber());
        mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"" + credit + "\",\"ontologyIri\":\"" + iri + "\",\"versionIri\":\"" + iri + "/2\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/stacks/ontologies").param("at", policy).header("Authorization", bearer("priya"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.callNumber").value(policy)).andExpect(jsonPath("$.direct").isEmpty())
                .andExpect(jsonPath(eff + ".versionIri", org.hamcrest.Matchers.contains(iri + "/2")))
                .andExpect(jsonPath(eff + ".from", org.hamcrest.Matchers.contains(credit)))
                .andExpect(jsonPath("$.you.bind").value(false));
        mvc.perform(get("/api/v1/stacks/ontologies").param("at", credit).header("Authorization", bearer("root")))
                .andExpect(jsonPath("$.direct[?(@.ontologyIri == '" + iri + "')].versionIri", org.hamcrest.Matchers.contains(iri + "/2")))
                .andExpect(jsonPath("$.direct[0].from").doesNotExist())
                .andExpect(jsonPath("$.inherited[?(@.ontologyIri == '" + iri + "')].from", org.hamcrest.Matchers.contains(bank)))
                .andExpect(jsonPath(eff + ".from", org.hamcrest.Matchers.contains(credit))).andExpect(jsonPath("$.you.bind").value(true));
        // a change at the Library now leaves Credit alone: it keeps its own
        mvc.perform(post("/api/v1/stacks/ontologies/preview").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"" + bank + "\",\"ontologyIri\":\"" + iri + "\",\"versionIri\":\"" + iri + "/2\",\"action\":\"BIND\"}"))
                .andExpect(jsonPath("$.replaces").value(iri + "/1")).andExpect(jsonPath("$.shadowedBelow", org.hamcrest.Matchers.contains(credit)));
        mvc.perform(post("/api/v1/stacks/ontologies/preview").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"" + credit + "\",\"ontologyIri\":\"" + iri + "\",\"action\":\"UNBIND\"}"))
                .andExpect(jsonPath("$.replaces").value(iri + "/2")).andExpect(jsonPath("$.versionIri").value(iri + "/1"))
                .andExpect(jsonPath("$.nodesAffected").value(org.hamcrest.Matchers.greaterThan(1)));
        // bitemporal: as of before any binding there was none
        mvc.perform(get("/api/v1/stacks/ontologies").param("at", policy).param("validAt", before).param("knownAt", before)
                .header("Authorization", bearer("priya"))).andExpect(jsonPath(eff).isEmpty());
        String pinned = Instant.now().toString();
        Thread.sleep(20);
        // unbind: the Library's binding applies again; as of before, the pin still shows
        mvc.perform(delete("/api/v1/stacks/ontologies").param("at", credit).param("ontologyIri", iri).header("Authorization", bearer("root")))
                .andExpect(status().isNoContent());
        mvc.perform(delete("/api/v1/stacks/ontologies").param("at", credit).param("ontologyIri", iri).header("Authorization", bearer("root")))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/stacks/ontologies").param("at", policy).header("Authorization", bearer("priya")))
                .andExpect(jsonPath(eff + ".versionIri", org.hamcrest.Matchers.contains(iri + "/1"))).andExpect(jsonPath(eff + ".from", org.hamcrest.Matchers.contains(bank)));
        mvc.perform(get("/api/v1/stacks/ontologies").param("at", policy).param("validAt", pinned).param("knownAt", pinned)
                .header("Authorization", bearer("priya"))).andExpect(jsonPath(eff + ".versionIri", org.hamcrest.Matchers.contains(iri + "/2")));
        // a binding holds from now or a past date, never from a future one
        mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"" + credit + "\",\"ontologyIri\":\"" + iri + "\",\"versionIri\":\"" + iri + "/2\",\"validFrom\":\""
                        + Instant.now().plusSeconds(86400) + "\"}")).andExpect(status().isBadRequest());
        // a reader may look but not bind (403 where she sees the node, 404 where she does not); nor see bindings where she cannot see
        mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", bearer("priya")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"" + bank + "\",\"ontologyIri\":\"" + iri + "\",\"versionIri\":\"" + iri + "/2\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", bearer("priya")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"o=Vault\",\"ontologyIri\":\"" + iri + "\",\"versionIri\":\"" + iri + "/2\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/stacks/ontologies").param("at", "o=Vault").param("ontologyIri", iri).header("Authorization", bearer("priya")))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/stacks/ontologies/preview").header("Authorization", bearer("priya")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"at\":\"o=Vault\",\"ontologyIri\":\"" + iri + "\",\"versionIri\":\"" + iri + "/2\",\"action\":\"BIND\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/stacks/ontologies").param("at", "o=Vault").header("Authorization", bearer("priya"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/stacks/ontologies").param("at", "o=Nowhere").header("Authorization", bearer("priya"))).andExpect(status().isNotFound());
        // every change audited, with exactly ALLOWED, DENIED or FAILED
        try (Connection c = DriverManager.getConnection(url, System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"),
                System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "")); Statement st = c.createStatement();
                java.sql.ResultSet rs = st.executeQuery("SELECT action || ' ' || outcome FROM suci.audit_log WHERE action LIKE 'ontology.%' AND target LIKE '%"
                        + iri + "%'")) {
            List<String> lines = new java.util.ArrayList<>();
            while (rs.next()) {
                lines.add(rs.getString(1));
            }
            org.junit.jupiter.api.Assertions.assertTrue(lines.containsAll(List.of("ontology.bind ALLOWED", "ontology.bind DENIED", "ontology.bind FAILED",
                    "ontology.unbind ALLOWED", "ontology.unbind FAILED", "ontology.unbind DENIED", "ontology.preview DENIED")), lines.toString());
        }
    }

    /** A chunked body (no Content-Length) over the limit is refused once one byte too many has arrived: the server never holds it. */
    @Test
    void anOversizeChunkedBodyIsRefusedWhileItArrives() throws Exception {
        var http = java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1).build();
        java.util.function.BiFunction<String, Long, java.net.http.HttpResponse<String>> send = (path, bytes) -> {
            long[] sent = {0};
            var body = java.net.http.HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.InputStream() {
                @Override
                public int read() {
                    return sent[0]++ < bytes ? 'x' : -1;
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    if (sent[0] >= bytes) {
                        return -1;
                    }
                    int n = (int) Math.min(len, bytes - sent[0]);
                    java.util.Arrays.fill(b, off, off + n, (byte) 'x');
                    sent[0] += n;
                    return n;
                }
            });
            try {
                return http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + path))
                        .header("Authorization", path.startsWith("/api/v1/ontologies") ? bearer("root") : bearer("wes")).POST(body).build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        org.junit.jupiter.api.Assertions.assertEquals(413, send.apply("/api/v1/ontologies", 8L * 1024 * 1024 + 256 * 1024).statusCode());
        org.junit.jupiter.api.Assertions.assertEquals(413,
                send.apply("/api/v1/editions?volume=cn%3DTwice%2Cou%3DCredit%2Cou%3DRisk%2Co%3DBank", 1536L * 1024).statusCode());
    }
}
