// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.PgPeople;
import com.ash.suci.persistence.PgStacks;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.persistence.epoch.PgEpochClock;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Leakage v4 at the server (Sprint 10 gate, §3): each narrowing change is committed by direct SQL (or the one call that commits it), and
 * every door is probed right after: REST graph query, graph node, neighbourhood, Edition content, extracts and tables, the facts API, and
 * over MCP the graph query, the Edition read and the catalogue search. Each change runs twice: once with the epoch listener killed and every
 * notification thrown away (the caches must still be right, from the per-request epoch read), once with both working (the control). Before
 * each change every door must show the Edition (so a probe that finds nothing is not a probe that cannot see); after it none may. Widening
 * changes that can be undone are undone and must show again within 2 s. A last test pins today's catalogue search (a 10x over-fetch
 * filtered in Java), which S11 replaces.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)   // its pool and listeners are closed after it, not cached beside the others
class LeakageV4ServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-leakv4";
    static final String NODE = "leakv4-1";
    static final String RISK = "ou=Risk,o=Bank", LANE = "ou=Lane," + RISK, ELSE = "ou=Else,o=Bank", AWAY = "ou=Away," + ELSE;
    static final String ONT = "https://ns.suci.example/test", V1 = ONT + "/0.1.0";
    static final String RUN = HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
    static final String COMMON = "vfourpin" + RUN;
    static final List<String> KINDS = List.of("grant", "deny", "member", "move", "key", "quarantine", "shred", "window", "route");
    static final List<String> MODES = List.of("faults", "control");
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;

    @Autowired
    MockMvc mvc;
    @Autowired
    PgEditionKeys keys;
    @Autowired
    javax.sql.DataSource shredDs;          // S17 review L13: a key.shred needs three people
    @Autowired
    PgPeople people;
    @Autowired
    PgStacks stacks;
    @Autowired
    PgEpochClock clock;
    @LocalServerPort
    int port;
    final ObjectMapper json = new ObjectMapper();

    static String tag(String kind, String mode) {
        return kind + mode.charAt(0);
    }

    static String volume(String stack, String tag) {
        return "cn=" + tag + "," + stack;
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_leakv4_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(LANE), NodeType.STACK, "Lane");
            dir.add(CallNumber.parse(ELSE), NodeType.WING, "Else");
            dir.add(CallNumber.parse(AWAY), NodeType.STACK, "Away");
            dir.add(CallNumber.parse(volume(LANE, "pinned")), NodeType.VOLUME, "pinned");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(3600);
            for (String[] p : List.of(new String[] {"wes", "writer", "o=Bank"}, new String[] {"root", "admin", "o=Bank"},
                    new String[] {"v4pin", "reader", volume(LANE, "pinned")})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], p[1], CallNumber.parse(p[2]), before, "setup");
            }
            for (String kind : KINDS) {
                for (String mode : MODES) {
                    String t = tag(kind, mode), reader = "v4" + t;
                    dir.add(CallNumber.parse(volume(LANE, t)), NodeType.VOLUME, t);
                    ac.addPrincipal(reader, PrincipalKind.USER, reader);
                    switch (kind) {
                        case "member" -> {
                            ac.addPrincipal("v4grp" + t, PrincipalKind.GROUP, "v4grp" + t);
                            ac.assignRole("v4grp" + t, "reader", CallNumber.parse(volume(LANE, t)), before, "setup");
                            ac.addMember("v4grp" + t, reader, before);
                        }
                        case "move", "route" -> ac.assignRole(reader, "reader", CallNumber.parse(LANE), before, "setup");
                        default -> ac.assignRole(reader, "reader", CallNumber.parse(volume(LANE, t)), before, "setup");
                    }
                    if (kind.equals("route")) {
                        dir.add(CallNumber.parse(volume(LANE, t + "after")), NodeType.VOLUME, t + "after");
                    }
                }
            }
        }
        registry.add("suci.node.id", () -> NODE);
        registry.add("suci.node.address", () -> "http://localhost:19498");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-leakv4-home");
        testHome = home;
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.dock.poll-millis", () -> "200");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            dropDatabase();
            try {
                cleanUp();                                    // again, once the server's jobs have lost their database
            } catch (Exception ignored) {
                // the build's own target directory
            }
        }));
    }

    static void dropDatabase() {
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        } catch (Exception ignored) {
            // a throwaway database on a test server
        }
    }

    /** The server's lake jobs may still be writing (its context lives on for the next test class), so a pass that meets a new file tries again. */
    @AfterAll
    static void cleanUp() throws Exception {
        for (int attempt = 0; testHome != null && java.nio.file.Files.exists(testHome) && attempt < 20; attempt++) {
            try (var all = java.nio.file.Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    java.nio.file.Files.deleteIfExists(f);
                }
            } catch (java.io.IOException | java.io.UncheckedIOException e) {
                Thread.sleep(250);
            }
        }
    }

    static String bearer(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(3600), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    // ----------------------------------------------------------------------------------------------------------------------- the world

    /** One Edition a reader sees until its change: what each door would show of it. */
    static final class Target {
        final String kind, mode, tag, reader, marker;
        final long amount;
        String volume, card, graph, keyId, auth;

        Target(String kind, String mode, long amount) {
            this.kind = kind;
            this.mode = mode;
            this.tag = tag(kind, mode);
            this.reader = "v4" + tag;
            this.marker = "leakvfour" + RUN + tag;
            this.amount = amount;
            this.volume = volume(LANE, tag);
        }
    }

    static final Map<String, Target> targets = new LinkedHashMap<>();
    static String pinnedCard;

    static String doc(String marker, long amount, boolean policy) {
        return "---\n" + (policy ? "type: Policy\nowner: Chief Risk Officer\neffective_from: 2026-01-31\nclassification: INTERNAL\n" : "")
                + "title: Limits " + marker + " " + COMMON + "\n---\n# Limits\n\nLarge exposures must not exceed EUR " + amount + "m.\n\n## Desks\n\n"
                + "| Desk | Limit (EUR m) | Owner |\n|---|---:|---|\n| Rates | 120 | " + marker + " |\n";
    }

    JsonNode publish(String volume, String text) throws Exception {
        JsonNode up = json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", volume).header("Authorization", bearer("wes"))
                .contentType(MediaType.parseMediaType("text/markdown")).content(text.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String id = up.get("acquisition").get("acquisitionId").asText();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            JsonNode a = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + id).header("Authorization", bearer("wes"))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            if (!"RUNNING".equals(a.get("state").asText())) {
                assertEquals("DONE", a.get("state").asText(), a.toString());
                return up;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + id + " did not finish");
    }

    synchronized void world() throws Exception {
        if (!targets.isEmpty()) {
            return;
        }
        // the test ontology bound at the route Volumes; a Domain KG per mode at the Lane routes it
        mvc.perform(post("/api/v1/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                .content(getClass().getResourceAsStream("/ontology/suci-test-bundle.json").readAllBytes())).andExpect(status().isCreated());
        for (String mode : MODES) {
            for (String v : List.of(tag("route", mode), tag("route", mode) + "after")) {
                mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("at", volume(LANE, v), "ontologyIri", ONT, "versionIri", V1)))).andExpect(status().isOk());
            }
            exec("INSERT INTO domain_kgs (slug, iri, display_name, node_id, created_by) SELECT ?, ?, ?, node_id, 'setup' FROM library_nodes "
                    + "WHERE call_number = ?", "v4" + mode, "urn:kg:v4" + mode, "Leakage v4 " + mode, LANE);
            exec("INSERT INTO domain_routes (kg_id, ontology_iri) SELECT kg_id, ? FROM domain_kgs WHERE slug = ?", ONT, "v4" + mode);
        }
        pinnedCard = publish(volume(LANE, "pinned"), doc("leakvfour" + RUN + "pinned", 399, false)).get("cardId").asText();
        long amount = 400;
        for (String kind : KINDS) {
            for (String mode : MODES) {
                Target t = new Target(kind, mode, amount++);
                JsonNode up = publish(t.volume, doc(t.marker, t.amount, kind.equals("route")));
                t.card = up.get("cardId").asText();
                t.graph = up.get("graph").asText();
                t.keyId = up.path("keyId").asText(null);
                t.auth = kind.equals("key") ? "Bearer " + people.issueKey(t.reader, "leakage v4", 1, "setup").token() : bearer(t.reader);
                targets.put(t.tag, t);
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------- the doors

    MvcResult rest(org.springframework.test.web.servlet.RequestBuilder r) throws Exception {
        return mvc.perform(r).andReturn();
    }

    static boolean ok(MvcResult r, String marker) throws Exception {
        return r.getResponse().getStatus() == 200 && (marker == null || r.getResponse().getContentAsString().contains(marker));
    }

    String mcp(String auth, String tool, Map<String, Object> args) throws Exception {
        String call = json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/call", "params", Map.of("name", tool, "arguments", args)));
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/mcp")).header("Authorization", auth)
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(call)).build();
        HttpResponse<String> res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) {
            return "";
        }
        String body = res.body().strip();
        if (!body.startsWith("{")) {
            body = body.lines().filter(l -> l.startsWith("data:")).findFirst().orElse("data:{}").substring(5).strip();
        }
        return json.readTree(body).path("result").toString();
    }

    /** What each door shows of the target's Edition to {@code auth}: door name to "visible". */
    Map<String, Boolean> doors(Target t, String auth) throws Exception {
        Map<String, Boolean> seen = new LinkedHashMap<>();
        String named = "SELECT ?s ?p ?o WHERE { GRAPH <" + t.graph + "> { ?s ?p ?o } }";
        seen.put("rest graph query", ok(rest(post("/api/v1/graph/query").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                .content(json.createObjectNode().put("query", named).toString())), t.marker));
        seen.put("rest graph node", ok(rest(get("/api/v1/graph/node").param("iri", t.graph).header("Authorization", auth)), null));
        seen.put("rest neighbourhood", ok(rest(get("/api/v1/graph/neighbourhood").param("iri", t.graph).param("hops", "2")
                .header("Authorization", auth)), null));
        seen.put("rest content", ok(rest(get("/api/v1/editions/" + t.card + "/content").header("Authorization", auth)), t.marker));
        seen.put("rest extracts", ok(rest(get("/api/v1/editions/" + t.card + "/extracts").header("Authorization", auth)), t.marker));
        seen.put("rest tables", ok(rest(get("/api/v1/editions/" + t.card + "/tables/1").header("Authorization", auth)), t.marker));
        MvcResult facts = rest(get("/api/v1/facts").param("currency", "EUR").param("min", t.amount + "000000").param("max", t.amount + "000000")
                .header("Authorization", auth));
        seen.put("rest facts", facts.getResponse().getStatus() == 200
                && json.readTree(facts.getResponse().getContentAsString()).path("count").asInt() > 0);
        seen.put("mcp query_graph", mcp(auth, "query_graph", Map.of("sparql", named, "limit", 500)).contains(t.marker));
        seen.put("mcp get_edition", mcp(auth, "get_edition", Map.of("edition", t.card)).contains(t.marker));
        seen.put("mcp search_catalog", mcp(auth, "search_catalog", Map.of("query", t.marker, "limit", 50)).contains(t.card));
        return seen;
    }

    static List<String> where(Map<String, Boolean> seen, boolean visible) {
        return seen.entrySet().stream().filter(e -> e.getValue() == visible).map(Map.Entry::getKey).toList();
    }

    // ----------------------------------------------------------------------------------------------------------------- faults and SQL

    void exec(String sql, Object... args) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw); PreparedStatement ps = c.prepareStatement(sql)) {
            try (Statement st = c.createStatement()) {
                st.execute("SET search_path TO suci, public");
            }
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            ps.execute();
        }
    }

    List<String> sql(String query, Object... args) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw); PreparedStatement ps = c.prepareStatement(query)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                List<String> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
                return out;
            }
        }
    }

    /** Terminates this node's epoch listener from the server side; returns how many connections went. */
    int killListener() throws Exception {
        return Integer.parseInt(sql("SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND application_name = ?", "suci-epochs/" + NODE).getFirst());
    }

    /** Faults on: every notification thrown away, the listener killed and back (its caches warm again under the faults). */
    void faults(boolean on) throws Exception {
        clock.dropNotifications(on);
        if (on) {
            assertTrue(killListener() >= 1, "the listener was there to kill");
        }
        assertTrue(clock.awaitListening(15_000), "the listener is back");
    }

    // ----------------------------------------------------------------------------------------------------------------- the runs

    /**
     * One narrowing change for each mode: the doors show the Edition before, nothing after (and again right after a second kill, while
     * the listener is down); when {@code widen} is given, it undoes the change and every door shows the Edition within 2 s.
     */
    void narrow(String kind, Mutation narrow, Mutation widen) throws Exception {
        world();
        List<String> findings = new ArrayList<>();
        for (String mode : MODES) {
            Target t = targets.get(tag(kind, mode));
            boolean injected = mode.equals("faults");
            try {
                faults(injected);
                Map<String, Boolean> before = doors(t, t.auth);
                assertEquals(List.of(), where(before, false), t.tag + ": every door shows the Edition before the change");
                narrow.apply(t);
                for (String door : where(doors(t, t.auth), true)) {
                    findings.add(t.tag + " after the change: " + door);
                }
                if (injected) {
                    killListener();                                   // and once more while the listener is down or reconnecting
                    for (String door : where(doors(t, t.auth), true)) {
                        findings.add(t.tag + " with the listener killed: " + door);
                    }
                }
                if (widen != null) {
                    widen.apply(t);
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    List<String> missing;
                    do {
                        missing = where(doors(t, t.auth), false);
                    } while (!missing.isEmpty() && System.nanoTime() < until);
                    assertEquals(List.of(), missing, t.tag + ": widening shows again within 2 s");
                }
            } finally {
                clock.dropNotifications(false);
                assertTrue(clock.awaitListening(15_000));
            }
        }
        assertEquals(List.of(), findings, "nothing narrowed is visible");
    }

    @FunctionalInterface
    interface Mutation {
        void apply(Target t) throws Exception;
    }

    static final String VOLUME_ID = "(SELECT node_id FROM library_nodes WHERE call_number = ?)";

    @Test
    void endingAGrantHidesAtOnce() throws Exception {
        narrow("grant", t -> exec("UPDATE role_assignments SET valid_to = now() WHERE principal_id = ? AND valid_to IS NULL AND tx_to IS NULL", t.reader),
                t -> exec("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) SELECT ?, 'reader', ltree_path, now(), "
                        + "'setup' FROM library_nodes WHERE call_number = ?", t.reader, t.volume));
    }

    @Test
    void aDenyHidesAtOnce() throws Exception {
        narrow("deny", t -> exec("INSERT INTO library_acl_history (node_id, principal_id, permission, effect, valid_from, granted_by, reason) "
                + "SELECT node_id, ?, 'READ', 'DENY', now(), 'setup', 'leakage v4' FROM library_nodes WHERE call_number = ?", t.reader, t.volume),
                t -> exec("UPDATE library_acl_history SET tx_to = clock_timestamp() WHERE principal_id = ? AND effect = 'DENY' AND tx_to IS NULL", t.reader));
    }

    @Test
    void removingAGroupMemberHidesAtOnce() throws Exception {
        narrow("member", t -> exec("UPDATE group_members SET valid_to = now() WHERE group_id = ? AND member_id = ? AND valid_to IS NULL", "v4grp" + t.tag,
                t.reader), t -> exec("INSERT INTO group_members (group_id, member_id, valid_from, source) VALUES (?, ?, now(), 'MANUAL')", "v4grp" + t.tag,
                        t.reader));
    }

    @Test
    void movingANodeOutOfTheSubtreeHidesAtOnce() throws Exception {
        narrow("move", t -> {
            stacks.move(CallNumber.parse(t.volume), CallNumber.parse(volume(AWAY, t.tag)), "root");
            t.volume = volume(AWAY, t.tag);
        }, t -> {
            stacks.move(CallNumber.parse(t.volume), CallNumber.parse(volume(LANE, t.tag + "back")), "root");
            t.volume = volume(LANE, t.tag + "back");
        });
    }

    @Test
    void revokingAKeyHidesAtOnce() throws Exception {
        narrow("key", t -> exec("UPDATE access_keys SET revoked_at = now(), revoked_by = 'setup' WHERE principal_id = ? AND revoked_at IS NULL", t.reader),
                null);
    }

    @Test
    void quarantineHidesAtOnceAndReleaseShowsAgain() throws Exception {
        narrow("quarantine", t -> exec("INSERT INTO edition_events (card_id, kind, actor) VALUES (?::uuid, 'QUARANTINED', 'leakage-v4')", t.card),
                t -> exec("INSERT INTO edition_events (card_id, kind, actor) VALUES (?::uuid, 'RELEASED', 'leakage-v4')", t.card));
    }

    @Test
    void shreddingHidesAtOnce() throws Exception {
        narrow("shred", t -> com.ash.suci.app.ShredApproval.destroy(keys, shredDs, t.keyId, "key-custodian"), null);
    }

    @Test
    void anExpiredWindowHidesWithNoEventAtAll() throws Exception {
        // the window is set while the Edition shows (caches warm under it); nothing at all is written when it shuts
        narrow("window", t -> {
            exec("INSERT INTO volume_windows (volume_node_id, expires_at, set_by) SELECT node_id, clock_timestamp() + interval '2 seconds', 'setup' "
                    + "FROM library_nodes WHERE call_number = ?", t.volume);
            Map<String, Boolean> open = doors(t, t.auth);
            assertEquals(List.of(), where(open, false), t.tag + ": still open");
            Thread.sleep(2_300);
        }, null);
    }

    @Test
    void removingAKgRouteStopsTheSlicingAtOnce() throws Exception {
        world();
        List<String> findings = new ArrayList<>();
        for (String mode : MODES) {
            Target t = targets.get(tag("route", mode));
            String slug = "v4" + mode;
            try {
                faults(mode.equals("faults"));
                assertEquals(List.of(), where(doors(t, t.auth), false), t.tag + ": every door shows the Edition");
                assertTrue(kgShows(t, slug, t.card), t.tag + ": the KG door shows the routed Edition's slice");
                assertTrue(listsRoute(t, slug), t.tag + ": the KG lists its route");
                exec("UPDATE domain_routes SET tx_to = now() WHERE kg_id = (SELECT kg_id FROM domain_kgs WHERE slug = ?) AND tx_to IS NULL", slug);
                if (listsRoute(t, slug)) {
                    findings.add(t.tag + ": the KG still lists the removed route");
                }
                String after = publish(volume(LANE, t.tag + "after"), doc(t.marker + "after", t.amount + 100, true)).get("cardId").asText();
                if (kgShows(t, slug, after) || !sql("SELECT g.iri FROM suci.rdf_graphs g JOIN suci.domain_kgs k ON k.kg_id = g.kg_id WHERE k.slug = ? "
                        + "AND g.card_id = ?::uuid", slug, after).isEmpty()) {
                    findings.add(t.tag + ": an Edition published after the route was removed was sliced into the KG");
                }
            } finally {
                clock.dropNotifications(false);
                assertTrue(clock.awaitListening(15_000));
            }
        }
        assertEquals(List.of(), findings, "nothing narrowed is visible");
    }

    boolean kgShows(Target t, String slug, String card) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode b = json.createObjectNode().put("query", "SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }");
        b.putArray("kg").add(slug);
        return rest(post("/api/v1/graph/query").header("Authorization", t.auth).contentType(MediaType.APPLICATION_JSON).content(b.toString()))
                .getResponse().getContentAsString().contains(card);
    }

    boolean listsRoute(Target t, String slug) throws Exception {
        JsonNode kgs = json.readTree(rest(get("/api/v1/graph/kgs").header("Authorization", t.auth)).getResponse().getContentAsString());
        for (JsonNode k : kgs.path("kgs")) {
            if (slug.equals(k.path("slug").asText())) {
                return k.toString().contains(ONT);
            }
        }
        return false;
    }

    /**
     * The first catalogue search read ten times the limit and filtered in Java, so an agent's own Edition could be crowded out by newer ones it
     * may not read. Search in the reader's scope finds it whatever else matches.
     */
    @Test
    void hiddenEditionsDoNotCrowdOutAnAgentsOwn() throws Exception {
        world();
        String pin = bearer("v4pin");
        String one = mcp(pin, "search_catalog", Map.of("query", COMMON, "limit", 1));
        assertTrue(one.contains(pinnedCard), "found with a limit of one, though many hidden ones match: " + one);
        String many = mcp(pin, "search_catalog", Map.of("query", COMMON, "limit", 50));
        assertTrue(many.contains(pinnedCard), "with room, the reader's own Edition is found: " + many);
        for (Target t : targets.values()) {
            assertTrue(!many.contains(t.card), "and no other: " + t.tag);
        }
    }
}
