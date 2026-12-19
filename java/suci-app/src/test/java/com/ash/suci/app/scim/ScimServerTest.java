// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.scim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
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
import com.ash.suci.persistence.PgPeople;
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
import java.util.ArrayList;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** SCIM 2.0 as Entra drives it, the leaver, and the lanes: the SCIM key is for SCIM only and nothing else may call SCIM. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class ScimServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-xyz";
    static final MediaType SCIM = MediaType.parseMediaType("application/scim+json");
    static final String PATCH_OP = "urn:ietf:params:scim:api:messages:2.0:PatchOp";
    static final CallNumber CREDIT = CallNumber.parse("ou=Credit,ou=Risk,o=Bank");
    static String admin, name, url, user, pw, scimKey, personKey;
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
        name = "suci_scim_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed");
        PgDirectory dir = new PgDirectory(ds);
        dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(CallNumber.parse("ou=Risk,o=Bank"), NodeType.WING, "Risk");
        dir.add(CREDIT, NodeType.STACK, "Credit");
        PgAccessControl ac = new PgAccessControl(ds);
        ac.addPrincipal("idp-scim", PrincipalKind.SERVICE, "The bank's SCIM client");
        ac.assignRole("idp-scim", "provisioner", null, Instant.now().minusSeconds(60), "setup");
        ac.addPrincipal("sys", PrincipalKind.USER, "System Admin");
        ac.assignRole("sys", "system-admin", null, Instant.now().minusSeconds(60), "setup");
        ac.addPrincipal("cleo", PrincipalKind.USER, "Cleo Compliance");
        ac.assignRole("cleo", "compliance-officer", null, Instant.now().minusSeconds(60), "setup");
        ac.addPrincipal("priya", PrincipalKind.USER, "Priya Raman");
        ac.assignRole("priya", "reader", CallNumber.parse("o=Bank"), Instant.now().minusSeconds(60), "setup");
        PgPeople people = new PgPeople(ds);
        scimKey = "Bearer " + people.issueKey("idp-scim", "entra", 30, "setup").token();
        personKey = "Bearer " + people.issueKey("priya", "cli", 30, "priya").token();
        registry.add("suci.node.id", () -> "scim-1");
        registry.add("suci.node.address", () -> "http://localhost:19498");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-scim-home");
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

    static String token(String sub, String... roles) {
        return "Bearer " + Tokens.mint(sub, List.of(roles), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    MockHttpServletRequestBuilder scim(MockHttpServletRequestBuilder b, String body) {
        MockHttpServletRequestBuilder r = b.header("Authorization", scimKey).accept(SCIM);
        return body == null ? r : r.contentType(SCIM).content(body);
    }

    JsonNode body(org.springframework.test.web.servlet.ResultActions a) throws Exception {
        return json.readTree(a.andReturn().getResponse().getContentAsString());
    }

    String newUser(String userName, String externalId) throws Exception {
        return body(mvc.perform(scim(post("/api/v1/scim/v2/Users"), "{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"],\"userName\":\"" + userName
                + "\",\"externalId\":\"" + externalId + "\",\"displayName\":\"" + userName + " D\",\"active\":true}")).andExpect(status().isCreated())).get("id").asText();
    }

    String newGroup(String displayName) throws Exception {
        return body(mvc.perform(scim(post("/api/v1/scim/v2/Groups"), "{\"displayName\":\"" + displayName + "\"}")).andExpect(status().isCreated())).get("id").asText();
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

    String patchActive(String id, String value) throws Exception {
        return body(mvc.perform(scim(patch("/api/v1/scim/v2/Users/" + id), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Replace\",\"value\":{\"active\":\""
                + value + "\"}}]}")).andExpect(status().isOk())).get("active").asText();
    }

    @Test
    void anEntraStyleSequenceIsAccepted() throws Exception {
        mvc.perform(scim(get("/api/v1/scim/v2/ServiceProviderConfig"), null)).andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(SCIM))
                .andExpect(jsonPath("$.patch.supported").value(true)).andExpect(jsonPath("$.bulk.supported").value(false));
        mvc.perform(scim(get("/api/v1/scim/v2/ResourceTypes"), null)).andExpect(status().isOk()).andExpect(jsonPath("$.totalResults").value(2));
        mvc.perform(scim(get("/api/v1/scim/v2/Schemas"), null)).andExpect(status().isOk()).andExpect(jsonPath("$.totalResults").value(2));

        // Entra first asks whether the person exists
        mvc.perform(scim(get("/api/v1/scim/v2/Users").param("filter", "userName eq \"Alice@Bank.com\""), null)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalResults").value(0)).andExpect(jsonPath("$.schemas[0]").value("urn:ietf:params:scim:api:messages:2.0:ListResponse"));
        String created = mvc.perform(scim(post("/api/v1/scim/v2/Users"), "{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"],\"externalId\":\"oid-alice\","
                + "\"userName\":\"alice@bank.com\",\"active\":true,\"displayName\":\"Alice A\",\"name\":{\"givenName\":\"Alice\",\"familyName\":\"A\"},"
                + "\"emails\":[{\"primary\":true,\"type\":\"work\",\"value\":\"alice@bank.com\"}],\"phoneNumbers\":[{\"value\":\"1\"}]}"))
                .andExpect(status().isCreated()).andExpect(content().contentTypeCompatibleWith(SCIM)).andExpect(jsonPath("$.userName").value("alice@bank.com"))
                .andExpect(jsonPath("$.emails[0].value").value("alice@bank.com")).andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.meta.resourceType").value("User")).andReturn().getResponse().getContentAsString();
        String alice = json.readTree(created).get("id").asText();
        assertTrue(alice.startsWith("scim-"));
        // a duplicate, in any case, is 409 uniqueness; so is a taken externalId
        mvc.perform(scim(post("/api/v1/scim/v2/Users"), "{\"userName\":\"ALICE@bank.com\"}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.scimType").value("uniqueness")).andExpect(jsonPath("$.schemas[0]").value("urn:ietf:params:scim:api:messages:2.0:Error"))
                .andExpect(jsonPath("$.status").value("409"));
        mvc.perform(scim(post("/api/v1/scim/v2/Users"), "{\"userName\":\"other@bank.com\",\"externalId\":\"oid-alice\"}")).andExpect(status().isConflict());
        // lookup differing in case; and combined with and
        mvc.perform(scim(get("/api/v1/scim/v2/Users").param("filter", "userName eq \"ALICE@BANK.COM\""), null)).andExpect(jsonPath("$.totalResults").value(1))
                .andExpect(jsonPath("$.Resources[0].id").value(alice));
        mvc.perform(scim(get("/api/v1/scim/v2/Users").param("filter", "USERNAME EQ \"alice@bank.com\" AND externalId eq \"oid-alice\""), null))
                .andExpect(jsonPath("$.totalResults").value(1));
        mvc.perform(scim(get("/api/v1/scim/v2/Users").param("filter", "userName eq \"alice@bank.com\" and externalId eq \"nope\""), null))
                .andExpect(jsonPath("$.totalResults").value(0));
        mvc.perform(scim(get("/api/v1/scim/v2/Users").param("filter", "id eq \"" + alice + "\""), null)).andExpect(jsonPath("$.totalResults").value(1));
        mvc.perform(scim(get("/api/v1/scim/v2/Users").param("filter", "userName co \"ali\""), null)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.scimType").value("invalidFilter"));

        // Entra sends active as the string "False", with no path
        assertEquals("false", patchActive(alice, "False"));
        mvc.perform(scim(get("/api/v1/scim/v2/Users/" + alice), null)).andExpect(jsonPath("$.active").value(false));
        assertEquals("true", patchActive(alice, "True"));
        mvc.perform(scim(patch("/api/v1/scim/v2/Users/" + alice), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Replace\",\"path\":\"displayName\","
                + "\"value\":\"Alice Z\"},{\"op\":\"replace\",\"path\":\"emails[type eq \\\"work\\\"].value\",\"value\":\"az@bank.com\"}]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.displayName").value("Alice Z")).andExpect(jsonPath("$.emails[0].value").value("az@bank.com"));
        mvc.perform(scim(patch("/api/v1/scim/v2/Users/" + alice), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Replace\",\"path\":\"active\","
                + "\"value\":\"maybe\"}]}")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.scimType").value("invalidValue"));
        mvc.perform(scim(patch("/api/v1/scim/v2/Users/" + alice), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Replace\",\"path\":\"roles\","
                + "\"value\":\"admin\"}]}")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.scimType").value("invalidPath"));

        // groups: create, add and remove members, the filter form
        String bob = newUser("bob@bank.com", "oid-bob");
        String group = body(mvc.perform(scim(post("/api/v1/scim/v2/Groups"), "{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:Group\"],\"displayName\":\"Risk Team\","
                + "\"externalId\":\"g-risk-team\",\"members\":[]}")).andExpect(status().isCreated()).andExpect(jsonPath("$.members.length()").value(0))).get("id").asText();
        mvc.perform(scim(get("/api/v1/scim/v2/Groups").param("filter", "displayName eq \"risk team\""), null)).andExpect(jsonPath("$.totalResults").value(1));
        mvc.perform(scim(patch("/api/v1/scim/v2/Groups/" + group), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Add\",\"path\":\"members\","
                + "\"value\":[{\"value\":\"" + alice + "\"},{\"value\":\"" + bob + "\"}]}]}")).andExpect(status().isOk()).andExpect(jsonPath("$.members.length()").value(2));
        mvc.perform(scim(get("/api/v1/scim/v2/Users/" + alice), null)).andExpect(jsonPath("$.groups[0].value").value(group));
        mvc.perform(scim(patch("/api/v1/scim/v2/Groups/" + group), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Remove\","
                + "\"path\":\"members[value eq \\\"" + alice + "\\\"]\"}]}")).andExpect(status().isOk()).andExpect(jsonPath("$.members.length()").value(1))
                .andExpect(jsonPath("$.members[0].value").value(bob));
        mvc.perform(scim(patch("/api/v1/scim/v2/Groups/" + group), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Remove\",\"path\":\"members\","
                + "\"value\":[{\"value\":\"" + bob + "\"}]}]}")).andExpect(jsonPath("$.members.length()").value(0));
        mvc.perform(scim(patch("/api/v1/scim/v2/Groups/" + group), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Add\",\"path\":\"members\","
                + "\"value\":[{\"value\":\"not-a-person\"}]}]}")).andExpect(status().isBadRequest());
        mvc.perform(scim(put("/api/v1/scim/v2/Groups/" + group), "{\"displayName\":\"Risk Team 2\",\"members\":[{\"value\":\"" + alice + "\"}]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.displayName").value("Risk Team 2")).andExpect(jsonPath("$.members.length()").value(1));

        // paging
        long base = body(mvc.perform(scim(get("/api/v1/scim/v2/Users").param("count", "0"), null))).get("totalResults").asLong();
        newUser("c1@bank.com", "oid-c1");
        newUser("c2@bank.com", "oid-c2");
        newUser("c3@bank.com", "oid-c3");
        mvc.perform(scim(get("/api/v1/scim/v2/Users").param("startIndex", "2").param("count", "2"), null)).andExpect(jsonPath("$.startIndex").value(2))
                .andExpect(jsonPath("$.itemsPerPage").value(2)).andExpect(jsonPath("$.totalResults").value((int) (base + 3)));
        mvc.perform(scim(get("/api/v1/scim/v2/Users").param("count", "0"), null)).andExpect(jsonPath("$.itemsPerPage").value(0)).andExpect(jsonPath("$.totalResults").value((int) (base + 3)));

        // unknown, and what SCIM did not make, answer 404 in SCIM's form
        mvc.perform(scim(get("/api/v1/scim/v2/Users/nobody"), null)).andExpect(status().isNotFound()).andExpect(jsonPath("$.schemas[0]").value("urn:ietf:params:scim:api:messages:2.0:Error"));
        mvc.perform(scim(get("/api/v1/scim/v2/Users/priya"), null)).andExpect(status().isNotFound());
        mvc.perform(scim(delete("/api/v1/scim/v2/Users/priya"), null)).andExpect(status().isNotFound());
        assertEquals("true", sql("SELECT active::text FROM principals WHERE principal_id = 'priya'"));
        mvc.perform(scim(post("/api/v1/scim/v2/Users"), "not json")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.scimType").value("invalidSyntax"));

        // DELETE is soft
        mvc.perform(scim(delete("/api/v1/scim/v2/Users/" + bob), null)).andExpect(status().isNoContent());
        mvc.perform(scim(get("/api/v1/scim/v2/Users/" + bob), null)).andExpect(status().isOk()).andExpect(jsonPath("$.active").value(false));
        mvc.perform(scim(post("/api/v1/scim/v2/Users"), "{\"userName\":\"bob@bank.com\"}")).andExpect(status().isConflict());
        // only the three outcomes are ever written
        assertEquals("0", sql("SELECT count(*) FROM audit_log WHERE outcome NOT IN ('ALLOWED','DENIED','FAILED')"));
        assertTrue(Integer.parseInt(sql("SELECT count(*) FROM audit_log WHERE detail->>'source' = 'SCIM' AND outcome = 'DENIED'")) > 0);
    }

    @Test
    void aLeaverIsRefusedOnTheNextRequestButTheirPastAccessStaysAnswerable() throws Exception {
        String lee = newUser("lee@bank.com", "oid-lee");
        PgAccessControl ac = new PgAccessControl(ds);
        PgPeople people = new PgPeople(ds);
        new PgIdentities(ds).setPassword(lee, "lee-long-password-1", false);
        ac.assignRole(lee, "reader", CREDIT, Instant.now().minusSeconds(60), "setup");
        ac.addPrincipal("lee-bot", PrincipalKind.AGENT, "Lee's assistant");
        String leeKey = "Bearer " + people.issueKey(lee, "cli", 30, lee).token();
        String botKey = "Bearer " + people.issueKey("lee-bot", "bot", 30, lee).token();
        String session = json.readTree(mvc.perform(post("/api/v1/auth/sessions").header("Authorization", token("console", "service")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + lee + "\",\"seconds\":600}")).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();
        String group = newGroup("Leavers' Group");
        mvc.perform(scim(patch("/api/v1/scim/v2/Groups/" + group), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Add\",\"path\":\"members\",\"value\":[{\"value\":\""
                + lee + "\"}]}]}")).andExpect(status().isOk());
        ac.assignRole(group, "writer", CREDIT, Instant.now().minusSeconds(60), "setup");
        ac.grant(new com.ash.suci.core.access.AclEntry(null, CREDIT, lee, com.ash.suci.core.access.Permission.READ, com.ash.suci.core.access.Effect.ALLOW,
                Instant.now().minusSeconds(60), null, "setup", "test"));
        Thread.sleep(50);
        Instant before = Instant.now();
        Thread.sleep(50);
        assertTrue(ac.permissionsAt(lee, CREDIT, AsOf.now()).contains("content.write"));
        mvc.perform(get("/api/v1/me").header("Authorization", token(lee))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/me").header("Authorization", leeKey)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/me").header("Authorization", botKey)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/auth/sessions/" + session).header("Authorization", token("console", "service"))).andExpect(status().isOk());

        patchActive(lee, "False");

        mvc.perform(get("/api/v1/me").header("Authorization", token(lee))).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/me").header("Authorization", leeKey)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/me").header("Authorization", botKey)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/auth/sessions/" + session).header("Authorization", token("console", "service"))).andExpect(status().isUnauthorized());
        // now: nothing. then: everything they had, as it was known
        assertTrue(ac.permissionsAt(lee, CREDIT, AsOf.now()).isEmpty());
        assertTrue(ac.permissionsAt(lee, CREDIT, new AsOf(before, Instant.now())).contains("content.write"));
        assertTrue(ac.permissionsAt(lee, CREDIT, new AsOf(before, Instant.now())).contains("content.read"));
        assertTrue(ac.scope(lee, com.ash.suci.core.access.Permission.READ, AsOf.now()).allowed().isEmpty());
        assertEquals("1", sql("SELECT count(*) FROM audit_log WHERE action = 'scim.user.leave' AND target = ? AND outcome = 'ALLOWED' AND detail->>'source' = 'SCIM'", lee));
        assertEquals("0", sql("SELECT count(*) FROM access_keys WHERE principal_id = ? AND revoked_at IS NULL", lee));

        // reactivation restores nothing: the keys stay revoked, and no role, group or ACL line returns
        assertEquals("true", patchActive(lee, "True"));
        mvc.perform(get("/api/v1/me").header("Authorization", leeKey)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/me").header("Authorization", botKey)).andExpect(status().isUnauthorized());
        assertTrue(ac.permissionsAt(lee, CREDIT, AsOf.now()).isEmpty());
        mvc.perform(scim(get("/api/v1/scim/v2/Users/" + lee), null)).andExpect(jsonPath("$.groups.length()").value(0));
    }

    @Test
    void aScimGroupGrantsNothingUntilARoleIsAssignedToIt() throws Exception {
        String member = newUser("gina@bank.com", "oid-gina");
        String group = newGroup("Credit Readers");
        mvc.perform(scim(patch("/api/v1/scim/v2/Groups/" + group), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Add\",\"path\":\"members\",\"value\":[{\"value\":\""
                + member + "\"}]}]}")).andExpect(status().isOk()).andExpect(jsonPath("$.members.length()").value(1));
        PgAccessControl ac = new PgAccessControl(ds);
        assertTrue(ac.permissionsAt(member, CREDIT, AsOf.now()).isEmpty());
        assertTrue(ac.installationPermissions(member, AsOf.now()).isEmpty());
        ac.assignRole(group, "reader", CREDIT, Instant.now().minusSeconds(5), "setup");
        assertTrue(ac.permissionsAt(member, CREDIT, AsOf.now()).contains("content.read"));
        // no role is ever made by SCIM
        assertEquals("0", sql("SELECT count(*) FROM role_assignments WHERE granted_by = 'idp-scim' AND principal_id NOT LIKE 'scim-%'"));
        mvc.perform(scim(delete("/api/v1/scim/v2/Groups/" + group), null)).andExpect(status().isNoContent());
        assertTrue(ac.permissionsAt(member, CREDIT, AsOf.now()).isEmpty());
        mvc.perform(scim(get("/api/v1/scim/v2/Groups/" + group), null)).andExpect(status().isNotFound());
    }

    @Test
    void membershipOfAGroupWithAPlatformRoleWaitsForASecondPerson() throws Exception {
        String member = newUser("pat@bank.com", "oid-pat");
        String group = newGroup("Auditors");
        PgAccessControl ac = new PgAccessControl(ds);
        ac.assignRole(group, "auditor", null, Instant.now().minusSeconds(5), "setup");
        var held = mvc.perform(scim(patch("/api/v1/scim/v2/Groups/" + group), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Add\",\"path\":\"members\","
                + "\"value\":[{\"value\":\"" + member + "\"}]}]}")).andExpect(status().isOk()).andExpect(jsonPath("$.members.length()").value(0)).andReturn();
        String change = held.getResponse().getHeader("Suci-Approval-Pending");
        assertNotNull(change);
        assertFalse(ac.installationPermissions(member, AsOf.now()).contains("audit.read"));
        // a repeat does not pile up another proposal
        var again = mvc.perform(scim(patch("/api/v1/scim/v2/Groups/" + group), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Add\",\"path\":\"members\","
                + "\"value\":[{\"value\":\"" + member + "\"}]}]}")).andReturn();
        assertEquals(change, again.getResponse().getHeader("Suci-Approval-Pending"));
        // the SCIM key and an ordinary administrator cannot approve; the member cannot approve their own; a holder of change.approve can
        mvc.perform(post("/api/v1/admin/scim/changes/" + change + "/approve").header("Authorization", scimKey)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/scim/changes/" + change + "/approve").header("Authorization", token("priya"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/scim/changes").header("Authorization", token("cleo"))).andExpect(status().isOk()).andExpect(jsonPath("$[0].changeId").value(change));
        mvc.perform(post("/api/v1/admin/scim/changes/" + change + "/approve").header("Authorization", token("cleo"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("APPLIED"));
        assertTrue(ac.installationPermissions(member, AsOf.now()).contains("audit.read"));
        mvc.perform(scim(get("/api/v1/scim/v2/Groups/" + group), null)).andExpect(jsonPath("$.members[0].value").value(member));
        // leaving such a group needs no approval: rights only shrink
        mvc.perform(scim(patch("/api/v1/scim/v2/Groups/" + group), "{\"schemas\":[\"" + PATCH_OP + "\"],\"Operations\":[{\"op\":\"Remove\",\"path\":\"members[value eq \\\""
                + member + "\\\"]\"}]}")).andExpect(jsonPath("$.members.length()").value(0));
        assertFalse(ac.installationPermissions(member, AsOf.now()).contains("audit.read"));
    }

    @Test
    void theScimKeyKeepsToScimAndNothingElseMayCallScim() throws Exception {
        for (String path : List.of("/api/v1/me", "/api/v1/catalog/editions", "/api/v1/admin/people", "/api/v1/admin/audit", "/api/v1/admin/directory",
                "/api/v1/admin/roles", "/api/v1/auth/sessions/x", "/api/v1/scim", "/api/v1/scim/v2/Users/../../me", "/api/v1/scim/v2/%55sers", "/api/v1/scim/v2/Users;x=1")) {
            mvc.perform(get(path).header("Authorization", scimKey)).andExpect(status().isForbidden());
        }
        mvc.perform(post("/api/v1/admin/people").header("Authorization", scimKey).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        // a person's token, an administrator's, the service's, a person's access key: none may call SCIM
        for (String auth : List.of(token("sys"), token("console", "service"), token("idp-scim"), token("cleo", "*"), personKey)) {
            mvc.perform(get("/api/v1/scim/v2/Users").header("Authorization", auth)).andExpect(status().isForbidden());
            mvc.perform(post("/api/v1/scim/v2/Users").header("Authorization", auth).contentType(SCIM).content("{\"userName\":\"x@bank.com\"}")).andExpect(status().isForbidden());
        }
        mvc.perform(get("/api/v1/scim/v2/Users")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/scim/v2/Users").header("Authorization", "Bearer suci_ak_0000000000000000_" + "A".repeat(43))).andExpect(status().isUnauthorized());
        assertEquals("0", sql("SELECT count(*) FROM principals WHERE user_name = 'x@bank.com'"));
        assertTrue(Integer.parseInt(sql("SELECT count(*) FROM audit_log WHERE action = 'scim.refused' AND outcome = 'DENIED'")) > 0);
        // a revoked SCIM key is gone at once
        var key = new PgPeople(ds).issueKey("idp-scim", "spare", 1, "setup");
        mvc.perform(get("/api/v1/scim/v2/Users").header("Authorization", "Bearer " + key.token())).andExpect(status().isOk());
        new PgPeople(ds).revokeKey(key.key().keyId(), "setup");
        mvc.perform(get("/api/v1/scim/v2/Users").header("Authorization", "Bearer " + key.token())).andExpect(status().isUnauthorized());
    }

    @Test
    void aProvisionerStaysAloneAndNeverHoldsContentRights() throws Exception {
        PgAccessControl ac = new PgAccessControl(ds);
        var refused = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                () -> ac.assignRole("idp-scim", "reader", CREDIT, Instant.now().minusSeconds(5), "setup"));
        assertNotNull(refused);
        var people = new ArrayList<>(List.of("sys", "priya"));
        for (String p : people) {
            org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> ac.assignRole(p, "provisioner", null, Instant.now().minusSeconds(5), "setup2"));
        }
    }

    @Test
    void aProvisionerIsSetUpThroughFourEyesAndItsKeyComesOnlyAfterApproval() throws Exception {
        String create = "{\"name\":\"entra-prod\"}";
        mvc.perform(post("/api/v1/admin/scim/provisioners").header("Authorization", token("priya")).contentType(MediaType.APPLICATION_JSON).content(create))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/scim/provisioners").header("Authorization", scimKey).contentType(MediaType.APPLICATION_JSON).content(create))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/scim/provisioners").header("Authorization", token("sys")).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Bad Name\"}"))
                .andExpect(status().isBadRequest());
        String change = body(mvc.perform(post("/api/v1/admin/scim/provisioners").header("Authorization", token("sys")).contentType(MediaType.APPLICATION_JSON).content(create))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.state").value("PROPOSED"))).get("changeId").asText();
        mvc.perform(post("/api/v1/admin/scim/provisioners").header("Authorization", token("sys")).contentType(MediaType.APPLICATION_JSON).content(create))
                .andExpect(status().isConflict());
        // no key until a second person approves; the proposer cannot
        String keyBody = "{\"days\":30}";
        mvc.perform(post("/api/v1/admin/scim/provisioners/entra-prod/keys").header("Authorization", token("sys")).contentType(MediaType.APPLICATION_JSON).content(keyBody))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/v1/admin/roles/changes/" + change + "/approve").header("Authorization", token("sys"))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/roles/changes/" + change + "/approve").header("Authorization", token("cleo"))).andExpect(status().isOk());
        mvc.perform(post("/api/v1/admin/scim/provisioners/entra-prod/keys").header("Authorization", token("priya")).contentType(MediaType.APPLICATION_JSON).content(keyBody))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/scim/provisioners/entra-prod/keys").header("Authorization", token("sys")).contentType(MediaType.APPLICATION_JSON).content("{\"days\":400}"))
                .andExpect(status().isBadRequest());
        JsonNode key = body(mvc.perform(post("/api/v1/admin/scim/provisioners/entra-prod/keys").header("Authorization", token("sys")).contentType(MediaType.APPLICATION_JSON)
                .content(keyBody)).andExpect(status().isCreated()));
        String bearer = "Bearer " + key.get("token").asText();
        mvc.perform(get("/api/v1/scim/v2/Users").header("Authorization", bearer)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/me").header("Authorization", bearer)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/scim/provisioners/entra-prod/keys/" + key.get("keyId").asText() + "/revoke").header("Authorization", token("sys")))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/scim/v2/Users").header("Authorization", bearer)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/admin/scim/provisioners/entra-prod/keys/nope/revoke").header("Authorization", token("sys"))).andExpect(status().isNotFound());
    }

    @Test
    void provisionerSetUpRefusalsAreAuditedAndRevokeReachesOnlyAProvisionersKeys() throws Exception {
        String create = "{\"name\":\"okta-test\"}";
        mvc.perform(post("/api/v1/admin/scim/provisioners").header("Authorization", token("priya")).contentType(MediaType.APPLICATION_JSON).content(create))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/scim/provisioners").header("Authorization", token("sys")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Not Lower\"}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/admin/scim/provisioners").header("Authorization", token("sys")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"priya\"}")).andExpect(status().isConflict());
        assertEquals("0", sql("SELECT count(*) FROM admin_changes WHERE payload->>'principal' = 'priya' AND payload->>'role' = 'provisioner'"),
                "a refused name leaves no proposal");
        mvc.perform(post("/api/v1/admin/scim/provisioners/okta-test/keys").header("Authorization", token("sys")).contentType(MediaType.APPLICATION_JSON)
                .content("{}")).andExpect(status().isConflict());
        for (String target : List.of("okta-test", "Not Lower:%", "priya:%")) {
            assertEquals("1", sql("SELECT count(*) FROM audit_log WHERE action = 'scim.provisioner.create' AND outcome = 'DENIED' AND target LIKE ?", target),
                    target);
        }
        assertEquals("1", sql("SELECT count(*) FROM audit_log WHERE action = 'scim.key.issue' AND outcome = 'DENIED' AND target LIKE 'okta-test%'"));

        // a person's key is not this endpoint's to revoke: it answers as if there were none, and the key still works
        try (Connection c = ds.getConnection(); var st = c.createStatement()) {
            st.execute("INSERT INTO principals (principal_id, kind, display_name) VALUES ('kai', 'USER', 'Kai')");
        }
        var issued = new com.ash.suci.persistence.PgPeople(ds).issueKey("kai", "cli", 5, "kai");
        String kaiBearer = "Bearer " + issued.token();
        String kaiKey = issued.key().keyId();
        mvc.perform(post("/api/v1/admin/scim/provisioners/kai/keys/" + kaiKey + "/revoke").header("Authorization", token("sys")))
                .andExpect(status().isNotFound());
        assertEquals("0", sql("SELECT count(*) FROM access_keys WHERE key_id = ? AND revoked_at IS NOT NULL", kaiKey));
        mvc.perform(get("/api/v1/me").header("Authorization", kaiBearer)).andExpect(status().isOk());
        assertEquals("1", sql("SELECT count(*) FROM audit_log WHERE action = 'scim.key.revoke' AND outcome = 'DENIED' AND target LIKE ?", kaiKey + "%"));
        mvc.perform(post("/api/v1/admin/scim/provisioners/kai/keys/" + kaiKey + "/revoke").header("Authorization", token("priya")))
                .andExpect(status().isForbidden());
        assertEquals("2", sql("SELECT count(*) FROM audit_log WHERE action = 'scim.key.revoke' AND outcome = 'DENIED' AND target LIKE ?", kaiKey + "%"));
    }
}
