// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.changes;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Maker-checker over HTTP, as the console's Approvals page drives it, with the switch on (its default). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class MakerCheckerServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-xyz";
    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), VAULT = CallNumber.parse("o=Vault");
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
        name = "suci_mc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed");
        PgDirectory dir = new PgDirectory(ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK, NodeType.WING, "Risk");
        dir.add(VAULT, NodeType.LIBRARY, "Vault");
        PgAccessControl ac = new PgAccessControl(ds);
        Instant past = Instant.now().minusSeconds(60);
        for (String p : List.of("mona", "carl", "gina", "vic", "otto", "sam", "tia", "uma", "wes")) {
            ac.addPrincipal(p, PrincipalKind.USER, p);
        }
        ac.assignRole("mona", "admin", BANK, past, "setup");                     // proposes grants in the Bank
        ac.assignRole("carl", "compliance-officer", BANK, past, "setup");        // approves in the Bank
        ac.assignRole("gina", "compliance-officer", null, past, "setup");        // approves everywhere
        ac.assignRole("vic", "compliance-officer", VAULT, past, "setup");        // approves in the Vault only
        ac.assignRole("otto", "reader", BANK, past, "setup");
        registry.add("suci.node.id", () -> "mc-1");
        registry.add("suci.node.address", () -> "http://localhost:19498");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-mc-home");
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

    JsonNode body(ResultActions a) throws Exception {
        return json.readTree(a.andReturn().getResponse().getContentAsString());
    }

    String sql(String q, Object... args) throws Exception {
        try (Connection c = ds.getConnection(); var ps = c.prepareStatement(q)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    ResultActions grant(String by, String principal, String role, String scope) throws Exception {
        return mvc.perform(post("/api/v1/admin/roles/assignments").header("Authorization", token(by)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"principal\":\"" + principal + "\",\"role\":\"" + role + "\",\"scope\":" + (scope == null ? "null" : "\"" + scope + "\"")
                        + ",\"reason\":\"needs it for the audit\"}"));
    }

    ResultActions act(String by, String id, String action, String body) throws Exception {
        var r = post("/api/v1/admin/changes/" + id + "/" + action).header("Authorization", token(by));
        return mvc.perform(body == null ? r : r.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    boolean holds(String who, String role, CallNumber at) {
        return new PgAccessControl(ds).rolesAt(who, at, AsOf.now()).contains(role);
    }

    @Test
    void everyGrantWaitsForASecondPersonWhoCoversItsNode() throws Exception {
        String id = body(grant("mona", "sam", "reader", "ou=Risk,o=Bank").andExpect(status().isAccepted()).andExpect(jsonPath("$.state").value("PROPOSED")))
                .get("changeId").asText();
        assertFalse(holds("sam", "reader", RISK), "nothing until approved");

        // the list and the detail, in the shapes the console reads
        mvc.perform(get("/api/v1/admin/changes").param("state", "PROPOSED").header("Authorization", token("carl"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.changes[*].changeId", hasItem(id)));
        mvc.perform(get("/api/v1/admin/changes").param("mine", "true").header("Authorization", token("mona")))
                .andExpect(jsonPath("$.changes[0].proposer").value("mona")).andExpect(jsonPath("$.changes[0].diff").doesNotExist());
        mvc.perform(get("/api/v1/admin/changes/" + id).header("Authorization", token("carl"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("role.assign")).andExpect(jsonPath("$.subject").value("sam"))
                .andExpect(jsonPath("$.scope").value("ou=Risk,o=Bank")).andExpect(jsonPath("$.proposedAt").exists()).andExpect(jsonPath("$.expiresAt").exists())
                .andExpect(jsonPath("$.summary").value(startsWith("Grant reader to sam"))).andExpect(jsonPath("$.diff.after.roles", hasItem("reader @ ou=Risk,o=Bank")))
                .andExpect(jsonPath("$.you.approve").value(true)).andExpect(jsonPath("$.you.withdraw").value(false));
        mvc.perform(get("/api/v1/admin/changes/" + id).header("Authorization", token("mona")))
                .andExpect(jsonPath("$.you.approve").value(false)).andExpect(jsonPath("$.you.withdraw").value(true));

        // anyone else: it does not exist
        for (String outsider : List.of("vic", "otto", "sam")) {
            mvc.perform(get("/api/v1/admin/changes/" + id).header("Authorization", token(outsider))).andExpect(status().isNotFound());
            act(outsider, id, "approve", null).andExpect(status().isNotFound());
            mvc.perform(get("/api/v1/admin/changes").header("Authorization", token(outsider))).andExpect(jsonPath("$.changes[*].changeId", not(hasItem(id))));
        }
        mvc.perform(get("/api/v1/admin/changes/not-a-uuid").header("Authorization", token("carl"))).andExpect(status().isNotFound());
        act("mona", id, "approve", null).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SUC-1003"))
                .andExpect(jsonPath("$.detail").value(startsWith("four eyes")));

        act("carl", id, "approve", "{\"note\":\"ticket RISK-12\"}").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("APPLIED"))
                .andExpect(jsonPath("$.decidedBy").value("carl")).andExpect(jsonPath("$.decisionNote").value("ticket RISK-12"));
        assertTrue(holds("sam", "reader", RISK));
        act("gina", id, "approve", null).andExpect(status().isConflict());                                   // decided once
        assertEquals("ALLOWED", sql("SELECT outcome FROM audit_log WHERE action = 'change.approve' AND target = ? AND principal_id = 'carl'", id));
        assertEquals("DENIED", sql("SELECT outcome FROM audit_log WHERE action = 'change.approve' AND target = ? AND principal_id = 'otto'", id));
    }

    @Test
    void rejectNeedsAReasonAndWithdrawIsForTheProposer() throws Exception {
        String id = body(grant("mona", "tia", "writer", "ou=Risk,o=Bank").andExpect(status().isAccepted())).get("changeId").asText();
        act("carl", id, "reject", "{\"reason\":\"short\"}").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SUC-1000"));
        act("carl", id, "withdraw", null).andExpect(status().isForbidden());
        act("carl", id, "reject", "{\"reason\":\"no ticket for this access\"}").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("REJECTED"))
                .andExpect(jsonPath("$.you.approve").value(false));

        String again = body(grant("mona", "tia", "writer", "ou=Risk,o=Bank")).get("changeId").asText();
        act("mona", again, "withdraw", null).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("WITHDRAWN"));
        act("carl", again, "approve", null).andExpect(status().isConflict());
        assertFalse(holds("tia", "writer", RISK));
        mvc.perform(get("/api/v1/admin/changes").param("state", "LATER").header("Authorization", token("carl"))).andExpect(status().isBadRequest());
    }

    @Test
    void aStaleChangeIsRefusedWithStale() throws Exception {
        String id = body(grant("mona", "uma", "reader", "ou=Risk,o=Bank")).get("changeId").asText();
        String other = body(grant("mona", "uma", "writer", "o=Bank")).get("changeId").asText();
        act("carl", other, "approve", null).andExpect(status().isOk());                    // uma's access moved after the first was proposed
        act("carl", id, "approve", null).andExpect(status().isConflict()).andExpect(jsonPath("$.detail").value(startsWith("STALE")));
        mvc.perform(get("/api/v1/admin/changes/" + id).header("Authorization", token("carl"))).andExpect(jsonPath("$.state").value("FAILED"))
                .andExpect(jsonPath("$.failure").value(startsWith("STALE")));
    }

    @Test
    void theOldUrlsStillWorkForOneSprint() throws Exception {
        String role = body(grant("mona", "wes", "reader", "ou=Risk,o=Bank")).get("changeId").asText();
        mvc.perform(post("/api/v1/admin/roles/changes/" + role + "/approve").header("Authorization", token("mona"))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/roles/changes/" + role + "/approve").header("Authorization", token("carl"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("APPLIED")).andExpect(jsonPath("$.assignmentId").exists());
        assertTrue(holds("wes", "reader", RISK));

        String setting = body(mvc.perform(post("/api/v1/admin/settings/changes").header("Authorization", token("mona")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"key\":\"suci.cluster.heartbeat-seconds\",\"value\":\"2\",\"reason\":\"faster failover\"}")).andExpect(status().isAccepted()))
                .get("changeId").asText();
        mvc.perform(post("/api/v1/admin/settings/changes/" + setting + "/approve").header("Authorization", token("carl")))
                .andExpect(status().isNotFound());                                    // a setting reaches the whole installation: not Carl's
        mvc.perform(post("/api/v1/admin/settings/changes/" + setting + "/approve").header("Authorization", token("gina")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("APPLIED"));
        assertEquals("2", sql("SELECT value FROM config_overrides WHERE key = 'suci.cluster.heartbeat-seconds' AND tx_to IS NULL"));
        mvc.perform(post("/api/v1/admin/settings/changes").header("Authorization", token("mona")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"key\":\"suci.admin.maker-checker.enabled\",\"value\":\"false\"}")).andExpect(status().isBadRequest());
    }

    @Test
    void productionRefusesToTurnItOff() {
        var env = new MockEnvironment().withProperty("suci.profile", "production").withProperty(MakerCheckerConfiguration.SWITCH, "false");
        var e = assertThrows(IllegalStateException.class, () -> new MakerCheckerConfiguration().adminChanges(ds, List.of(), null, env));
        assertTrue(e.getMessage().contains(MakerCheckerConfiguration.SWITCH), e.getMessage());
    }
}
