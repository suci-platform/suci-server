// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.people;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgPeople;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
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
import org.springframework.test.web.servlet.ResultActions;

/**
 * Group membership as a grant (Sprint 9 gate): joining a group that holds a role, itself or through a group it is in, gives that role, so
 * it waits for a second person, whoever is added, the administrator included. A group that reaches no role takes a member at once.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class GroupMembershipServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-groups";
    static final String CORP = "o=Corp";
    static String admin, name, url, user, pw;
    static java.nio.file.Path home;

    @Autowired
    MockMvc mvc;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_groups_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource seed = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            new PgDirectory(seed).add(CallNumber.parse(CORP), NodeType.LIBRARY, "Corp");
            PgAccessControl ac = new PgAccessControl(seed);
            PgPeople people = new PgPeople(seed);
            Instant before = Instant.now().minusSeconds(60);
            for (String u : List.of("adele", "bob", "cleo", "dina")) {
                ac.addPrincipal(u, PrincipalKind.USER, u);
            }
            ac.assignRole("adele", "admin", CallNumber.parse(CORP), before, "setup");          // role.assign over Corp: manages its groups
            ac.assignRole("cleo", "compliance-officer", null, before, "setup");                // change.approve over the installation
            for (String g : List.of("corp-readers", "corp-admins", "corp-inner", "corp-empty", "corp-team", "corp-squad")) {
                people.add(g, "GROUP", g, CORP, null);
            }
            ac.assignRole("corp-readers", "reader", CallNumber.parse(CORP), before, "setup");
            ac.assignRole("corp-admins", "admin", CallNumber.parse(CORP), before, "setup");
            ac.addMember("corp-admins", "corp-inner", before);                                 // corp-inner holds no role of its own
        }
        registry.add("suci.node.id", () -> "groups-1");
        registry.add("suci.node.address", () -> "http://localhost:19498");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        home = java.nio.file.Files.createTempDirectory("suci-groups-home");
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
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

    @AfterAll
    static void removeHome() throws java.io.IOException {
        if (home != null && java.nio.file.Files.exists(home)) {
            try (var all = java.nio.file.Files.walk(home)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    java.nio.file.Files.deleteIfExists(f);
                }
            }
        }
    }

    static String bearer(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(600), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    ResultActions add(String who, String group, String member) throws Exception {
        return mvc.perform(post("/api/v1/admin/people/" + group + "/members").header("Authorization", bearer(who)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"member\":\"" + member + "\"}"));
    }

    ResultActions decide(String who, String changeId) throws Exception {
        return mvc.perform(post("/api/v1/admin/changes/" + changeId + "/approve").header("Authorization", bearer(who))
                .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"seen\"}"));
    }

    List<String> members(String group) throws Exception {
        JsonNode g = json.readTree(mvc.perform(get("/api/v1/admin/people/" + group).header("Authorization", bearer("adele")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        List<String> out = new java.util.ArrayList<>();
        g.path("members").forEach(m -> out.add(m.isTextual() ? m.asText() : m.path("id").asText()));
        return out;
    }

    static JsonNode body(ResultActions r) throws Exception {
        return new ObjectMapper().readTree(r.andReturn().getResponse().getContentAsString());
    }

    @Test
    void anAdministratorJoiningAGroupThatHoldsARoleWaitsForASecondPerson() throws Exception {
        JsonNode proposed = body(add("adele", "corp-readers", "adele").andExpect(status().isAccepted()));
        assertEquals("group.member.add", proposed.path("kind").asText());
        assertEquals("PROPOSED", proposed.path("state").asText());
        assertFalse(members("corp-readers").contains("adele"), "not a member until approved");
        String id = proposed.path("changeId").asText();
        assertEquals(403, decide("adele", id).andReturn().getResponse().getStatus(), "four eyes: nobody approves their own membership");
        JsonNode done = body(decide("cleo", id).andExpect(status().isOk()));
        assertEquals("APPLIED", done.path("state").asText(), done.toString());
        assertTrue(members("corp-readers").contains("adele"), "a second person approved it");
    }

    @Test
    void addingSomeoneElseToAGroupWhoseParentHoldsARoleWaitsTooAndAnEmptyGroupDoesNot() throws Exception {
        JsonNode proposed = body(add("adele", "corp-inner", "bob").andExpect(status().isAccepted()));
        assertFalse(members("corp-inner").contains("bob"), "corp-inner is in corp-admins, which holds admin: joining it is a grant");
        String id = proposed.path("changeId").asText();
        JsonNode change = json.readTree(mvc.perform(get("/api/v1/admin/changes/" + id).header("Authorization", bearer("cleo"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertEquals("bob", change.path("subject").asText());
        assertEquals(CORP, change.path("scope").asText(), "every role it reaches is in Corp: an approver over Corp suffices");
        assertTrue(change.path("diff").path("after").path("rolesGained").toString().contains("admin"), change.toString());
        int bobs = decide("bob", id).andReturn().getResponse().getStatus();
        assertTrue(bobs == 403 || bobs == 404, "nor the person joining (who cannot approve, so does not see it): " + bobs);
        assertEquals("APPLIED", body(decide("cleo", id).andExpect(status().isOk())).path("state").asText());
        assertTrue(members("corp-inner").contains("bob"));
        // a group that reaches no role takes a member at once, as before
        add("adele", "corp-empty", "bob").andExpect(status().isOk());
        assertTrue(members("corp-empty").contains("bob"));
    }

    @Test
    void aJoinToAGroupWaitingToJoinARoleMakesThatChangeStale() throws Exception {
        String id = body(add("adele", "corp-readers", "corp-team").andExpect(status().isAccepted())).path("changeId").asText();
        JsonNode change = json.readTree(mvc.perform(get("/api/v1/admin/changes/" + id).header("Authorization", bearer("cleo"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertEquals("[]", change.path("diff").path("after").path("membersGaining").toString(), "the approver sees who is inside the group: " + change);
        // a join the approver did not see (written past the door, which would now propose it) moves the basis
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement()) {
            st.execute("INSERT INTO suci.group_members (group_id, member_id, valid_from, source) VALUES ('corp-team', 'dina', now(), 'MANUAL')");
        }
        var r = decide("cleo", id).andReturn().getResponse();
        assertEquals(409, r.getStatus(), r.getContentAsString());
        assertTrue(r.getContentAsString().contains("STALE"), r.getContentAsString());
        assertFalse(members("corp-readers").contains("corp-team"));
    }

    @Test
    void joiningAGroupThatIsWaitingToJoinARoleIsProposedToo() throws Exception {
        String id = body(add("adele", "corp-readers", "corp-squad").andExpect(status().isAccepted())).path("changeId").asText();
        JsonNode join = body(add("adele", "corp-squad", "adele").andExpect(status().isAccepted()));
        assertEquals("group.member.add", join.path("kind").asText(), "corp-squad reaches no role yet, but would at approval");
        assertFalse(members("corp-squad").contains("adele"), "not a member until approved");
        JsonNode done = body(decide("cleo", id).andExpect(status().isOk()));
        assertEquals("APPLIED", done.path("state").asText(), "nothing moved, so the group's own change still applies: " + done);
        assertTrue(members("corp-readers").contains("corp-squad"));
    }
}
