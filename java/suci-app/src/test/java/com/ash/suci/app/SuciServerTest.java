// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import java.nio.file.Files;
import java.nio.file.Path;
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
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class SuciServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-xyz";
    static String admin, name;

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
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            CallNumber bank = CallNumber.parse("o=Bank");
            new PgDirectory(ds).add(bank, NodeType.LIBRARY, "Bank");
            PgAccessControl ac = new PgAccessControl(ds);
            ac.addPrincipal("priya", PrincipalKind.USER, "Priya Raman");
            ac.addPrincipal("root", PrincipalKind.USER, "Platform Admin");
            ac.assignRole("priya", "reader", bank, Instant.now().minusSeconds(60), "setup");
            ac.assignRole("root", "library-admin", bank, Instant.now().minusSeconds(60), "setup");
            PgIdentities ids = new PgIdentities(ds);
            ids.setPassword("priya", "priya-long-password", false);
            ids.setPassword("root", "root-long-password!", false);
        }
        Path yaml = Files.createTempFile("suci-test", ".yaml");
        Files.writeString(yaml, """
                node: { id: test-1, address: "http://localhost:17490" }
                database: { url: "%s", user: "%s", password: "%s", pool-size: 4 }
                lake: { root: /tmp/suci-test-lake }
                cluster: { heartbeat-seconds: 1, lease-seconds: 3 }
                auth: { token-secret: "%s" }
                """.formatted(url, user, pw, SECRET), StandardCharsets.UTF_8);
        System.setProperty(SuciConfig.PROPERTY, yaml.toString());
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

    static final String SERVICE = bearer("console", "service");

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
        mvc.perform(post("/api/v1/auth/login").header("Authorization", SERVICE).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"priya\",\"password\":\"wrong-password-x\"}")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/auth/login").header("Authorization", SERVICE).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"priya\",\"password\":\"priya-long-password\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("Priya Raman")).andExpect(jsonPath("$.admin").value(false));
    }

    @Test
    void aSessionIsSharedAndEndsEverywhere() throws Exception {
        String body = mvc.perform(post("/api/v1/auth/sessions").header("Authorization", SERVICE).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"root\",\"seconds\":600}")).andExpect(status().isCreated()).andExpect(jsonPath("$.admin").value(true))
                .andReturn().getResponse().getContentAsString();
        String id = json.readTree(body).get("id").asText();
        mvc.perform(get("/api/v1/auth/sessions/" + id).header("Authorization", SERVICE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.user.username").value("root"));
        mvc.perform(delete("/api/v1/auth/sessions/" + id).header("Authorization", SERVICE)).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/auth/sessions/" + id).header("Authorization", SERVICE)).andExpect(status().isUnauthorized());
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
                .andExpect(jsonPath("$.menus[*].label", not(hasItem("Library"))));   // administrators get no content access by default
    }
}
