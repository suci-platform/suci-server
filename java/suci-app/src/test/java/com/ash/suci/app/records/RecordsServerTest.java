// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.records;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * Legal holds, retention, disposition and certificates in the server (S17 §3 to §5, §9). A compliance officer opens a matter over HTTP and a
 * second one releases it through the change door; a reader of the same Wing, who holds none of these rights, hears of every matter, schedule,
 * item, certificate and node exactly what a caller asking for a missing one hears: the same 404 and the same sentence, never a 403.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext          // its pool is given back: the test server allows 100 connections
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class RecordsServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-records";
    static final String RISK = "ou=Risk,o=Bank", POLICY = "cn=Policy,ou=S," + RISK;
    /** A Volume that is never made: what a hidden one must answer as. */
    static final String NOPE = "cn=Nope,ou=S," + RISK;
    static String admin, name, url, user, pw;
    static Path testHome;

    @Autowired
    MockMvc mvc;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_rserver_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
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
            for (String p : List.of("ivy", "cora", "cole", "kim")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
            }
            ac.assignRole("ivy", "reader", CallNumber.parse(RISK), Instant.now().minusSeconds(3600), "setup");
            try (Connection c = seed.getConnection(); Statement st = c.createStatement()) {
                // the records roles are held at the installation (the empty path)
                st.execute("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) VALUES "
                        + "('cora', 'compliance-officer', '', now() - interval '1 hour', 'setup'), ('cole', 'compliance-officer', '', now() - interval '1 hour', 'setup'), "
                        + "('kim', 'key-custodian', '', now() - interval '1 hour', 'setup')");
                st.execute("INSERT INTO key_rings (ring_id, provider, master_ref, scope_path, created_by) VALUES ('r', 'LOCAL', 'k', 'Bank', 'test')");
            }
        }
        testHome = Files.createDirectories(Path.of("target", "suci-rserver-home-" + UUID.randomUUID())).toAbsolutePath();
        registry.add("suci.node.id", () -> "records-1");
        registry.add("suci.node.address", () -> "http://localhost:19498");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        registry.add("suci.home", testHome::toString);
        registry.add("suci.lake.root", () -> testHome.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.search.embed.models-dir", () -> testHome.resolve("no-models").toString());
        registry.add("suci.retention.sweep-first-seconds", () -> "86400");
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
    void aMatterIsOpenedAndReleasedByTwoOfficersAndIsMissingToEveryoneElse() throws Exception {
        assertEquals(404, get("ivy", "/api/v1/holds").status(), "a reader has no list of matters");
        Answer opened = post("cora", "/api/v1/holds", "{\"code\":\"M-SMITH\",\"title\":\"Smith v Bank\",\"scopes\":[{\"kind\":\"VOLUME\",\"node\":\"" + POLICY + "\"}]}");
        assertEquals(200, opened.status(), opened.text());
        String id = opened.body().path("matterId").asText();
        assertEquals("OPEN", opened.body().path("state").asText());
        assertTrue(!opened.text().contains("Smith v Bank"), "the title is opened on its own page, never in a list");
        assertEquals("Smith v Bank", get("cora", "/api/v1/holds/" + id + "/title").body().path("title").asText());

        Answer missing = get("cora", "/api/v1/holds/" + UUID.randomUUID());
        assertEquals(404, missing.status());
        for (String path : List.of("/api/v1/holds/" + id, "/api/v1/holds/" + id + "/title", "/api/v1/holds/" + id + "/custodians")) {
            Answer hidden = get("ivy", path);
            assertEquals(404, hidden.status(), path);
            assertEquals(missing.detail(), hidden.detail(), "word for word as a missing matter: " + path);
        }
        assertEquals(404, get("cora", "/api/v1/holds/not-a-matter").status());
        Answer scope = post("ivy", "/api/v1/holds/" + id + "/scopes", "{\"kind\":\"VOLUME\",\"node\":\"" + POLICY + "\"}");
        assertEquals(404, scope.status());
        assertEquals(missing.detail(), scope.detail());
        assertEquals(404, post("ivy", "/api/v1/holds/" + id + "/scopes", "{\"kind\":\"WHAT\"}").status(), "a malformed scope from a reader: 404 (B2)");
        assertEquals(404, post("ivy", "/api/v1/holds/" + id + "/release", "{\"reason\":\"Let it go now.\"}").status());
        assertEquals(404, post("cora", "/api/v1/holds/" + id + "/scopes", "{\"kind\":\"NODE\",\"node\":\"" + NOPE + "\"}").status(), "a missing node");

        Answer release = post("cora", "/api/v1/holds/" + id + "/release", "{\"reason\":\"The case settled.\"}");
        assertEquals(200, release.status(), release.text());
        assertEquals("OPEN", get("cora", "/api/v1/holds/" + id).body().path("state").asText(), "a release waits for a second person");
        Answer approved = post("cole", "/api/v1/admin/changes/" + release.body().path("changeId").asText() + "/approve", "{}");
        assertEquals(200, approved.status(), approved.text());
        assertEquals("RELEASED", get("cora", "/api/v1/holds/" + id).body().path("state").asText());
    }

    @Test
    void retentionDispositionAndCertificatesAreMissingToAReader() throws Exception {
        assertEquals(404, get("ivy", "/api/v1/retention/schedules").status());
        assertEquals(404, get("ivy", "/api/v1/retention/bindings").status());
        assertEquals(200, get("cora", "/api/v1/retention/schedules").status());
        Answer schedule = post("cora", "/api/v1/retention/schedules", "{\"code\":\"RS-7Y\",\"period\":\"P7Y\",\"trigger\":\"SUPERSEDED\",\"action\":\"REVIEW\","
                + "\"citation\":\"SEC 17a-4(b)(4)\",\"reason\":\"Broker-dealer records are kept seven years.\"}");
        assertEquals(200, schedule.status(), schedule.text());
        assertEquals(404, post("ivy", "/api/v1/retention/schedules", "{\"code\":\"RS-1Y\",\"period\":\"P1Y\",\"trigger\":\"PUBLISHED\",\"action\":\"REVIEW\","
                + "\"citation\":\"Policy\",\"reason\":\"A reader tries to set a schedule.\"}").status());

        Answer nope = post("cora", "/api/v1/retention/bindings", "{\"node\":\"" + NOPE + "\",\"schedule\":\"" + UUID.randomUUID() + "\",\"reason\":\"Bind it here.\"}");
        Answer hidden = post("ivy", "/api/v1/retention/bindings", "{\"node\":\"" + POLICY + "\",\"schedule\":\"" + UUID.randomUUID() + "\",\"reason\":\"Bind it here.\"}");
        assertEquals(404, nope.status());
        assertEquals(404, hidden.status());
        assertEquals(nope.detail(), hidden.detail(), "a node one may not manage answers as a missing one");
        Answer noEvents = get("cora", "/api/v1/retention/events?volume={v}", NOPE);
        Answer hiddenEvents = get("ivy", "/api/v1/retention/events?volume={v}", POLICY);
        assertEquals(404, noEvents.status());
        assertEquals(404, hiddenEvents.status());
        assertEquals(noEvents.detail(), hiddenEvents.detail());
        assertEquals(404, post("ivy", "/api/v1/retention/events", "{\"volume\":\"" + POLICY + "\",\"concept\":\"https://bank.example/onto#AccountClosed\",\"occurredOn\":\"2026-01-02\"}").status());
        // B2: the right before the value, so a malformed body from a caller without the right is still the 404 of a missing thing
        for (String[] door : new String[][] {{"/api/v1/holds", "{}"}, {"/api/v1/holds", "{\"code\":\"lower case\",\"scopes\":[{\"kind\":\"WHAT\"}]}"},
                {"/api/v1/retention/schedules", "{}"}, {"/api/v1/retention/schedules", "{\"code\":\"RS\",\"period\":\"P99999999999999999999Y\"}"},
                {"/api/v1/retention/events", "{\"volume\":\"" + POLICY + "\",\"concept\":\"not an iri\",\"occurredOn\":\"yesterday\"}"},
                {"/api/v1/dispositions/" + UUID.randomUUID() + "/decide", "{\"decision\":\"MAYBE\",\"keepUntil\":\"soon\"}"}}) {
            assertEquals(404, post("ivy", door[0], door[1]).status(), door[0] + " " + door[1]);
        }

        assertEquals(404, get("ivy", "/api/v1/dispositions").status());
        assertEquals(200, get("cora", "/api/v1/dispositions").status());
        String item = UUID.randomUUID().toString();
        Answer noItem = get("cora", "/api/v1/dispositions/" + item);
        assertEquals(404, noItem.status());
        for (String action : List.of("decide", "approve", "destroy")) {
            Answer a = post("ivy", "/api/v1/dispositions/" + item + "/" + action, "{\"decision\":\"DESTROY\",\"reason\":\"Past its period.\"}");
            assertEquals(404, a.status(), action);
            assertEquals(noItem.detail(), a.detail(), action);
        }
        assertEquals(404, post("kim", "/api/v1/dispositions/" + item + "/destroy", "{}").status());
        Answer noCertificate = get("cora", "/api/v1/certificates/" + UUID.randomUUID());
        Answer readerCertificate = get("ivy", "/api/v1/certificates/" + UUID.randomUUID());
        assertEquals(404, noCertificate.status());
        assertEquals(404, readerCertificate.status());
        assertEquals(noCertificate.detail(), readerCertificate.detail());
        assertEquals(404, get("cora", "/api/v1/certificates/nothing").status());
    }

    record Answer(int status, String text, JsonNode body) {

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
        return new Answer(response.getStatus(), text, body);
    }

    Answer get(String who, String template, Object... vars) throws Exception {
        return send(who, MockMvcRequestBuilders.get(template, vars));
    }

    Answer post(String who, String path, String body) throws Exception {
        return send(who, MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON).content(body));
    }
}
