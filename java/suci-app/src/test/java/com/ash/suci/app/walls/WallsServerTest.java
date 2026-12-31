// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.walls;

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
import com.ash.suci.records.walls.PgBreakGlass;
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * Information walls and break-glass in the server (S17 §1, §2, §9), end to end. An administrator walls the desk's Volume over HTTP; from that
 * moment the Volume answers every door, for the curator of its Wing and for the system administrator, exactly as a Volume that was never
 * made: search, graph, facts, an Edition's content and tables, the diff, the ripple, Shelves, the Librarian and the Time Machine. The insider,
 * named by a change a second person approved, sees it. Break-glass reads one node after a second person opens it, never the walled one.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext          // its pool is given back: the test server allows 100 connections
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class WallsServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-walls";
    static final String RISK = "ou=Risk,o=Bank", WALL = "ou=Wall,o=Bank";
    static final String POLICY = "cn=Policy,ou=S," + RISK, DESK = "cn=Desk,ou=S," + WALL;
    /** A Volume that is never made, beside the walled one: what the walled one must answer as. */
    static final String NOPE = "cn=Nope,ou=S," + WALL;
    static final String SENTENCE = "The VaR limit for the trading desk is EUR 12m at 99% confidence over one day.";
    static String admin, name, url, user, pw;
    static UUID desk1, desk2, policy1;
    static Path testHome;
    static UUID wall;

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_wserver_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
            for (String wing : List.of(RISK, WALL)) {
                dir.add(CallNumber.parse(wing), NodeType.WING, wing.substring(3, wing.indexOf(',')));
                dir.add(CallNumber.parse("ou=S," + wing), NodeType.STACK, "S");
            }
            dir.add(CallNumber.parse(POLICY), NodeType.VOLUME, "Policy");
            dir.add(CallNumber.parse(DESK), NodeType.VOLUME, "Desk");
            PgAccessControl ac = new PgAccessControl(seed);
            Instant past = Instant.now().minusSeconds(3600);
            for (String p : List.of("ada", "cara", "root", "ivy", "cora", "cole")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
            }
            ac.assignRole("ada", "admin", CallNumber.parse("o=Bank"), past, "setup");
            ac.assignRole("cara", "curator", CallNumber.parse(WALL), past, "setup");
            ac.assignRole("root", "system-admin", CallNumber.parse("o=Bank"), past, "setup");
            ac.assignRole("ivy", "reader", CallNumber.parse(WALL), past, "setup");
            try (Connection c = seed.getConnection()) {
                // the records roles are held at the installation (the empty path): they approve and review anywhere
                exec(c, "INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) VALUES "
                        + "('cora', 'compliance-officer', '', now() - interval '1 hour', 'setup'), ('cole', 'compliance-officer', '', now() - interval '1 hour', 'setup')");
                exec(c, "INSERT INTO key_rings (ring_id, provider, master_ref, scope_path, created_by) VALUES ('r', 'LOCAL', 'k', 'Bank', 'test')");
                exec(c, "INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-walls', 'walls-1', '\\x00', '\\x00', 'LOCAL')");
                desk1 = edition(c, DESK, 1);
                desk2 = edition(c, DESK, 2);
                policy1 = edition(c, POLICY, 1);
                // the curator asked the Librarian about the desk's Volume before the wall: a recorded answer resting on its passage
                exec(c, "INSERT INTO shelves (shelf_id, kind, home_node_id, owner, created_by) SELECT '" + READING_ROOM + "', 'READING_ROOM', node_id, 'cara', 'cara' "
                        + "FROM library_nodes WHERE call_number = '" + WALL + "'");
                answer(c, CARAS_ANSWER, "cara", desk1);
                answer(c, IVYS_ANSWER, "ivy", desk2);        // ivy only reads: the current Edition
            }
        }
        testHome = Files.createDirectories(Path.of("target", "suci-wserver-home-" + UUID.randomUUID())).toAbsolutePath();
        registry.add("suci.node.id", () -> "walls-1");
        registry.add("suci.node.address", () -> "http://localhost:19497");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        registry.add("suci.home", testHome::toString);
        registry.add("suci.lake.root", () -> testHome.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.search.embed.models-dir", () -> testHome.resolve("no-models").toString());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            } catch (Exception ignored) {
                // a throwaway database on a test server
            }
        }));
    }

    static final UUID READING_ROOM = UUID.randomUUID(), CARAS_ANSWER = UUID.randomUUID(), IVYS_ANSWER = UUID.randomUUID();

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

    /** A published Edition with one passage and one fact, straight into the catalogue (the Dock is not under test). */
    static UUID edition(Connection c, String volume, int version) throws Exception {
        UUID card;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                + "signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, ?, ?, repeat('a', 64), '\\x00', 'sk-walls', '{}', "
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
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, "
                + "chunker_version, content) SELECT card_id, card_no, 0, 'TEXT', 'en', '', ?, ?, ?, 'c1', ? FROM catalog_cards WHERE card_id = ?")) {
            ps.setString(1, "char=0," + SENTENCE.length());
            ps.setInt(2, SENTENCE.split("\\s+").length);
            ps.setString(3, sha(SENTENCE));
            ps.setString(4, SENTENCE);
            ps.setObject(5, card);
            ps.executeUpdate();
        }
        exec(c, "INSERT INTO chunk_state (card_id, version, passages) VALUES ('" + card + "', 'c1', 1)");
        int span = SENTENCE.indexOf("12m");
        exec(c, "INSERT INTO facts (card_id, tier, ordinal, kind, subject_iri, concept_iri, op, value, value_text, currency, span_ref, extractor) VALUES ('" + card
                + "', 1, 0, 'LIMIT', 'urn:desk:fx', 'urn:concept:var', '=', 12000000, 'EUR 12000000', 'EUR', 'char=" + span + "," + (span + 3) + "', 't1')");
        exec(c, "INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', 'PUBLISHED', 'test')");
        return card;
    }

    /** A recorded Librarian answer (no support found) resting on the passage of that Edition of the desk's Volume. */
    static void answer(Connection c, UUID id, String who, UUID card) throws Exception {
        exec(c, "INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, question_mac, question_key_id, "
                + "search_request, result) VALUES ('" + id + "', 'k-" + id + "', '" + who + "', '" + READING_ROOM + "', 1, now(), now(), repeat('b', 64), 'q1', '{}', "
                + "'NO_SUPPORT')");
        exec(c, "INSERT INTO librarian_answer_passages (answer_id, rank, card_id, ordinal, chunk_sha256, used) VALUES ('" + id + "', 1, '" + card + "', 0, '"
                + sha(SENTENCE) + "', TRUE)");
    }

    static String sha(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    static void exec(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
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
            // content is bytes, not JSON
        }
        return new Answer(response.getStatus(), text, body);
    }

    Answer get(String who, String template, Object... vars) throws Exception {
        return send(who, MockMvcRequestBuilders.get(template, vars));
    }

    Answer post(String who, String path, String body) throws Exception {
        return send(who, MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    Answer patch(String who, String path, String body) throws Exception {
        return send(who, MockMvcRequestBuilders.patch(path).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    long count(String sql) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** How many facts the reader gets under {@code node}; -1 for a 404. */
    int facts(String who, String node) throws Exception {
        Answer a = get(who, "/api/v1/facts?under={u}", node);
        if (a.status() == 404) {
            return -1;
        }
        assertEquals(200, a.status(), a.text());
        return a.body().path("facts").size();
    }

    /** Walls the desk's Volume once for the class, over HTTP, and names ivy inside through an approved change. */
    synchronized UUID walled() throws Exception {
        if (wall != null) {
            return wall;
        }
        Answer opened = post("ada", "/api/v1/walls", "{\"code\":\"W-DESK\",\"nodes\":[\"" + DESK + "\"],\"reason\":\"The desk is behind a wall during the deal.\"}");
        assertEquals(200, opened.status(), opened.text());
        assertEquals("OPEN", opened.body().path("state").asText());
        UUID id = UUID.fromString(opened.body().path("wallId").asText());
        Answer proposed = post("ada", "/api/v1/walls/" + id + "/insiders/first", "{\"persons\":[\"ivy\"],\"reason\":\"Ivy works the deal.\"}");
        assertEquals(200, proposed.status(), proposed.text());
        String change = proposed.body().path("changeId").asText();
        Answer self = post("ada", "/api/v1/admin/changes/" + change + "/approve", "{}");
        assertEquals(403, self.status(), "four eyes: " + self.text());
        Answer approved = post("cora", "/api/v1/admin/changes/" + change + "/approve", "{}");
        assertEquals(200, approved.status(), approved.text());
        wall = id;
        return id;
    }

    /** Two answers alike: the same status and the same sentence (the bodies differ in {@code instance}, the request's path). */
    static void alike(Answer a, Answer b, String what) {
        assertEquals(a.status(), b.status(), what + ": " + b.text());
        assertEquals(a.detail(), b.detail(), what);
    }

    /** The walled node and the missing one answer alike: both 404, the same sentence once each names what it was asked. */
    static void same(Answer hidden, Answer missing, String hiddenName, String missingName, String door) {
        assertEquals(404, hidden.status(), door + ": " + hidden.text());
        assertEquals(404, missing.status(), door + ": " + missing.text());
        assertEquals(missing.detail().replace(missingName, "<asked>"), hidden.detail().replace(hiddenName, "<asked>"), door);
    }

    @Test
    void theWalledVolumeIsAMissingOneAtEveryDoorForTheCuratorAndTheSystemAdmin() throws Exception {
        walled();
        for (String who : List.of("cara", "root")) {
            same(post(who, "/api/v1/search", "{\"query\":\"VaR limit\",\"under\":\"" + DESK + "\"}"),
                    post(who, "/api/v1/search", "{\"query\":\"VaR limit\",\"under\":\"" + NOPE + "\"}"), DESK, NOPE, who + " search");
            same(get(who, "/api/v1/graph/node?iri={i}&under={u}", "urn:desk:fx", DESK), get(who, "/api/v1/graph/node?iri={i}&under={u}", "urn:desk:fx", NOPE),
                    DESK, NOPE, who + " graph");
            same(get(who, "/api/v1/facts?under={u}", DESK), get(who, "/api/v1/facts?under={u}", NOPE), DESK, NOPE, who + " facts");
            UUID absent = UUID.randomUUID();
            same(get(who, "/api/v1/editions/{c}/content", desk1), get(who, "/api/v1/editions/{c}/content", absent), desk1.toString(), absent.toString(),
                    who + " editions");
            same(get(who, "/api/v1/editions/{c}/tables", desk1), get(who, "/api/v1/editions/{c}/tables", absent), desk1.toString(), absent.toString(),
                    who + " tables");
            same(get(who, "/api/v1/editions/diff?volume={v}&from=1&to=2", DESK), get(who, "/api/v1/editions/diff?volume={v}&from=1&to=2", NOPE), DESK, NOPE,
                    who + " diff");
            same(get(who, "/api/v1/editions/{c}/affected", desk2), get(who, "/api/v1/editions/{c}/affected", absent), desk2.toString(), absent.toString(),
                    who + " ripple");
            same(get(who, "/api/v1/shelves?under={u}", DESK), get(who, "/api/v1/shelves?under={u}", NOPE), DESK, NOPE, who + " shelves");
            same(get(who, "/api/v1/stacks/{v}/ticks", DESK), get(who, "/api/v1/stacks/{v}/ticks", NOPE), DESK, NOPE, who + " as-of");
            same(get(who, "/api/v1/holdshelf?under={u}", DESK), get(who, "/api/v1/holdshelf?under={u}", NOPE), DESK, NOPE, who + " hold shelf");
        }
        // review B1: a node administrator outside the wall may not rename (nor move) what is behind it; it is the missing node
        for (String who : List.of("ada", "root")) {
            same(patch(who, "/api/v1/stacks", "{\"node\":\"" + DESK + "\",\"name\":\"Renamed\"}"),
                    patch(who, "/api/v1/stacks", "{\"node\":\"" + NOPE + "\",\"name\":\"Renamed\"}"), DESK, NOPE, who + " stacks rename");
        }
        assertTrue(count("SELECT count(*) FROM audit_log WHERE action = 'wall.open' AND principal_id = 'ada' AND outcome = 'ALLOWED'") >= 1);
    }

    @Test
    void theInsiderSeesWhatTheWallHides() throws Exception {
        walled();
        Answer facts = get("ivy", "/api/v1/facts?under={u}", DESK);
        assertEquals(200, facts.status(), facts.text());
        Answer ticks = get("ivy", "/api/v1/stacks/{v}/ticks", DESK);
        assertEquals(200, ticks.status(), ticks.text());
        Answer shelves = get("ivy", "/api/v1/shelves?under={u}", DESK);
        assertEquals(200, shelves.status(), shelves.text());
        // the current Edition: a reader has no door to a superseded one, wall or no wall
        Answer tables = get("ivy", "/api/v1/editions/{c}/tables", desk2);
        assertEquals(200, tables.status(), "the insider reaches the Edition: " + tables.text());
        Answer hers = get("ivy", "/api/v1/reading-rooms/answers/{id}", IVYS_ANSWER);
        assertEquals(200, hers.status(), hers.text());
        assertFalse(hers.body().path("withheld").asBoolean(), hers.text());
    }

    @Test
    void theLibrarianWithholdsAnAnswerThatRestsOnTheWalledVolume() throws Exception {
        walled();
        Answer caras = get("cara", "/api/v1/reading-rooms/answers/{id}", CARAS_ANSWER);
        assertEquals(200, caras.status(), caras.text());
        assertTrue(caras.body().path("withheld").asBoolean(), "the curator asked before the wall; the wall withholds the text now: " + caras.text());
        assertEquals("This answer rests on a passage you may no longer read, so its text is withheld.", caras.body().path("message").asText());
        assertEquals(0, caras.body().path("passages").size());
    }

    @Test
    void aWallIsTheMissingWallToAnyoneWhoDoesNotManageIt() throws Exception {
        UUID id = walled();
        Answer mine = get("ada", "/api/v1/walls/{id}", id);
        assertEquals(200, mine.status(), mine.text());
        assertEquals(List.of(DESK), List.of(mine.body().path("nodes").get(0).asText()));
        for (String who : List.of("ivy", "cara")) {
            Answer hidden = get(who, "/api/v1/walls/{id}", id);
            Answer missing = get(who, "/api/v1/walls/{id}", UUID.randomUUID());
            Answer notAnId = get(who, "/api/v1/walls/{id}", "nope");
            assertEquals(404, hidden.status(), hidden.text());
            assertEquals("There is no such wall.", hidden.detail());
            alike(hidden, missing, who);
            alike(hidden, notAnId, who);
            alike(hidden, get(who, "/api/v1/walls/{id}/insiders", id), who + " insiders");
            alike(hidden, post(who, "/api/v1/walls/" + id + "/close", "{\"reason\":\"I would like it gone.\"}"), who + " close");
            alike(hidden, post(who, "/api/v1/walls/" + id + "/crossings", "{\"person\":\"cara\",\"days\":1,\"reason\":\"Let me in.\"}"), who + " crossings");
            assertEquals(0, get(who, "/api/v1/walls").body().path("items").size(), who);
        }
        Answer insiders = get("ada", "/api/v1/walls/{id}/insiders", id);
        assertEquals(200, insiders.status(), insiders.text());
        assertEquals("ivy", insiders.body().path("items").get(0).path("person").asText());
        Answer opening = post("cara", "/api/v1/walls", "{\"code\":\"W-NO\",\"nodes\":[\"" + DESK + "\"],\"reason\":\"A curator walls nothing.\"}");
        assertEquals(404, opening.status(), opening.text());
        assertEquals("There is no such node.", opening.detail());
    }

    @Test
    void aCrossingWaitsForItsApproverAndLiftsTheWallOnlyForItsPerson() throws Exception {
        UUID id = walled();
        Answer proposed = post("ada", "/api/v1/walls/" + id + "/crossings", "{\"person\":\"cara\",\"hours\":2,\"reason\":\"The curator must check the table.\"}");
        assertEquals(200, proposed.status(), proposed.text());
        String change = proposed.body().path("changeId").asText();
        assertEquals(-1, facts("cara", DESK), "nothing before approval");
        Answer reason = get("cora", "/api/v1/walls/crossings/{id}/reason", change);
        assertEquals(200, reason.status(), reason.text());
        assertEquals("The curator must check the table.", reason.body().path("reason").asText());
        Answer own = post("cara", "/api/v1/admin/changes/" + change + "/approve", "{}");
        assertEquals(404, own.status(), "never by the person crossing, who cannot see the change: " + own.text());
        Answer approved = post("cora", "/api/v1/admin/changes/" + change + "/approve", "{}");
        assertEquals(200, approved.status(), approved.text());
        assertTrue(facts("cara", DESK) > 0, "live: the curator reads");
        assertEquals(-1, facts("root", DESK), "for its person only");
        Answer mine = get("cara", "/api/v1/walls/crossings/mine");
        assertEquals(1, mine.body().path("items").size(), mine.text());
        String crossing = mine.body().path("items").get(0).path("crossingId").asText();
        Answer early = post("cole", "/api/v1/walls/crossings/" + crossing + "/review", "{\"outcome\":\"JUSTIFIED\",\"note\":\"Needed.\"}");
        assertEquals(409, early.status(), "reviewed after it ends: " + early.text());
        assertEquals(200, post("cara", "/api/v1/walls/crossings/" + crossing + "/end", "{}").status());
        assertEquals(-1, facts("cara", DESK), "ended: walled again at the next read");
        Answer byApprover = post("cora", "/api/v1/walls/crossings/" + crossing + "/review", "{\"outcome\":\"JUSTIFIED\",\"note\":\"Needed.\"}");
        assertEquals(409, byApprover.status(), byApprover.text());
        Answer reviewed = post("cole", "/api/v1/walls/crossings/" + crossing + "/review", "{\"outcome\":\"JUSTIFIED\",\"note\":\"The check was needed.\"}");
        assertEquals(200, reviewed.status(), reviewed.text());
    }

    @Test
    void breakGlassReadsOneNodeAfterASecondPersonAndNeverTheWalledOne() throws Exception {
        walled();
        assertEquals(0, facts("ada", POLICY), "an administrator sees the Stacks but reads no content");
        Answer asked = post("ada", "/api/v1/break-glass", "{\"node\":\"" + POLICY + "\",\"reason\":\"An incident needs the policy tonight.\"}");
        assertEquals(200, asked.status(), asked.text());
        String change = asked.body().path("changeId").asText();
        assertEquals(0, facts("ada", POLICY), "nothing before a second person opens it");
        assertEquals(200, post("cora", "/api/v1/admin/changes/" + change + "/approve", "{}").status());
        assertEquals(1, facts("ada", POLICY), "READ at its node");
        Answer banner = get("ada", "/api/v1/break-glass/mine");
        assertEquals(1, banner.body().path("items").size(), banner.text());
        String grant = banner.body().path("items").get(0).path("grantId").asText();

        // the request door: a walled node is the missing node (review B3)
        same(post("ada", "/api/v1/break-glass", "{\"node\":\"" + DESK + "\",\"reason\":\"An incident needs the desk tonight.\"}"),
                post("ada", "/api/v1/break-glass", "{\"node\":\"" + NOPE + "\",\"reason\":\"An incident needs the desk tonight.\"}"), DESK, NOPE,
                "break-glass request");
        // a grant at the Stack above the walled Volume opens the Stack, never the Volume behind the wall
        Answer stackAsk = post("ada", "/api/v1/break-glass", "{\"node\":\"ou=S," + WALL + "\",\"reason\":\"An incident needs the stack tonight.\"}");
        assertEquals(200, stackAsk.status(), stackAsk.text());
        Answer stackOpened = post("cole", "/api/v1/admin/changes/" + stackAsk.body().path("changeId").asText() + "/approve", "{}");
        assertEquals(200, stackOpened.status(), stackOpened.text());
        assertEquals(0, facts("ada", "ou=S," + WALL), "the Stack opens, its walled Volume's facts do not");
        same(get("ada", "/api/v1/facts?under={u}", DESK), get("ada", "/api/v1/facts?under={u}", NOPE), DESK, NOPE, "break-glass never crosses a wall");

        Answer emergency = post("ada", "/api/v1/break-glass", "{\"node\":\"" + POLICY + "\",\"reason\":\"Nobody is awake.\",\"mode\":\"EMERGENCY\"}");
        assertEquals(409, emergency.status(), emergency.text());
        assertEquals("Emergency break-glass is off.", emergency.detail());
        Answer early = post("cole", "/api/v1/break-glass/" + grant + "/review", "{\"outcome\":\"JUSTIFIED\",\"note\":\"Needed.\"}");
        assertEquals(409, early.status(), "reviewed after it ends: " + early.text());
        assertEquals(200, post("ada", "/api/v1/break-glass/" + grant + "/close", "{}").status());
        assertEquals(0, facts("ada", POLICY), "closed: nothing at the next read");
        Answer reviewed = post("cole", "/api/v1/break-glass/" + grant + "/review", "{\"outcome\":\"JUSTIFIED\",\"note\":\"The incident needed it.\"}");
        assertEquals(200, reviewed.status(), reviewed.text());
        Answer hidden = post("ivy", "/api/v1/break-glass/" + grant + "/close", "{}");
        Answer missing = post("ivy", "/api/v1/break-glass/" + UUID.randomUUID() + "/close", "{}");
        assertEquals(404, hidden.status());
        alike(hidden, missing, "a grant the caller may not touch is a missing one");
        Answer noRight = post("ivy", "/api/v1/break-glass", "{\"node\":\"" + POLICY + "\",\"reason\":\"A reader may not ask.\"}");
        assertEquals(404, noRight.status(), noRight.text());
    }
}
