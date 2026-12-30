// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.records;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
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
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * DSAR cases and erasures in the server (S17 §6, §9). A privacy officer proposes a case over HTTP and a compliance officer opens it through the
 * change door; the queued search runs. A reader, and the compliance officer too (who holds no dsar.manage), hear of the case, its hits and its
 * close exactly what a caller asking for a missing case hears: the same 404 and the same sentence, never a 403. Erasures likewise.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext          // its pool is given back: the test server allows 100 connections
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class PrivacyServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-privacy";
    static final String RISK = "ou=Risk,o=Bank", POLICY = "cn=Policy,ou=S," + RISK;
    static String admin, name, url, user, pw;
    static Path testHome;

    @Autowired
    MockMvc mvc;
    @Autowired
    DsarSearchJob searchJob;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_pserver_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
            // CONFIGURATION: Sūci's sessions never log statement parameters (the DSAR search refuses otherwise)
            st.execute("ALTER DATABASE " + name + " SET log_parameter_max_length = 0");
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource seed = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(seed);
            dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse("ou=S," + RISK), NodeType.STACK, "S");
            dir.add(CallNumber.parse(POLICY), NodeType.VOLUME, "Policy");
            PgAccessControl ac = new PgAccessControl(seed);
            for (String p : List.of("ivy", "priya", "cora")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
            }
            ac.assignRole("ivy", "reader", CallNumber.parse(RISK), Instant.now().minusSeconds(3600), "setup");
            try (Connection c = seed.getConnection(); Statement st = c.createStatement()) {
                st.execute("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) VALUES "
                        + "('priya', 'privacy-officer', '', now() - interval '1 hour', 'setup'), ('cora', 'compliance-officer', '', now() - interval '1 hour', 'setup')");
                st.execute("INSERT INTO key_rings (ring_id, provider, master_ref, scope_path, created_by) VALUES ('r', 'LOCAL', 'k', 'Bank', 'test')");
            }
        }
        testHome = Files.createDirectories(Path.of("target", "suci-pserver-home-" + UUID.randomUUID())).toAbsolutePath();
        registry.add("suci.node.id", () -> "privacy-1");
        registry.add("suci.node.address", () -> "http://localhost:19499");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        registry.add("suci.home", testHome::toString);
        registry.add("suci.lake.root", () -> testHome.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.search.embed.models-dir", () -> testHome.resolve("no-models").toString());
        registry.add("suci.retention.sweep-first-seconds", () -> "86400");
        registry.add("suci.dsar.search-first-seconds", () -> "86400");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            } catch (Exception ignored) {
                // a throwaway database on a test server
            }
        }));
    }

    @AfterAll
    static void cleanUp() throws Exception {
        for (int attempt = 0; testHome != null && Files.exists(testHome) && attempt < 20; attempt++) {
            try (var all = Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    Files.deleteIfExists(f);
                }
            } catch (java.io.IOException | java.io.UncheckedIOException e) {
                Thread.sleep(250);
            }
        }
    }

    @Test
    void aHiddenCaseAnswersAsAMissingOne() throws Exception {
        assertEquals(404, get("ivy", "/api/v1/dsar/cases").status(), "a reader has no list of cases");
        assertEquals(404, post("ivy", "/api/v1/dsar/cases", "{\"names\":[\"Jane Roe\"]}").status(), "nor proposes one");
        Answer proposed = post("priya", "/api/v1/dsar/cases", "{\"names\":[\"Jane Roe\",\"4471-0098\"],\"reason\":\"An article 15 request.\"}");
        assertEquals(200, proposed.status(), proposed.text());
        assertFalse(proposed.text().contains("Jane"), "the subject is never echoed");
        String id = proposed.body().path("caseId").asText();
        assertEquals(404, get("priya", "/api/v1/dsar/cases/" + id + "/subject").status(), "the proposer does not read it to approve it");
        assertEquals(404, get("ivy", "/api/v1/dsar/cases/" + id + "/subject").status(), "nor does a reader");
        Answer read = get("cora", "/api/v1/dsar/cases/" + id + "/subject");
        assertEquals(200, read.status(), read.text());
        assertTrue(read.text().contains("Jane Roe"), "the approver reads what will be searched for");
        assertEquals("no-store", read.cacheControl());
        Answer opened = post("cora", "/api/v1/admin/changes/" + proposed.body().path("changeId").asText() + "/approve", "{}");
        assertEquals(200, opened.status(), opened.text());
        assertFalse(opened.text().contains("Jane"), "nor shown to the approver");
        searchJob.run();
        Answer page = get("priya", "/api/v1/dsar/cases/" + id);
        assertEquals("SEARCHED", page.body().path("state").asText(), page.text());
        assertEquals(200, get("priya", "/api/v1/dsar/cases/" + id + "/hits").status());

        Answer missing = get("priya", "/api/v1/dsar/cases/" + UUID.randomUUID());
        assertEquals(404, missing.status());
        for (String who : List.of("ivy", "cora")) {
            for (String path : List.of("/api/v1/dsar/cases/" + id, "/api/v1/dsar/cases/" + id + "/hits")) {
                Answer hidden = get(who, path);
                assertEquals(404, hidden.status(), who + " " + path);
                assertEquals(missing.detail(), hidden.detail(), "word for word as a missing case: " + who + " " + path);
            }
            Answer close = post(who, "/api/v1/dsar/cases/" + id + "/close", "{}");
            assertEquals(404, close.status());
            assertEquals(missing.detail(), close.detail());
        }
        assertEquals(404, get("priya", "/api/v1/dsar/cases/not-a-case").status());
        assertEquals(404, get("ivy", "/api/v1/dsar/tasks/" + UUID.randomUUID()).status());
        // a malformed body from a stranger is still the missing thing: the right is judged before the values
        Answer malformed = post("ivy", "/api/v1/dsar/cases", "{\"names\":[]}");
        assertEquals(404, malformed.status(), "a malformed case from a reader");
        assertEquals(missing.detail(), malformed.detail());
        Answer review = post("ivy", "/api/v1/dsar/cases/" + id + "/hits/" + UUID.randomUUID() + "/review", "{\"review\":\"MAYBE\"}");
        assertEquals(404, review.status(), "a malformed review from a reader");
        assertEquals(400, post("priya", "/api/v1/dsar/cases", "{\"names\":[]}").status(), "the officer hears what is wrong");
        assertEquals(200, post("priya", "/api/v1/dsar/cases/" + id + "/close", "{}").status());
        Answer closed = get("priya", "/api/v1/dsar/cases/" + id + "/hits");
        assertEquals(0, closed.body().path("hits").size(), "a closed case shows its state only");
    }

    @Test
    void erasuresAreMissingToAReader() throws Exception {
        assertEquals(404, get("ivy", "/api/v1/erasures").status());
        assertEquals(200, get("priya", "/api/v1/erasures").status());
        Answer noErasure = get("priya", "/api/v1/erasures/" + UUID.randomUUID());
        assertEquals(404, noErasure.status());
        String some = UUID.randomUUID().toString();
        Answer hidden = get("ivy", "/api/v1/erasures/" + some);
        assertEquals(404, hidden.status());
        assertEquals(noErasure.detail(), hidden.detail());
        Answer erase = post("ivy", "/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[\"" + UUID.randomUUID() + "\"]}");
        assertEquals(404, erase.status());
        assertEquals(noErasure.detail(), erase.detail());
        for (String path : List.of("/api/v1/erasures/" + some + "/approve", "/api/v1/erasures/" + some + "/editions/" + some + "/destroy")) {
            Answer a = post("ivy", path, "{\"reason\":\"Erase it now.\"}");
            assertEquals(404, a.status(), path);
            assertEquals(noErasure.detail(), a.detail(), path);
        }
        assertTrue(post("priya", "/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[\"" + UUID.randomUUID() + "\"]}").status() == 404,
                "a missing Edition is a missing thing");
        Answer malformed = post("ivy", "/api/v1/erasures", "{\"basis\":\"NONE\",\"cards\":[]}");
        assertEquals(404, malformed.status(), "a malformed erasure from a reader");
        assertEquals(noErasure.detail(), malformed.detail());
        assertEquals(404, post("cora", "/api/v1/erasures", "{\"basis\":\"ORDER\",\"cards\":[]}").status(),
                "reading erasures (change.approve) is not proposing them");
        assertEquals(400, post("priya", "/api/v1/erasures", "{\"basis\":\"NONE\",\"cards\":[]}").status(), "the proposer hears what is wrong");
    }

    record Answer(int status, String text, JsonNode body, String cacheControl) {

        String detail() {
            return body == null ? "" : body.path("detail").asText();
        }
    }

    Answer send(String who, MockHttpServletRequestBuilder r) throws Exception {
        r.header("Authorization", "Bearer " + Tokens.mint(who, List.of(), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8)));
        var response = mvc.perform(r).andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        JsonNode body = null;
        try {
            body = text.isBlank() ? null : json.readTree(text);
        } catch (Exception notJson) {
            // not JSON
        }
        return new Answer(response.getStatus(), text, body, response.getHeader("Cache-Control"));
    }

    Answer get(String who, String template, Object... vars) throws Exception {
        return send(who, MockMvcRequestBuilders.get(template, vars));
    }

    Answer post(String who, String path, String body) throws Exception {
        return send(who, MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON).content(body));
    }
}
