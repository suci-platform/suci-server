// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.ripple;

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
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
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

/**
 * The ripple in the server (S16 §3, §5), end to end: the diff follower and worker work out Policy @1 → @2 (VaR EUR 12m → 10m), the ripple
 * matcher and worker then give the procedure that quotes 12m one {@code ripple.quote} task for its owner, and the procedure behind a wall none.
 * A task, an Edition, a run, a notice or a Volume the caller may not see is the same 404 as one that is not there, word for word; the
 * withheld count is for {@code ripple.oversee} alone.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext          // its pool is given back: the test server allows 100 connections
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class RippleServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-ripple";
    static final String RISK = "ou=Risk,o=Bank", OPS = "ou=Ops,o=Bank", WALL = "ou=Wall,o=Bank", HR = "ou=HR,o=Bank";
    static final String POLICY = "cn=Policy,ou=S," + RISK, PROC = "cn=Proc,ou=S," + OPS, DESK = "cn=Desk,ou=S," + WALL;
    static final String TITLE = "Market Risk Limits Policy";
    static final String OLD = "The VaR limit for the trading desk is EUR 12m at 99% confidence over one day.";
    static final String NEW = "The VaR limit for the trading desk is EUR 10m at 99% confidence over one day.";
    static final String QUOTE = "The desk keeps its VaR under the EUR 12m limit set by the policy.";
    static String admin, name, url, user, pw;
    static UUID policy2;
    static Path testHome;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    com.ash.suci.app.security.Authority authority;
    @Autowired
    RippleReaders readers;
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
            for (String wing : List.of(RISK, OPS, WALL, HR)) {
                dir.add(CallNumber.parse(wing), NodeType.WING, wing.substring(3, wing.indexOf(',')));
                dir.add(CallNumber.parse("ou=S," + wing), NodeType.STACK, "S");
            }
            dir.add(CallNumber.parse(POLICY), NodeType.VOLUME, "Policy");
            dir.add(CallNumber.parse(PROC), NodeType.VOLUME, "Proc");
            dir.add(CallNumber.parse(DESK), NodeType.VOLUME, "Desk");
            PgAccessControl ac = new PgAccessControl(seed);
            Instant past = Instant.now().minusSeconds(3600);
            for (String p : List.of("owen", "wally", "cara", "hana", "cora", "rita")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
            }
            ac.assignRole("owen", "reader", CallNumber.parse(RISK), past, "setup");
            ac.assignRole("owen", "reader", CallNumber.parse(OPS), past, "setup");
            ac.assignRole("wally", "reader", CallNumber.parse(WALL), past, "setup");
            ac.assignRole("cara", "reader", CallNumber.parse(RISK), past, "setup");
            ac.assignRole("cara", "curator", CallNumber.parse(OPS), past, "setup");
            ac.assignRole("hana", "reader", CallNumber.parse(HR), past, "setup");
            ac.assignRole("rita", "reader", CallNumber.parse(RISK), past, "setup");
            ac.assignRole("cora", "compliance-officer", CallNumber.parse("o=Bank"), past, "setup");
            try (Connection c = seed.getConnection()) {
                exec(c, "INSERT INTO key_rings (ring_id, provider, master_ref, scope_path, created_by) VALUES ('r', 'LOCAL', 'k', 'Bank', 'test')");
                exec(c, "INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-ripple', 'ripple-1', '\\x00', '\\x00', 'LOCAL')");
                edition(c, PROC, 1, "Desk procedure", QUOTE, "12m", "12000000");
                edition(c, DESK, 1, "Desk procedure", QUOTE, "12m", "12000000");
                exec(c, "INSERT INTO volume_owners (node_id, principal_id, set_by, change_id) SELECT node_id, 'owen', 'cara', gen_random_uuid() FROM library_nodes "
                        + "WHERE call_number = '" + PROC + "'");
                exec(c, "INSERT INTO volume_owners (node_id, principal_id, set_by, change_id) SELECT node_id, 'wally', 'cara', gen_random_uuid() FROM library_nodes "
                        + "WHERE call_number = '" + DESK + "'");
                edition(c, POLICY, 1, TITLE, OLD, "12m", "12000000");
                policy2 = edition(c, POLICY, 2, TITLE, NEW, "10m", "10000000");
            }
        }
        testHome = Files.createDirectories(Path.of("target", "suci-rserver-home-" + UUID.randomUUID())).toAbsolutePath();
        registry.add("suci.node.id", () -> "ripple-1");
        registry.add("suci.node.address", () -> "http://localhost:19498");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        registry.add("suci.home", testHome::toString);
        registry.add("suci.lake.root", () -> testHome.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.search.embed.models-dir", () -> testHome.resolve("no-models").toString());
        registry.add("suci.diff.follow-millis", () -> "200");
        registry.add("suci.diff.compute-millis", () -> "200");
        registry.add("suci.ripple.match-millis", () -> "200");
        registry.add("suci.ripple.run-millis", () -> "200");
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

    /**
     * A published Edition of a Volume, with its passages chunked: a title, one sentence and the number in it at {@code mark}, straight into the
     * catalogue (the Dock is not under test).
     */
    static UUID edition(Connection c, String volume, int version, String title, String sentence, String mark, String value) throws Exception {
        UUID card;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                + "signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, ?, ?, repeat('a', 64), '\\x00', 'sk-ripple', '{}', "
                + "'NONE', 'delta', 's', ? FROM library_nodes WHERE call_number = ? RETURNING card_id")) {
            ps.setInt(1, version);
            ps.setString(2, "v=" + version + "," + volume);
            ps.setString(3, "urn:dn:v=" + version + "," + volume);
            ps.setString(4, volume);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                card = rs.getObject(1, UUID.class);
            }
        }
        int at = 0;
        for (String[] p : List.of(new String[] {"0", title}, new String[] {"1", sentence})) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, "
                    + "chunker_version, content) SELECT card_id, card_no, ?, 'TEXT', 'en', '', ?, ?, ?, 'c1', ? FROM catalog_cards WHERE card_id = ?")) {
                ps.setInt(1, Integer.parseInt(p[0]));
                ps.setString(2, "char=" + at + "," + (at + p[1].length()));
                ps.setInt(3, p[1].split("\\s+").length);
                ps.setString(4, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(p[1].getBytes(StandardCharsets.UTF_8))));
                ps.setString(5, p[1]);
                ps.setObject(6, card);
                ps.executeUpdate();
            }
            at += p[1].length() + 1;
        }
        exec(c, "INSERT INTO chunk_state (card_id, version, passages) VALUES ('" + card + "', 'c1', 2)");
        int span = title.length() + 1 + sentence.indexOf(mark);
        exec(c, "INSERT INTO facts (card_id, tier, ordinal, kind, subject_iri, concept_iri, op, value, value_text, currency, span_ref, extractor) VALUES ('" + card
                + "', 1, 0, 'LIMIT', 'urn:desk:fx', 'urn:concept:var', '=', " + value + ", 'EUR " + value + "', 'EUR', 'char=" + span + "," + (span + 3) + "', 't1')");
        exec(c, "INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', 'PUBLISHED', 'test')");
        return card;
    }

    static void exec(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    record Answer(int status, String text, JsonNode body) {
        /** The answer without {@code instance}, which only echoes the caller's own request path: for comparing two refusals byte for byte. */
        String same() {
            if (body instanceof com.fasterxml.jackson.databind.node.ObjectNode o) {
                com.fasterxml.jackson.databind.node.ObjectNode copy = o.deepCopy();
                copy.remove("instance");
                return copy.toString();
            }
            return text;
        }
    }

    Answer send(String who, MockHttpServletRequestBuilder r) throws Exception {
        r.header("Authorization", "Bearer " + Tokens.mint(who, List.of(), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8)));
        var response = mvc.perform(r).andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        return new Answer(response.getStatus(), text, text.isBlank() ? null : json.readTree(text));
    }

    Answer get(String who, String path) throws Exception {
        return send(who, org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path));
    }

    Answer post(String who, String path, String body) throws Exception {
        return send(who, org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    Answer put(String who, String path, String body) throws Exception {
        return send(who, org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(path).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** Waits until the Policy's ripple has run (the diff worked out first), then gives owen's tasks in every state (another test may close one). */
    JsonNode rippled() throws Exception {
        long until = System.nanoTime() + 60_000_000_000L;
        while (count("SELECT count(*) FROM ripple_runs WHERE card_id = '" + policy2 + "' AND state = 'DONE'") == 0) {
            if (System.nanoTime() > until) {
                throw new AssertionError("timed out waiting for the ripple of Policy @2");
            }
            Thread.sleep(200);
        }
        com.fasterxml.jackson.databind.node.ArrayNode all = json.createArrayNode();
        for (String state : List.of("open", "done", "dismissed")) {
            Answer a = get("owen", "/api/v1/tasks?state=" + state);
            assertEquals(200, a.status(), a.text());
            all.addAll((com.fasterxml.jackson.databind.node.ArrayNode) a.body().path("items"));
        }
        return all;
    }

    UUID owensTask() throws Exception {
        JsonNode items = rippled();
        for (JsonNode t : items) {
            if (t.path("document").asText().equals(node(PROC).toString())) {
                return UUID.fromString(t.path("taskId").asText());
            }
        }
        throw new AssertionError("owen has no task about the procedure: " + items);
    }

    UUID node(String call) throws Exception {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT node_id FROM library_nodes WHERE call_number = ?")) {
            ps.setString(1, call);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    long count(String sql) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void theQuotingProceduresOwnerGetsOneQuoteTaskWithBothValues() throws Exception {
        JsonNode items = rippled();
        JsonNode task = null;
        for (JsonNode t : items) {
            if (t.path("document").asText().equals(node(PROC).toString())) {
                task = t;
            }
        }
        assertTrue(task != null, items.toString());
        assertEquals("ripple.quote", task.path("kind").asText());
        assertEquals(POLICY, task.path("source").path("callNumber").asText(), task.toString());
        JsonNode change = task.path("source").path("changes").get(0);
        assertEquals(0, change.path("old").path("value").decimalValue().compareTo(new java.math.BigDecimal("12000000")), task.toString());
        assertEquals(0, change.path("now").path("value").decimalValue().compareTo(new java.math.BigDecimal("10000000")), task.toString());
        assertEquals(0, count("SELECT count(*) FROM tasks WHERE node_id = '" + node(DESK) + "'"), "no task across the wall, and no row");
        assertTrue(count("SELECT count(*) FROM audit_log WHERE action = 'ripple.run' AND outcome = 'ALLOWED'") >= 1);
        assertEquals(0, count("SELECT count(*) FROM audit_log WHERE action = 'ripple.run' AND detail::text LIKE '%withheld%'"), "never the withheld count");
    }

    @Test
    void aHiddenTaskIsTheSame404AsAMissingOne() throws Exception {
        UUID task = owensTask();
        Answer mine = get("owen", "/api/v1/tasks/" + task);
        assertEquals(200, mine.status(), mine.text());
        Answer hidden = get("wally", "/api/v1/tasks/" + task);
        Answer missing = get("wally", "/api/v1/tasks/" + UUID.randomUUID());
        Answer notAnId = get("wally", "/api/v1/tasks/nope");
        assertEquals(404, hidden.status(), hidden.text());
        assertEquals("There is no such task.", hidden.body().path("detail").asText(), hidden.text());
        assertEquals(hidden.same(), missing.same(), "a task the caller may not see answers as one that is not there");
        assertEquals(hidden.same(), notAnId.same());
        assertEquals(0, get("wally", "/api/v1/tasks").body().path("items").size(), "the walled owner has no task");
        Answer closing = post("wally", "/api/v1/tasks/" + task + "/close", "{\"state\":\"DONE\",\"note\":\"Not mine.\"}");
        assertEquals(hidden.same(), closing.same(), "nor may they close it");
    }

    @Test
    void closingNeedsTaskWorkAndTheNoteIsSealedAndAudited() throws Exception {
        UUID task = owensTask();
        Answer bad = post("cara", "/api/v1/tasks/" + task + "/close", "{\"state\":\"OPEN\"}");
        assertEquals(400, bad.status(), bad.text());
        Answer owner = post("owen", "/api/v1/tasks/" + task + "/close", "{\"state\":\"DONE\",\"note\":\"Mine.\"}");
        assertEquals(403, owner.status(), "the owner sees the task but holds no task.work there: " + owner.text());
        assertEquals("Closing a task needs task.work at its document.", owner.body().path("detail").asText());
        assertFalse(get("owen", "/api/v1/tasks/" + task).body().path("mayClose").asBoolean(), "the console offers the owner no button");
        Answer seen = get("cara", "/api/v1/tasks/" + task);
        assertEquals(200, seen.status(), "a holder of task.work with content.curate there who reads the document sees it: " + seen.text());
        assertTrue(seen.body().path("mayClose").asBoolean(), seen.text());
        Answer done = post("cara", "/api/v1/tasks/" + task + "/close", "{\"state\":\"DONE\",\"note\":\"The procedure now says EUR 10m.\"}");
        assertEquals(200, done.status(), done.text());
        assertEquals("DONE", done.body().path("state").asText());
        assertEquals("The procedure now says EUR 10m.", done.body().path("note").asText());
        assertEquals(0, count("SELECT count(*) FROM tasks WHERE task_id = '" + task + "' AND position('EUR 10m' IN encode(note_enc, 'escape')) > 0"),
                "the note is sealed");
        Answer again = post("cara", "/api/v1/tasks/" + task + "/close", "{\"state\":\"DISMISSED\",\"note\":\"Twice.\"}");
        assertEquals(400, again.status(), again.text());
        assertEquals("This task is already closed.", again.body().path("detail").asText());
        assertEquals(1, count("SELECT count(*) FROM audit_log WHERE action = 'task.close' AND principal_id = 'cara' AND outcome = 'ALLOWED'"));
        assertTrue(count("SELECT count(*) FROM audit_log WHERE action = 'task.close' AND principal_id = 'owen' AND outcome = 'DENIED'") >= 1);
    }

    @Test
    void theAffectedListIsCutToTheReadersScopeAndAHiddenEditionIs404() throws Exception {
        rippled();
        Answer cara = get("cara", "/api/v1/editions/" + policy2 + "/affected");
        assertEquals(200, cara.status(), cara.text());
        assertEquals(1, cara.body().path("items").size(), cara.text());
        assertEquals(PROC, cara.body().path("items").get(0).path("callNumber").asText());
        assertFalse(cara.text().contains("total") || cara.text().contains("withheld"), "no total, no hint of the rest");
        Answer rita = get("rita", "/api/v1/editions/" + policy2 + "/affected");
        assertEquals(200, rita.status(), rita.text());
        assertEquals(0, rita.body().path("items").size(), "the publisher's reader sees no document outside their read");
        Answer hidden = get("hana", "/api/v1/editions/" + policy2 + "/affected");
        Answer missing = get("hana", "/api/v1/editions/" + UUID.randomUUID() + "/affected");
        assertEquals(404, hidden.status());
        assertEquals("There is no such Edition.", hidden.body().path("detail").asText(), hidden.text());
        assertEquals(hidden.same(), missing.same());
    }

    @Test
    void onlyRippleOverseeSeesTheRunAndWhatItWithheld() throws Exception {
        rippled();
        Answer cora = get("cora", "/api/v1/ripples/" + policy2);
        assertEquals(200, cora.status(), cora.text());
        assertEquals("DONE", cora.body().path("state").asText());
        assertEquals(1, cora.body().path("withheld").asInt(), "the walled desk's edge was withheld: " + cora.text());
        assertFalse(cora.body().path("truncated").asBoolean());
        Answer rita = get("rita", "/api/v1/ripples/" + policy2);
        Answer missing = get("rita", "/api/v1/ripples/" + UUID.randomUUID());
        assertEquals(404, rita.status(), rita.text());
        assertEquals("There is no such ripple.", rita.body().path("detail").asText());
        assertEquals(rita.same(), missing.same(), "anyone else gets the 404 of a missing run");
        assertFalse(rita.text().contains("withheld"));
    }

    @Test
    void noticesAreListedAndAMissingOneIs404() throws Exception {
        Answer list = get("owen", "/api/v1/notices");
        assertEquals(200, list.status(), list.text());
        assertTrue(list.body().path("items").isArray());
        Answer missing = post("owen", "/api/v1/notices/" + UUID.randomUUID() + "/seen", "{}");
        Answer notAnId = post("owen", "/api/v1/notices/nope/seen", "{}");
        assertEquals(404, missing.status(), missing.text());
        assertEquals("There is no such notice.", missing.body().path("detail").asText());
        assertEquals(missing.same(), notAnId.same());
    }

    @Test
    void aCuratorNamesAnOwnerAndOthersGetTheVolumes404Or403() throws Exception {
        UUID volume = node(PROC);
        Answer read = get("owen", "/api/v1/volumes/" + volume + "/owner");
        assertEquals(200, read.status(), read.text());
        assertEquals("PERSON", read.body().path("owner").asText());
        Answer refused = put("owen", "/api/v1/volumes/" + volume + "/owner", "{\"person\":\"owen\"}");
        assertEquals(403, refused.status(), refused.text());
        assertEquals("Naming a Volume's owner needs content.curate there.", refused.body().path("detail").asText());
        Answer hidden = put("hana", "/api/v1/volumes/" + volume + "/owner", "{\"person\":\"hana\"}");
        Answer missing = put("hana", "/api/v1/volumes/" + UUID.randomUUID() + "/owner", "{\"person\":\"hana\"}");
        assertEquals(404, hidden.status(), hidden.text());
        assertEquals("There is no such Volume.", hidden.body().path("detail").asText());
        assertEquals(hidden.same(), missing.same());
        Answer both = put("cara", "/api/v1/volumes/" + volume + "/owner", "{\"person\":\"owen\",\"group\":\"g\"}");
        assertEquals(400, both.status(), both.text());
        Answer set = put("cara", "/api/v1/volumes/" + volume + "/owner", "{\"person\":\"owen\"}");
        assertEquals(200, set.status(), set.text());
        assertEquals("owen", set.body().path("person").asText());
        assertTrue(count("SELECT count(*) FROM audit_log WHERE action = 'volume.owner.set' AND principal_id = 'cara' AND outcome = 'ALLOWED'") >= 1);
        assertTrue(count("SELECT count(*) FROM audit_log WHERE action = 'volume.owner.set' AND principal_id = 'owen' AND outcome = 'DENIED'") >= 1);
    }

    /** Review L2: the ripple's task.work scope is the rule of Authority.holds, node by node. */
    @Test
    void taskWorkIsTheRuleOfHolds() throws Exception {
        List<String> nodes = List.of("o=Bank", RISK, OPS, WALL, HR, POLICY, PROC, DESK);
        for (String who : List.of("owen", "wally", "cara", "hana", "cora", "rita")) {
            var reader = readers.of(who);
            for (String n : nodes) {
                CallNumber cn = CallNumber.parse(n);
                assertEquals(authority.holds(who, "task.work", cn), reader.taskWork().covers(cn), who + " at " + n);
            }
        }
        assertTrue(readers.of("cara").taskWork().covers(CallNumber.parse(PROC)), "a curator holds task.work where they curate");
    }
}
