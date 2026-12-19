// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.app.dock.Gate;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.pg.query.ScopeSql;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgEditionKeys;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

/**
 * Domain KGs end to end (Sprint 9, §1): defining a KG and changing its routes as maker-checker changes, the Dock's route step writing an
 * Edition's slices (deterministic, a subset of the Edition graph, never about anything but the Edition), readers seeing the slice of the
 * Edition they see now and as of earlier, and shredding dropping every graph of the card and every term only it used.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class DomainKgServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-dkg";
    static final String ONT = "https://ns.suci.example/test", V1 = ONT + "/0.1.0";
    static final String RISK = "ou=Risk,o=Bank", ROUTED = "ou=Routed," + RISK, ELSEWHERE = "ou=Elsewhere,o=Bank", OTHER = "ou=Other," + ELSEWHERE;
    static String admin, name, url, user, pw;
    static java.nio.file.Path testHome;

    @Autowired
    MockMvc mvc;
    @Autowired
    DomainCreateHandler create;
    @Autowired
    DomainRouteHandler route;
    @Autowired
    DomainRouter router;
    @Autowired
    Gate gate;
    @Autowired
    EditionService editions;
    @Autowired
    PgDock dock;
    @Autowired
    PgEditionKeys editionKeys;
    @Autowired
    DataSource ds;
    final ObjectMapper json = new ObjectMapper();

    static String volume(String stack, String v) {
        return "cn=" + v + "," + stack;
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_dkg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
            dir.add(CallNumber.parse(ROUTED), NodeType.STACK, "Routed");
            dir.add(CallNumber.parse(ELSEWHERE), NodeType.WING, "Elsewhere");
            dir.add(CallNumber.parse(OTHER), NodeType.STACK, "Other");
            for (String v : List.of("Credit Policy", "Foreign Owner", "Shred Policy", "Twice")) {
                dir.add(CallNumber.parse(volume(ROUTED, v)), NodeType.VOLUME, v);
            }
            dir.add(CallNumber.parse(volume(OTHER, "Other Policy")), NodeType.VOLUME, "Other Policy");
            PgAccessControl ac = new PgAccessControl(seed);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"root", "admin", "o=Bank"}, new String[] {"ana", "admin", "o=Bank"},
                    new String[] {"wes", "writer", "o=Bank"}, new String[] {"priya", "reader", "o=Bank"})) {
                ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                ac.assignRole(p[0], p[1], CallNumber.parse(p[2]), before, "setup");
            }
        }
        registry.add("suci.node.id", () -> "dkg-1");
        registry.add("suci.node.address", () -> "http://localhost:19496");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        java.nio.file.Path home = java.nio.file.Files.createTempDirectory("suci-dkg-home");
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

    static String bearer(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(60), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------------------------------------------------------------ fixtures

    static boolean ready;

    /** The test ontology bound at both stacks; KG risk at Risk and KG elsewhere at Elsewhere route it, KG idle at the Bank routes nothing. */
    synchronized void world() throws Exception {
        if (ready) {
            return;
        }
        byte[] bundle = getClass().getResourceAsStream("/ontology/suci-test-bundle.json").readAllBytes();
        mvc.perform(post("/api/v1/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON).content(bundle))
                .andExpect(status().isCreated());
        for (String at : List.of(ROUTED, OTHER)) {
            mvc.perform(put("/api/v1/stacks/ontologies").header("Authorization", bearer("root")).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("at", at, "ontologyIri", ONT, "versionIri", V1)))).andExpect(status().isOk());
        }
        approve(create, Map.of("slug", "risk", "displayName", "Risk KG", "node", RISK, "routes", List.of(ONT)));
        approve(create, Map.of("slug", "elsewhere", "displayName", "Elsewhere KG", "node", ELSEWHERE, "routes", List.of(ONT)));
        approve(create, Map.of("slug", "idle", "displayName", "Idle KG", "node", "o=Bank", "routes", List.of()));
        ready = true;
    }

    /** Proposes a change as root and applies it as the engine does: the change row held FOR UPDATE, the basis checked, in one transaction. */
    String approve(ChangeHandler h, Map<String, ?> payload) throws Exception {
        String p = json.writeValueAsString(payload);
        String id;
        String basis;
        try (Connection c = ds.getConnection()) {
            basis = h.basis(c, p);
            ChangeHandler.Description d = h.describe(c, p);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO admin_changes (kind, payload, proposed_by, reason, scope_path, summary, diff, "
                    + "basis_sha256) VALUES (?, ?::jsonb, 'root', 'test', ?::ltree, ?, ?::jsonb, ?) RETURNING change_id::text")) {
                ps.setString(1, h.kind());
                ps.setString(2, p);
                ps.setString(3, h.scope(p).ltree());
                ps.setString(4, d.summary());
                ps.setString(5, d.diffJson());
                ps.setString(6, basis);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    id = rs.getString(1);
                }
            }
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM admin_changes WHERE change_id = ?::uuid FOR UPDATE")) {
                    ps.setString(1, id);
                    ps.executeQuery().close();
                }
                // as PgAdminChanges does just before apply: the change being applied, transaction-local
                try (PreparedStatement ps = c.prepareStatement("SELECT set_config('suci.change_id', ?, true), set_config('suci.change_proposer', 'root', true)")) {
                    ps.setString(1, id);
                    ps.executeQuery().close();
                }
                assertEquals(basis, h.basis(c, p), "nothing moved since the proposal");
                h.apply(c, p, "ana");
                try (PreparedStatement ps = c.prepareStatement("UPDATE admin_changes SET state = 'APPLIED', decided_by = 'ana', decided_at = now(), "
                        + "applied_at = now() WHERE change_id = ?::uuid")) {
                    ps.setString(1, id);
                    ps.executeUpdate();
                }
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            }
        }
        return id;
    }

    static String policy(String title, String owner, String body) {
        return "---\ntype: Policy\ntitle: " + title + "\nowner: " + owner + "\neffective_from: 2026-01-31\nclassification: INTERNAL\n---\n# " + title
                + "\n\n" + body + "\n";
    }

    JsonNode upload(String volume, String text) throws Exception {
        JsonNode up = json.readTree(mvc.perform(post("/api/v1/acquisitions").param("volume", volume).header("Authorization", bearer("wes"))
                .contentType(MediaType.parseMediaType("text/markdown")).content(text.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String acquisition = up.get("acquisition").get("acquisitionId").asText();
        for (int i = 0; i < 300; i++) {
            ObjectNode a = (ObjectNode) json.readTree(mvc.perform(get("/api/v1/acquisitions/" + acquisition).header("Authorization", bearer("wes")))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            if (!"RUNNING".equals(a.get("state").asText())) {
                a.set("upload", up);
                return a;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + acquisition + " did not finish");
    }

    static JsonNode routeDetail(JsonNode acquisition) {
        for (JsonNode s : acquisition.get("steps")) {
            if (s.get("step").asText().equals("route")) {
                assertEquals("DONE", s.get("state").asText(), acquisition.toString());
                return s.get("detail");
            }
        }
        throw new AssertionError("no route step");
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

    /** The graphs a reader of the whole Bank may read at {@code at}, as the PostgreSQL provider decides it. */
    List<String> readable(Instant at) throws Exception {
        GraphScope scope = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), at, at), at, "priya", null);
        List<String> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT iri FROM rdf_graphs WHERE graph_id IN (" + ScopeSql.cte(scope, false) + ") ORDER BY 1")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    // --------------------------------------------------------------------------------------------------------------------------- tests

    @Test
    void definingAKgAndChangingItsRoutesAreChangesWithABasis() throws Exception {
        world();
        String ledger = json.writeValueAsString(Map.of("slug", "ledger", "displayName", "Ledger KG", "node", RISK, "routes", List.of(ONT)));
        assertEquals(CallNumber.parse(RISK), create.scope(ledger), "the approver needs change.approve at the KG's node");
        assertTrue(create.subject(ledger).isEmpty());
        assertEquals("graph.manage", DomainCreateHandler.PERMISSION);
        String basisBefore;
        try (Connection c = ds.getConnection()) {
            ChangeHandler.Description d = create.describe(c, ledger);
            assertEquals("Define the Domain KG urn:kg:ledger (Ledger KG) at " + RISK + ", routing 1 ontology.", d.summary());
            assertEquals(ONT, json.readTree(d.diffJson()).get("after").get("routes").get(0).asText());
            assertTrue(json.readTree(d.diffJson()).get("before").isNull());
            basisBefore = create.basis(c, ledger);
        }
        String changeId = approve(create, Map.of("slug", "ledger", "displayName", "Ledger KG", "node", RISK, "routes", List.of(ONT)));
        assertEquals(List.of("root " + changeId + " " + RISK), sql("SELECT k.created_by || ' ' || k.change_id || ' ' || n.call_number "
                + "FROM suci.domain_kgs k JOIN suci.library_nodes n ON n.node_id = k.node_id WHERE k.slug = 'ledger'"),
                "the proposer made it, at the node proposed; the change is on the row");
        assertEquals(List.of(ONT + " " + changeId), sql("SELECT r.ontology_iri || ' ' || r.change_id FROM suci.domain_routes r JOIN suci.domain_kgs k "
                + "USING (kg_id) WHERE k.slug = 'ledger' AND r.tx_to IS NULL"));
        try (Connection c = ds.getConnection()) {
            assertNotEquals(basisBefore, create.basis(c, ledger), "a slug given since the proposal makes the proposal stale");
            assertEquals("The Domain KG slug ledger has been given already.", assertThrows(IllegalStateException.class,
                    () -> create.describe(c, ledger)).getMessage());
        }

        // refused payloads, each with one sentence
        for (Map<String, ?> bad : List.<Map<String, ?>>of(Map.of("slug", "Ledger!", "displayName", "x", "node", RISK),
                Map.of("slug", "mentions", "displayName", "x", "node", RISK), Map.of("slug", "ok", "displayName", " ", "node", RISK),
                Map.of("slug", "ok", "displayName", "x", "node", "not a call number"), Map.of("slug", "ok", "displayName", "x", "node", RISK, "extra", 1),
                Map.of("slug", "ok", "displayName", "x", "node", RISK, "routes", "nope"))) {
            assertThrows(IllegalArgumentException.class, () -> create.scope(json.writeValueAsString(bad)), bad.toString());
        }
        try (Connection c = ds.getConnection()) {
            assertEquals("There is no published ontology https://ns.example/none.", assertThrows(IllegalArgumentException.class,
                    () -> create.describe(c, json.writeValueAsString(Map.of("slug", "ok", "displayName", "x", "node", RISK, "routes",
                            List.of("https://ns.example/none"))))).getMessage());
            assertEquals("There is no node ou=Nowhere,o=Bank.", assertThrows(IllegalArgumentException.class,
                    () -> create.describe(c, json.writeValueAsString(Map.of("slug", "ok", "displayName", "x", "node", "ou=Nowhere,o=Bank")))).getMessage());
        }

        // routes: closed, never deleted; a route change names the KG's own node
        String none = json.writeValueAsString(Map.of("slug", "ledger", "node", RISK, "routes", List.of()));
        try (Connection c = ds.getConnection()) {
            ChangeHandler.Description d = route.describe(c, none);
            assertEquals("Change the routes of the Domain KG urn:kg:ledger: add 0, remove 1.", d.summary());
            assertEquals(ONT, json.readTree(d.diffJson()).get("before").get("routes").get(0).asText());
            assertEquals("There is no Domain KG ledger at o=Bank.", assertThrows(IllegalArgumentException.class,
                    () -> route.describe(c, json.writeValueAsString(Map.of("slug", "ledger", "node", "o=Bank", "routes", List.of())))).getMessage());
            assertEquals("There is no Domain KG nope at " + RISK + ".", assertThrows(IllegalArgumentException.class,
                    () -> route.describe(c, json.writeValueAsString(Map.of("slug", "nope", "node", RISK, "routes", List.of())))).getMessage());
            assertEquals("The Domain KG urn:kg:ledger routes exactly these ontologies already.", assertThrows(IllegalArgumentException.class,
                    () -> route.describe(c, json.writeValueAsString(Map.of("slug", "ledger", "node", RISK, "routes", List.of(ONT))))).getMessage());
        }
        String routeBasis;
        try (Connection c = ds.getConnection()) {
            routeBasis = route.basis(c, none);
        }
        approve(route, Map.of("slug", "ledger", "node", RISK, "routes", List.of()));
        try (Connection c = ds.getConnection()) {
            assertNotEquals(routeBasis, route.basis(c, none), "the routes changed, so the same change proposed earlier is stale");
        }
        assertEquals(List.of("closed"), sql("SELECT CASE WHEN r.tx_to IS NULL THEN 'open' ELSE 'closed' END FROM suci.domain_routes r "
                + "JOIN suci.domain_kgs k USING (kg_id) WHERE k.slug = 'ledger'"));
        approve(route, Map.of("slug", "ledger", "node", RISK, "routes", List.of(ONT)));
        assertEquals(List.of("closed", "open"), sql("SELECT CASE WHEN r.tx_to IS NULL THEN 'open' ELSE 'closed' END FROM suci.domain_routes r "
                + "JOIN suci.domain_kgs k USING (kg_id) WHERE k.slug = 'ledger' ORDER BY r.tx_from"), "routed again: a new row, the old one kept");
        assertEquals("graph.domain.route", route.kind());
    }

    @Test
    void anEditionIsSlicedIntoEachKgAboveItThatRoutesItsOntologyDeterministically() throws Exception {
        world();
        String v = volume(ROUTED, "Credit Policy");
        JsonNode first = upload(v, policy("Credit Policy", "Chief Risk Officer", "Limits are set by the committee."));
        assertEquals("DONE", first.get("state").asText(), first.toString());
        String card = first.get("upload").get("cardId").asText();
        String editionGraph = first.get("upload").get("graph").asText();
        JsonNode detail = routeDetail(first);
        assertEquals(1, detail.get("slices").size(), "risk is above the Volume; elsewhere is not; idle routes nothing: " + detail);
        JsonNode slice = detail.get("slices").get(0);
        String sliceIri = "urn:kg:risk/" + card;
        assertEquals("urn:kg:risk", slice.get("kg").asText());
        assertEquals(sliceIri, slice.get("graph").asText());
        assertEquals(ONT, slice.get("ontologies").get(0).asText());
        assertTrue(slice.get("sliceSha256").asText().matches("[0-9a-f]{64}"));

        // derived in the database: tier, card, KG and place are the Edition's, whatever the writer passed
        assertEquals(List.of("DOMAIN " + card + " risk same place"), sql("SELECT g.tier || ' ' || g.card_id || ' ' || k.slug || ' ' || "
                + "CASE WHEN g.ltree_path::text = n.ltree_path::text THEN 'same place' ELSE 'elsewhere' END FROM suci.rdf_graphs g JOIN suci.domain_kgs k ON k.kg_id = g.kg_id JOIN suci.catalog_cards cc "
                + "ON cc.card_id = g.card_id JOIN suci.library_nodes n ON n.node_id = cc.volume_node_id WHERE g.iri = ?", sliceIri));
        // a subset of the Edition graph: the ontology's statements and types, no provenance
        String quadsOf = "SELECT count(*) FROM suci.rdf_quads q JOIN suci.rdf_graphs g ON g.graph_id = q.g WHERE g.iri = ?";
        assertEquals(slice.get("quads").asText(), sql(quadsOf, sliceIri).getFirst());
        assertTrue(Integer.parseInt(sql(quadsOf, editionGraph).getFirst()) > slice.get("quads").asInt(), "the provenance stays in the Edition graph");
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.rdf_quads s JOIN suci.rdf_graphs sg ON sg.graph_id = s.g WHERE sg.iri = ? AND NOT EXISTS "
                + "(SELECT 1 FROM suci.rdf_quads e JOIN suci.rdf_graphs eg ON eg.graph_id = e.g WHERE eg.iri = ? AND (e.s, e.p, e.o) = (s.s, s.p, s.o))",
                sliceIri, editionGraph));
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.rdf_quads q JOIN suci.rdf_graphs g ON g.graph_id = q.g JOIN suci.rdf_terms p "
                + "ON p.term_id = q.p WHERE g.iri = ? AND p.lexical NOT LIKE ? AND p.lexical <> 'http://www.w3.org/1999/02/22-rdf-syntax-ns#type'",
                sliceIri, "https://ns.suci.example/test%"), "only the ontology's own predicates and rdf:type");
        assertEquals(List.of("CREATE_GRAPH"), sql("SELECT kind FROM suci.graph_outbox WHERE graph_iri = ?", sliceIri));

        // two runs: the step again from the same inputs gives the same slice and hash
        PgEditions.Card c = editions.card(UUID.fromString(card)).orElseThrow();
        String validated = dock.stepDetail(c.cardId(), "validate").orElseThrow();
        DomainRouter.Routed again = router.route(c, validated, gate.graph(c, "wes", validated));
        assertEquals(json.readTree(sql("SELECT detail::text FROM suci.saga_steps WHERE card_id = ?::uuid AND step = 'route'", card).getFirst()),
                json.readTree(again.detailJson()));
        assertEquals(json.readTree(again.detailJson()), json.readTree(router.route(c, validated, gate.graph(c, "wes", validated)).detailJson()));

        // the same front matter in another Edition of another Volume: the same statements about another Edition, so another hash
        JsonNode twice = upload(volume(ROUTED, "Twice"), policy("Credit Policy", "Chief Risk Officer", "Other words."));
        assertNotEquals(slice.get("sliceSha256").asText(), routeDetail(twice).get("slices").get(0).get("sliceSha256").asText());

        // a Volume under Elsewhere: only the KG above it
        JsonNode other = upload(volume(OTHER, "Other Policy"), policy("Other Policy", "Chief Risk Officer", "Elsewhere."));
        JsonNode od = routeDetail(other);
        assertEquals(1, od.get("slices").size(), od.toString());
        assertEquals("urn:kg:elsewhere", od.get("slices").get(0).get("kg").asText());
    }

    @Test
    void readersSeeTheSliceOfTheEditionTheySeeNowAndAsOfEarlier() throws Exception {
        world();
        String v = volume(ROUTED, "Credit Policy");
        List<String> slices = new ArrayList<>();
        Instant beforeThird = null;
        for (int i = 0; i < 3; i++) {
            if (i == 2) {
                beforeThird = Instant.now();
                Thread.sleep(20);
            }
            JsonNode a = upload(v, policy("Credit Policy", "Chief Risk Officer", "Issue " + i + " of the policy."));
            assertEquals("DONE", a.get("state").asText(), a.toString());
            slices.add(routeDetail(a).get("slices").get(0).get("graph").asText());
        }
        List<String> now = readable(Instant.now());
        assertTrue(now.contains(slices.get(2)), "the newest Edition's slice: " + now);
        assertFalse(now.contains(slices.get(1)) || now.contains(slices.get(0)), "never an older Edition's slice: " + now);
        List<String> then = readable(beforeThird);
        assertTrue(then.contains(slices.get(1)), "as of before the third, the second's slice: " + then);
        assertFalse(then.contains(slices.get(2)) || then.contains(slices.get(0)), then.toString());
    }

    @Test
    void aSliceSayingAnythingAboutAnotherResourceIsRefusedAndTheEditionStillPublished() throws Exception {
        world();
        JsonNode a = upload(volume(ROUTED, "Foreign Owner"), policy("Foreign Owner", "https://people.example.org/cro", "Owned elsewhere."));
        assertEquals("DONE", a.get("state").asText(), a.toString());
        JsonNode d = routeDetail(a);
        assertEquals(0, d.get("slices").size(), d.toString());
        assertEquals(1, d.get("refusedSlices").asInt(), "the acquisition shows the refusal");
        JsonNode refused = d.get("refused").get(0);
        assertEquals("urn:kg:risk", refused.get("kg").asText());
        assertEquals(1, refused.get("refusedSubjects").asInt());
        assertTrue(refused.get("refusedSubjectSha256").asText().matches("[0-9a-f]{64}"));
        String card = a.get("upload").get("cardId").asText();
        assertTrue(sql("SELECT iri FROM suci.rdf_graphs WHERE iri = ?", "urn:kg:risk/" + card).isEmpty());
        // the detail outlives a shred (saga steps, progress events): it names no subject and quotes no text of the document
        assertFalse(a.toString().replace(a.get("upload").toString(), "").contains("people.example.org"), "the acquisition view holds no IRI of it");
        assertEquals(List.of("0"), sql("SELECT (SELECT count(*) FROM suci.saga_steps WHERE card_id = ?::uuid AND step = 'route' AND detail::text LIKE "
                + "'%people.example.org%') + (SELECT count(*) FROM suci.progress_events WHERE body::text LIKE '%people.example.org%')", card));
    }

    @Test
    void shreddingDropsEveryGraphOfTheCardAndNoLiteralOnlyItHeldRemains() throws Exception {
        world();
        String unique = "Zanzibar Ledger Policy 7f3a";
        JsonNode a = upload(volume(ROUTED, "Shred Policy"), policy(unique, "Keeper of Zanzibar 7f3a", "A secret."));
        assertEquals("DONE", a.get("state").asText(), a.toString());
        String card = a.get("upload").get("cardId").asText();
        String sliceIri = "urn:kg:risk/" + card;
        assertEquals(List.of(sliceIri), sql("SELECT iri FROM suci.rdf_graphs WHERE iri = ? AND dropped_at IS NULL", sliceIri));
        assertFalse(sql("SELECT lexical FROM suci.rdf_terms WHERE lexical LIKE '%Zanzibar%'").isEmpty(), "the title and the owner's IRI are terms");

        editionKeys.destroy(a.get("upload").get("keyId").asText(), "key-custodian", UUID.randomUUID());

        assertEquals(List.of(), sql("SELECT iri FROM suci.rdf_graphs WHERE card_id = ?::uuid AND dropped_at IS NULL", card), "no graph of the card is live");
        assertEquals(List.of("CREATE_GRAPH 0", "DROP_GRAPH"), sql("SELECT kind || CASE WHEN kind = 'DROP_GRAPH' THEN '' ELSE ' ' || octet_length(body) END "
                + "FROM suci.graph_outbox WHERE graph_iri = ? ORDER BY position", sliceIri), "the slice's change body quoted the Edition");
        assertEquals(List.of(), sql("SELECT lexical FROM suci.rdf_terms WHERE lexical LIKE '%Zanzibar%'"), "no term only the Edition used remains");
        assertEquals(List.of("1"), sql("SELECT 1 FROM suci.rdf_terms WHERE lexical = 'http://www.w3.org/1999/02/22-rdf-syntax-ns#type'"),
                "terms other Editions use stay");
        assertEquals(List.of("0"), sql("SELECT count(*) FROM suci.rdf_quads q WHERE NOT EXISTS (SELECT 1 FROM suci.rdf_terms t WHERE t.term_id = q.s) "
                + "OR NOT EXISTS (SELECT 1 FROM suci.rdf_terms t WHERE t.term_id = q.p) OR NOT EXISTS (SELECT 1 FROM suci.rdf_terms t WHERE t.term_id = q.o)"));
    }
}
