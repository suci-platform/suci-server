// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Authority;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.Derivation;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The Access Explorer (Sprint 11): its decision is enforcement's, over random histories; it names nothing its asker cannot see; and every
 * call is one privileged audit line.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class AccessExplorerServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-axs";
    static final String RISK = "ou=Risk,o=Bank", OPEN = "ou=Open," + RISK, SEALED = "ou=Sealed," + RISK, HR = "ou=HR,o=Bank", DOC = "cn=Policy," + OPEN;
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;

    @Autowired
    MockMvc mvc;
    @Autowired
    AccessExplorer explorer;
    @Autowired
    Authority authority;
    @Autowired
    AccessControl access;
    @Autowired
    DataSource ds;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_axs_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
            dir.add(CallNumber.parse(OPEN), NodeType.STACK, "Open");
            dir.add(CallNumber.parse(SEALED), NodeType.STACK, "Sealed");
            dir.add(CallNumber.parse(HR), NodeType.WING, "HR");
            dir.add(CallNumber.parse("ou=Pay," + HR), NodeType.STACK, "Pay");
            dir.add(CallNumber.parse(DOC), NodeType.VOLUME, "Policy");
            PgAccessControl ac = new PgAccessControl(seed);
            Instant past = Instant.now().minusSeconds(3600);
            for (String g : List.of("g-in", "g-out")) {
                ac.addPrincipal(g, PrincipalKind.GROUP, g);
            }
            for (String[] p : List.of(new String[] {"ada", "admin", RISK}, new String[] {"aud", "auditor", null}, new String[] {"cleo", "compliance-officer", RISK},
                    new String[] {"rita", "reader", RISK}, new String[] {"hana", "reader", HR}, new String[] {"gus", null, null}, new String[] {"zed", null, null},
                    new String[] {"gone", "reader", RISK})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                if (p[1] != null) {
                    ac.assignRole(p[0], p[1], p[2] == null ? null : CallNumber.parse(p[2]), past, "setup");
                }
            }
            ac.addMember("g-in", "gus", past);
            ac.addMember("g-in", "zed", past);
            ac.addMember("g-out", "g-in", past);
            ac.assignRole("g-out", "reader", CallNumber.parse(RISK), past, "setup");
            deny(ac, "zed", RISK, past);
            for (String p : List.of("ada", "rita", "gus")) {
                deny(ac, p, SEALED, past);                     // each is shut out of Sealed, and so never told of it
            }
            new PgPeople(seed).add("bot", "AGENT", "Rita's assistant", null, "rita");
            ac.assignRole("bot", "agent", CallNumber.parse("o=Bank"), past, "setup");
            try (Connection c = seed.getConnection(); Statement st = c.createStatement()) {
                st.execute("UPDATE principals SET active = FALSE, deactivated_at = now() - interval '10 minutes' WHERE principal_id = 'gone'");
            }
        }
        registry.add("suci.node.id", () -> "axs-1");
        registry.add("suci.node.address", () -> "http://localhost:19497");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-axs-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> SECRET);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            } catch (Exception ignored) {
                // a throwaway database on a test server
            }
        }));
    }

    static void deny(PgAccessControl ac, String p, String node, Instant from) {
        ac.grant(new AclEntry(null, CallNumber.parse(node), p, Permission.READ, Effect.DENY, from, null, "setup", "test"));
    }

    @AfterAll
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

    record Answer(int status, String text, JsonNode body) {
    }

    Answer ask(String who, String path, String... params) throws Exception {
        var r = get("/api/v1/access/" + path).header("Authorization",
                "Bearer " + Tokens.mint(who, List.of(), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8)));
        for (int i = 0; i < params.length; i += 2) {
            r.param(params[i], params[i + 1]);
        }
        var response = mvc.perform(r).andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        return new Answer(response.getStatus(), text, text.isBlank() ? null : json.readTree(text));
    }

    Answer why(String who, String principal, String node) throws Exception {
        return ask(who, "why", "principal", principal, "node", node, "permission", "READ");
    }

    // ---------------------------------------------------------------------------------------------------- the doors

    @Test
    void whyNamesEachLineAndTheGroupsItComesThrough() throws Exception {
        JsonNode gus = why("ada", "gus", DOC).body();
        assertEquals("ALLOWED", gus.path("decision").asText(), gus.toString());
        assertEquals(1, gus.path("chains").size());
        assertEquals("ROLE", gus.path("chains").get(0).path("via").asText());
        assertEquals("[\"g-in\",\"g-out\"]", gus.path("chains").get(0).path("groupPath").toString());
        assertEquals("content.read", gus.path("chains").get(0).path("permission").asText());
        JsonNode zed = why("ada", "zed", DOC).body();
        assertEquals("DENIED", zed.path("decision").asText());
        assertEquals("DIRECT", zed.path("deniedBy").path("via").asText());
        assertEquals(CallNumber.parse(RISK).toString(), zed.path("deniedBy").path("atNode").asText());
        assertEquals(2, zed.path("chains").size(), "the DENY and the role it overrides");
        JsonNode bot = why("ada", "bot", DOC).body();
        assertEquals("ALLOWED", bot.path("decision").asText());
        assertEquals("rita", bot.path("agent").path("sponsor").asText());
        JsonNode botHr = why("aud", "bot", HR).body();
        assertEquals("DENIED", botHr.path("decision").asText(), "the bot's role covers HR, its sponsor's does not");
        assertEquals("DENIED", botHr.path("agent").path("intersection").get(0).path("decision").asText());
        assertEquals(1, botHr.path("chains").size());
        // a leaver: nothing now; before leaving, what it had then
        JsonNode gone = why("ada", "gone", DOC).body();
        assertEquals("DENIED", gone.path("decision").asText());
        assertFalse(gone.path("principalActive").asBoolean());
        JsonNode before = ask("ada", "why", "principal", "gone", "node", DOC, "permission", "read", "validAt",
                Instant.now().minusSeconds(1800).toString(), "knownAt", Instant.now().toString()).body();
        assertEquals("ALLOWED", before.path("decision").asText());
        assertTrue(before.path("principalActive").asBoolean());
    }

    @Test
    void whoListsHoldersOpensGroupsAndPages() throws Exception {
        assertEquals(List.of("bot", "g-out", "rita"), principals(ask("ada", "who", "node", DOC, "permission", "READ")));
        assertEquals(List.of("g-in"), principals(ask("ada", "who", "node", DOC, "permission", "READ", "group", "g-out")));
        assertEquals(List.of("gus"), principals(ask("ada", "who", "node", DOC, "permission", "READ", "group", "g-in")), "zed is denied");
        List<String> paged = new ArrayList<>();
        String after = "";
        for (int i = 0; i < 30 && after != null; i++) {
            Answer a = ask("ada", "who", "node", DOC, "permission", "READ", "limit", "1", "after", after);
            paged.addAll(principals(a));
            after = a.body().path("next").isNull() ? null : a.body().path("next").asText();
        }
        assertEquals(List.of("bot", "g-out", "rita"), paged);
        assertEquals(400, ask("ada", "who", "node", DOC, "permission", "READ", "limit", "1001").status());
    }

    /** The holders this test's world made: not the first administrator, nor a role over the installation the random histories gave. */
    static List<String> principals(Answer a) {
        List<String> out = new ArrayList<>();
        a.body().path("holders").forEach(h -> out.add(h.path("principal").asText()));
        out.removeIf(h -> h.startsWith("x") || h.equals("suci-dev-admin"));
        return out;
    }

    @Test
    void whatListsSubtreesAndNeverNamesAHiddenOne() throws Exception {
        // the auditor sees Sealed; Rita, denied there, is not told her own card stops at a node she cannot see; nor is Ada
        JsonNode full = ask("aud", "what", "principal", "rita", "permission", "READ").body();
        assertEquals(CallNumber.parse(RISK).toString(), full.path("allowed").get(0).path("node").asText());
        assertEquals(CallNumber.parse(SEALED).toString(), full.path("denied").get(0).path("node").asText());
        for (Answer a : List.of(ask("rita", "what", "permission", "READ"), ask("rita", "what", "principal", "rita", "permission", "READ"),
                ask("rita", "what", "permission", "READ", "limit", "1"), ask("ada", "what", "principal", "rita", "permission", "READ", "under", RISK),
                ask("ada", "what", "principal", "gus", "permission", "READ", "under", RISK), ask("bot", "what", "permission", "READ"))) {
            assertEquals(200, a.status(), a.text());
            assertEquals(1, a.body().path("allowed").size(), a.text());
            assertFalse(a.text().contains("Sealed"), a.text());
            assertTrue(a.body().path("next").isNull(), a.text());
        }
        assertFalse(ask("bot", "what", "permission", "READ").body().path("allowed").get(0).has("people"), "an agent is not shown its sponsor's grants");
        JsonNode zed = ask("ada", "what", "principal", "zed", "permission", "READ", "under", OPEN).body();
        assertEquals(0, zed.path("allowed").size());
        assertEquals(CallNumber.parse(OPEN).toString(), zed.path("denied").get(0).path("node").asText());
        assertEquals(403, ask("ada", "what", "principal", "rita", "permission", "READ").status(), "Ada explains Risk, not the installation");
        assertEquals(403, ask("ada", "what", "principal", "nobody-at-all", "permission", "READ").status());
    }

    @Test
    void outsideTheAskersScopeANodeAnswersAsOneThatDoesNotExist() throws Exception {
        for (String hidden : List.of(HR, SEALED)) {
            String missing = hidden.replace("HR", "XX").replace("Sealed", "Absent");
            for (String[] q : List.of(new String[] {"why", "node", "principal", "hana"}, new String[] {"who", "node", "group", ""},
                    new String[] {"what", "under", "principal", "hana"})) {
                Answer a = ask("ada", q[0], q[1], hidden, q[2], q[3], "permission", "READ");
                Answer b = ask("ada", q[0], q[1], missing, q[2], q[3], "permission", "READ");
                assertEquals(404, a.status(), a.text());
                assertEquals(404, b.status(), b.text());
                assertEquals(shape(b, missing), shape(a, hidden));
            }
            Answer own = ask("rita", "what", "permission", "READ", "under", hidden), none = ask("rita", "what", "permission", "READ", "under", missing);
            assertEquals(404, own.status());
            assertEquals(shape(none, missing), shape(own, hidden));
        }
        assertEquals(403, why("rita", "gus", DOC).status(), "a reader sees the node but may not explain it");
        assertEquals(403, ask("rita", "who", "node", DOC, "permission", "READ").status());
        assertEquals(403, ask("rita", "what", "principal", "gus", "permission", "READ", "under", DOC).status());
        assertEquals(403, why("ada", "rita", "o=Bank").status(), "above her Wing");
        assertEquals(404, why("ada", "no-such-person", DOC).status());
        for (String asker : List.of("aud", "cleo")) {
            assertEquals(200, why(asker, "gus", DOC).status(), asker);
        }
    }

    /** An error with the node's name and whatever differs per request (times, ids) taken out. */
    static String shape(Answer a, String node) {
        return a.text().replace(CallNumber.parse(node).toString(), "NODE").replaceAll("[0-9a-f]{8}-[0-9a-f-]{27}|[0-9a-f]{16,}", "ID")
                .replaceAll("\\d{4}-\\d\\d-\\d\\dT[0-9:.]+Z", "TIME");
    }

    @Test
    void anEditionSaysWhetherReadersAreShownIt() throws Exception {
        assertEquals(404, ask("ada", "why", "principal", "rita", "edition", UUID.randomUUID().toString(), "permission", "READ").status());
        assertEquals(404, ask("ada", "why", "principal", "rita", "edition", "not-an-id", "permission", "READ").status());
        UUID v1 = card(DOC, 1), v2 = card(DOC, 2), hidden = card("cn=Secret,ou=Pay," + HR, 1);
        assertEquals("UNPUBLISHED", state(v1));
        event(v1, "PUBLISHED");
        assertEquals("READABLE", state(v1));
        event(v2, "PUBLISHED");
        assertEquals("SUPERSEDED", state(v1));
        event(v2, "QUARANTINED");
        assertEquals("QUARANTINED", state(v2));
        assertEquals("READABLE", state(v1));
        sql("INSERT INTO volume_windows (volume_node_id, expires_at, set_by) SELECT node_id, now() - interval '1 minute', 'setup' FROM library_nodes "
                + "WHERE call_number = '" + CallNumber.parse(DOC) + "'");
        assertEquals("WINDOW", state(v1));
        event(v2, "SHREDDED");
        assertEquals("SHREDDED", state(v2));
        UUID v3 = card(DOC, 3);
        sql("INSERT INTO hold_shelf (card_id, reason, report_sha256) VALUES ('" + v3 + "', 'SHACL', repeat('0', 64))");
        assertEquals("HELD", state(v3));
        // a reader who sees the document, and an administrator who cannot see HR, learn nothing of an Edition: 404, not 403
        String none = shape(ask("ada", "why", "principal", "rita", "edition", UUID.randomUUID().toString(), "permission", "READ"), DOC);
        assertEquals(none, shape(ask("ada", "why", "principal", "rita", "edition", hidden.toString(), "permission", "READ"), DOC));
        assertEquals(none, shape(ask("rita", "why", "principal", "rita", "edition", v3.toString(), "permission", "READ"), DOC));
    }

    String state(UUID card) throws Exception {
        Answer a = ask("ada", "why", "principal", "rita", "edition", card.toString(), "permission", "READ");
        assertEquals(200, a.status(), a.text());
        assertEquals("ALLOWED", a.body().path("decision").asText());
        return a.body().path("edition").path("state").asText();
    }

    void event(UUID card, String kind) throws Exception {
        sql("INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', '" + kind + "', 'setup')");
    }

    /** A card with only what the state of an Edition is read from. */
    UUID card(String volume, int version) throws Exception {
        CallNumber v = CallNumber.parse(volume);
        if (version == 1 && !volume.equals(DOC)) {
            new PgDirectory(ds).add(v, NodeType.VOLUME, volume);
        }
        sql("INSERT INTO signing_keys (key_id, node_id, provider, ml_dsa_public, ed25519_public) VALUES ('axs', 'axs-1', 'LOCAL', '\\x00', '\\x00') ON CONFLICT DO NOTHING");
        UUID id = UUID.randomUUID();
        sql("INSERT INTO catalog_cards (card_id, volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, protection, "
                + "lake_format, lake_snapshot_ref, edition_graph_uri) SELECT '" + id + "', node_id, " + version + ", call_number || '@" + version
                + "', repeat('a', 64), '\\x00', 'axs', '{}', 'NONE', 'delta', 'x', 'urn:x:" + id + "' FROM library_nodes WHERE call_number = '" + v + "'");
        return id;
    }

    void sql(String text) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(text);
        }
    }

    @Test
    void everyCallIsOnePrivilegedAuditLine() throws Exception {
        long from = lastAudit();
        why("cleo", "gus", DOC);
        ask("cleo", "who", "node", DOC, "permission", "READ");
        ask("cleo", "what", "permission", "READ");
        why("cleo", "gus", HR);
        ask("cleo", "why", "principal", "gus", "node", "ou=\u0000," + RISK, "permission", "READ");
        ask("cleo", "who");
        List<String> lines = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT action || ' ' || outcome || ' ' || privileged FROM audit_log "
                + "WHERE audit_id > ? AND principal_id = 'cleo' ORDER BY audit_id")) {
            ps.setLong(1, from);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    lines.add(rs.getString(1));
                }
            }
        }
        assertEquals(List.of("access.why ALLOWED true", "access.who ALLOWED true", "access.what ALLOWED true", "access.why DENIED true",
                "access.why FAILED true", "access.who FAILED true"), lines);
    }

    long lastAudit() throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COALESCE(max(audit_id), 0) FROM audit_log")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // ---------------------------------------------------------------------------------------- the decision is enforcement's

    /** One row of the history as the model holds it: who, what (a role, "ALLOW:READ", or a group), where, and both intervals. */
    record Fact(char kind, String who, String what, CallNumber at, Instant from, Instant to, Instant known, Instant until) {
        boolean holds(AsOf t) {
            return !from.isAfter(t.validAt()) && (to == null || to.isAfter(t.validAt())) && !known.isAfter(t.knownAt())
                    && (until == null || until.isAfter(t.knownAt()));
        }
    }

    static final Map<String, Set<Permission>> ROLES = Map.of("reader", Set.of(Permission.READ), "writer", Set.of(Permission.READ, Permission.WRITE),
            "curator", Set.of(Permission.READ, Permission.WRITE, Permission.CURATE), "agent", Set.of(Permission.READ), "admin", Set.of());

    /** The principal's own rights by the rule in {@link AccessControl}, worked out from the facts alone. */
    static boolean model(List<Fact> facts, String p, Permission perm, CallNumber node, AsOf t) {
        Set<String> ids = new HashSet<>(Set.of(p));
        while (facts.stream().filter(f -> f.kind == 'M' && f.holds(t) && ids.contains(f.who)).map(Fact::what).toList().stream().anyMatch(ids::add)) {
            // until no group is new; fewer groups than the depth limit
        }
        boolean allowed = false, denied = false;
        for (Fact f : facts) {
            if (f.kind == 'M' || !ids.contains(f.who) || !f.holds(t) || (f.at != null && !f.at.contains(node))) {
                continue;
            }
            if (f.kind == 'R') {
                allowed |= ROLES.get(f.what).contains(perm);
            } else if (f.what.startsWith("ALLOW:")) {
                allowed |= Permission.valueOf(f.what.substring(6)).includes(perm);
            } else {
                denied |= perm.includes(Permission.valueOf(f.what.substring(5)));
            }
        }
        return allowed && !denied;
    }

    @Test
    void theDecisionIsEnforcementsOverRandomHistories() throws Exception {
        long seed = Long.getLong("suci.replay.seed", System.nanoTime());
        Random r = new Random(seed);
        PgDirectory dir = new PgDirectory(ds);
        List<CallNumber> nodes = new ArrayList<>();
        for (String l : List.of("o=X", "o=Y")) {
            nodes.add(add(dir, l, NodeType.LIBRARY));
            for (String w : List.of("ou=A,", "ou=B,")) {
                nodes.add(add(dir, w + l, NodeType.WING));
                nodes.add(add(dir, "ou=S," + w + l, NodeType.STACK));
                nodes.add(add(dir, "cn=V,ou=S," + w + l, NodeType.VOLUME));
            }
        }
        List<String> users = List.of("x0", "x1", "x2", "x3", "x4", "x5"), groups = List.of("xg0", "xg1", "xg2", "xg3", "xg4"),
                agents = List.of("xa0", "xa1", "xa2", "xa3");
        Map<String, String> sponsor = new HashMap<>(Map.of("xa0", "x0", "xa1", "x1", "xa2", "x5"));      // x5 has left; xa3 has nobody
        Set<String> inactive = Set.of("x4", "x5");
        for (String u : users) {
            sql("INSERT INTO principals (principal_id, kind, display_name) VALUES ('" + u + "', 'USER', 'x')");
        }
        for (String g : groups) {
            sql("INSERT INTO principals (principal_id, kind, display_name) VALUES ('" + g + "', 'GROUP', 'x')");
        }
        for (String a : agents) {
            sql("INSERT INTO principals (principal_id, kind, display_name, sponsor) VALUES ('" + a + "', 'AGENT', 'x', "
                    + (sponsor.containsKey(a) ? "'" + sponsor.get(a) + "'" : "NULL") + ")");
        }
        sql("UPDATE principals SET active = FALSE WHERE principal_id IN ('x4', 'x5', 'xg4')");             // enforcement still follows a group marked inactive
        List<String> all = new ArrayList<>(users);
        all.addAll(groups);
        all.addAll(agents);

        Instant now = Instant.now();
        int asked = 0, yes = 0, wrong = 0, past = 0, live = 0;
        List<String> failures = new ArrayList<>();
        for (int world = 0; world < 5; world++) {
            sql("DELETE FROM group_members WHERE group_id LIKE 'xg%'; DELETE FROM role_assignments WHERE principal_id LIKE 'x%'; "
                    + "DELETE FROM library_acl_history WHERE principal_id LIKE 'x%'");
            List<Fact> facts = new ArrayList<>();
            // a cycle that holds throughout (the door refuses one; a provider's sync might not), and random memberships, some of them nested
            for (String[] m : List.of(new String[] {"xg0", "xg1"}, new String[] {"xg1", "xg2"}, new String[] {"xg2", "xg0"})) {
                facts.add(new Fact('M', m[0], m[1], null, now.minus(Duration.ofDays(400)), null, now.minus(Duration.ofDays(400)), null));
            }
            for (int i = 0; i < 90; i++) {
                Instant[] t = times(r, now);
                String who = all.get(r.nextInt(all.size()));
                CallNumber at = nodes.get(r.nextInt(nodes.size()));
                int kind = r.nextInt(10);
                if (kind < 3) {
                    String g = groups.get(r.nextInt(groups.size()));
                    if (!g.equals(who)) {
                        facts.add(new Fact('M', who, g, null, t[0], t[1], t[2], t[3]));
                    }
                } else if (kind < 7) {
                    facts.add(new Fact('R', who, List.copyOf(new TreeSet<>(ROLES.keySet())).get(r.nextInt(ROLES.size())), r.nextInt(12) == 0 ? null : at,
                            t[0], t[1], t[2], t[3]));
                } else {
                    facts.add(new Fact('A', who, (r.nextInt(4) == 0 ? "DENY:" : "ALLOW:") + Permission.values()[r.nextInt(4)], at, t[0], t[1], t[2], t[3]));
                }
            }
            store(facts);
            for (int i = 0; i < 2400; i++) {
                String p = all.get(r.nextInt(all.size()));
                CallNumber node = nodes.get(r.nextInt(nodes.size()));
                Permission perm = Permission.values()[r.nextInt(8) == 0 ? 3 : r.nextInt(3)];
                boolean current = i % 4 == 0;
                AsOf asOf = current ? AsOf.now() : new AsOf(day(r, now, 300, 60), day(r, now, 300, 0));
                boolean active = !inactive.contains(p);
                boolean enforced = active && authority.scope(p, perm, asOf).covers(node);
                boolean expected = active && model(facts, p, perm, node, asOf);
                if (agents.contains(p)) {
                    String s = sponsor.get(p);
                    expected &= s != null && !inactive.contains(s) && model(facts, s, perm, node, asOf);
                }
                AccessExplorer.Explained e = explorer.explain(explorer.principal(p, asOf).orElseThrow(), perm, asOf);
                boolean explained = e.scope().covers(node);
                boolean same = explained == enforced && explained == expected && e.own().scope().equals(access.scope(p, perm, asOf)) && proven(facts, e, p, node, asOf);
                if (current && perm != Permission.ADMIN && !groups.contains(p)) {
                    same &= explained == doorOpens(p, perm, node);           // the check by permission name: other SQL, through the epoch caches
                    live++;
                }
                asked++;
                yes += explained ? 1 : 0;
                past += current ? 0 : 1;
                if (!same) {
                    wrong++;
                    if (failures.size() < 10) {
                        failures.add(p + " " + perm + " " + node + " " + asOf + ": explained " + explained + ", enforced " + enforced + ", expected " + expected);
                    }
                }
            }
            // who, against why asked of everyone: the holders named by a line, and those only through a group, found by opening groups
            for (CallNumber node : nodes) {
                Set<String> holders = new TreeSet<>(), opened = new HashSet<>();
                AsOf asOf = AsOf.now();
                collect(node, asOf, null, holders, opened);
                Set<String> each = new TreeSet<>();
                for (String p : Stream.concat(all.stream(), Stream.of("suci-dev-admin")).toList()) {
                    if (explorer.explain(explorer.principal(p, asOf).orElseThrow(), Permission.READ, asOf).scope().covers(node)) {
                        each.add(p);
                    }
                }
                if (!holders.equals(each)) {
                    wrong++;
                    failures.add("who " + node + ": " + holders + ", asked one by one " + each);
                }
            }
        }
        System.out.printf("access explorer: seed %d, %d cases (%d as of the past or a later date, %d also through the live check), %d allowed, %d wrong%n",
                seed, asked, past, live, yes, wrong);
        assertEquals(0, wrong, "seed " + seed + ":\n" + String.join("\n", failures));
        assertTrue(asked >= 10_000, "" + asked);
        assertTrue(yes > asked / 20 && yes < asked - asked / 20, "a mix of yes and no: " + yes + " of " + asked);
    }

    private void collect(CallNumber node, AsOf asOf, String group, Set<String> holders, Set<String> opened) {
        String after = null;
        do {
            AccessExplorer.Page page = explorer.holders(node, Permission.READ, asOf, group, after, 2, 3);
            for (AccessExplorer.Explained e : page.holders()) {
                holders.add(e.who().id());
                if (e.who().group() && opened.add(e.who().id())) {
                    collect(node, asOf, e.who().id(), holders, opened);
                }
            }
            after = page.next();
        } while (after != null);
    }

    /** What a door that asks for a permission by name says now; someone with no session is refused. */
    private boolean doorOpens(String p, Permission perm, CallNumber node) {
        try {
            return authority.holds(p, "content." + perm.name().toLowerCase(java.util.Locale.ROOT), node);
        } catch (SuciException e) {
            return false;
        }
    }

    /** The principal's own decision follows from the lines given, and each line's groups are memberships that held then. */
    private static boolean proven(List<Fact> facts, AccessExplorer.Explained e, String p, CallNumber node, AsOf asOf) {
        boolean allow = !AccessExplorer.Explained.at(e.own(), node, Effect.ALLOW).isEmpty(), deny = !AccessExplorer.Explained.at(e.own(), node, Effect.DENY).isEmpty();
        if ((allow && !deny) != e.own().scope().covers(node)) {
            return false;
        }
        for (Derivation.Line l : e.own().lines()) {
            String at = p;
            for (String g : l.groupPath()) {
                String member = at;
                if (facts.stream().noneMatch(f -> f.kind == 'M' && f.who.equals(member) && f.what.equals(g) && f.holds(asOf))) {
                    return false;
                }
                at = g;
            }
            if (!at.equals(l.holder())) {
                return false;
            }
        }
        return true;
    }

    private CallNumber add(PgDirectory dir, String cn, NodeType type) {
        CallNumber n = CallNumber.parse(cn);
        dir.add(n, type, cn);
        return n;
    }

    private static Instant day(Random r, Instant now, int back, int ahead) {
        return now.minus(Duration.ofHours(24L * back)).plus(Duration.ofHours(r.nextInt(24 * (back + ahead)))).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    }

    /** valid from, valid to, known from, known until: open, expired, not yet begun, and corrected since. */
    private static Instant[] times(Random r, Instant now) {
        Instant from = day(r, now, 300, r.nextInt(3) == 0 ? 60 : 0), known = day(r, now, 300, 0);
        return new Instant[] {from, r.nextInt(3) == 0 ? from.plus(Duration.ofDays(1 + r.nextInt(120))) : null, known,
                r.nextInt(4) == 0 ? known.plus(Duration.ofHours(1 + r.nextInt((int) Math.max(1, Duration.between(known, now).toHours())))) : null};
    }

    private void store(List<Fact> facts) throws Exception {
        try (Connection c = ds.getConnection()) {
            for (Fact f : facts) {
                String sql = switch (f.kind) {
                    case 'M' -> "INSERT INTO group_members (member_id, group_id, valid_from, valid_to, tx_from, tx_to) VALUES (?, ?, ?, ?, ?, ?)";
                    case 'R' -> "INSERT INTO role_assignments (principal_id, role_id, valid_from, valid_to, tx_from, tx_to, scope_path, granted_by) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?::ltree, 'setup')";
                    default -> "INSERT INTO library_acl_history (principal_id, effect, valid_from, valid_to, tx_from, tx_to, node_id, permission, granted_by) "
                            + "SELECT ?, ?, ?, ?, ?, ?, node_id, '" + f.what.substring(f.what.indexOf(':') + 1) + "', 'setup' FROM library_nodes WHERE ltree_path = ?::ltree";
                };
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, f.who);
                    ps.setString(2, f.kind == 'A' ? f.what.substring(0, f.what.indexOf(':')) : f.what);
                    Instant[] t = {f.from, f.to, f.known, f.until};
                    for (int i = 0; i < 4; i++) {
                        ps.setObject(3 + i, t[i] == null ? null : t[i].atOffset(ZoneOffset.UTC), java.sql.Types.TIMESTAMP_WITH_TIMEZONE);
                    }
                    if (f.kind != 'M') {
                        ps.setString(7, f.at == null ? "" : f.at.ltree());
                    }
                    ps.executeUpdate();
                }
            }
        }
    }
}
