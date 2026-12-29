// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.identity.Tokens;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** What the graph's server tests share: a throwaway database, tokens, publishing an Edition, writing a Domain KG slice, SQL. */
final class GraphFixture {

    final String secret;
    String admin, name, url, user, pw;
    java.nio.file.Path home;
    final ObjectMapper json = new ObjectMapper();

    GraphFixture(String secret) {
        this.secret = secret;
    }

    /** Creates the database with the schema, runs {@code seed} on it, and points the server at it. */
    void database(DynamicPropertyRegistry registry, String prefix, String nodeId, SeedWork seed) throws Exception {
        database(registry, System.getenv("SUCI_TEST_DB_URL"), prefix, nodeId, seed);
    }

    /** {@link #database(DynamicPropertyRegistry, String, String, SeedWork)} on the PostgreSQL server {@code adminUrl} (the relay's own). */
    void database(DynamicPropertyRegistry registry, String adminUrl, String prefix, String nodeId, SeedWork seed) throws Exception {
        admin = adminUrl;
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (var ds = com.ash.suci.persistence.Database.open(new com.ash.suci.core.config.SuciConfig.Database(url, user, pw, 2), "seed")) {
            seed.run(ds);
        }
        registry.add("suci.node.id", () -> nodeId);
        registry.add("suci.node.address", () -> "http://localhost:19495");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "8");
        home = java.nio.file.Files.createTempDirectory("suci-graph-home");
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> secret);
        String a = admin, n = name, u = user, p = pw;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> drop(a, n, u, p)));
    }

    interface SeedWork {
        void run(DataSource ds) throws Exception;
    }

    /** Drops the database and the server's home (also run at shutdown, in case a test stopped early). */
    void cleanUp() throws java.io.IOException {
        if (home != null && java.nio.file.Files.exists(home)) {
            try (var all = java.nio.file.Files.walk(home)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    java.nio.file.Files.deleteIfExists(f);
                }
            }
        }
    }

    private static void drop(String admin, String name, String user, String pw) {
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        } catch (Exception ignored) {
            // a throwaway database on a test server
        }
    }

    String bearer(String sub) {
        // two hours: a leakage run on a loaded build machine outlasts ten minutes, and an expired token reads as a miss, not a leak
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(7200), secret.getBytes(StandardCharsets.UTF_8));
    }

    static String text(String title, String canary) {
        return "---\ntitle: " + title + "\nreference: " + canary + "\n---\n\n# " + title + "\n\nThis document is " + canary + ".\n";
    }

    /** Publishes a Markdown Edition and waits for the Dock: {cardId, edition, graph, keyId}. */
    JsonNode publish(MockMvc mvc, String who, String volume, String text, String effectiveAt, String finalState) throws Exception {
        var req = post("/api/v1/editions").param("volume", volume).param("fileName", "doc.md").header("Authorization", bearer(who))
                .contentType(MediaType.parseMediaType("text/markdown")).content(text);
        if (effectiveAt != null) {
            req = req.param("effectiveAt", effectiveAt);
        }
        JsonNode out = json.readTree(mvc.perform(req).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String acq = out.path("acquisition").path("acquisitionId").asText();
        String state = null;
        for (int i = 0; i < 400 && (state == null || "RUNNING".equals(state)); i++) {
            if (i > 0) {
                Thread.sleep(50);
            }
            state = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + acq).header("Authorization", bearer(who))).andReturn().getResponse()
                    .getContentAsString()).path("state").asText();
        }
        if (!finalState.equals(state)) {
            throw new AssertionError("acquisition " + acq + " is " + state);
        }
        return out;
    }

    /** POST /api/v1/graph/query with a body. */
    ResultActions query(MockMvc mvc, String who, ObjectNode body) throws Exception {
        return mvc.perform(post("/api/v1/graph/query").header("Authorization", bearer(who)).contentType(MediaType.APPLICATION_JSON)
                .content(body.toString()));
    }

    ObjectNode body(String sparql) {
        return json.createObjectNode().put("query", sparql);
    }

    JsonNode read(ResultActions r) throws Exception {
        return json.readTree(r.andReturn().getResponse().getContentAsString());
    }

    /** A Domain KG defined at a node (as an approved graph.domain.create would leave it), routing one ontology. */
    void kg(String slug, String displayName, String node, String ontology) throws Exception {
        sqlRun("INSERT INTO suci.domain_kgs (slug, iri, display_name, node_id, created_by) SELECT '" + slug + "', 'urn:kg:" + slug + "', '"
                + displayName + "', node_id, 'setup' FROM suci.library_nodes WHERE call_number = '" + node + "'");
        sqlRun("INSERT INTO suci.domain_routes (kg_id, ontology_iri) SELECT kg_id, '" + ontology + "' FROM suci.domain_kgs WHERE slug = '" + slug + "'");
    }

    /** Writes a Domain KG slice of an Edition, {@code urn:kg:<slug>/<cardId>}, through the graph store's own writer. */
    void slice(DataSource ds, GraphStores stores, String slug, String cardId, String editionIri, List<String[]> statements) throws Exception {
        Term.Iri g = new Term.Iri("urn:kg:" + slug + "/" + cardId);
        apply(ds, stores, new GraphChange.CreateGraph("slice:" + g.value(), g, GraphTier.DOMAIN, quads(g, editionIri, statements)));
    }

    /** Adds statements to a slice, or retires them ({@code add} false). */
    void sliceChange(DataSource ds, GraphStores stores, String slug, String cardId, String editionIri, List<String[]> statements, boolean add)
            throws Exception {
        Term.Iri g = new Term.Iri("urn:kg:" + slug + "/" + cardId);
        String id = "slice-change:" + UUID.randomUUID();
        apply(ds, stores, add ? new GraphChange.AddQuads(id, quads(g, editionIri, statements))
                : new GraphChange.RemoveQuads(id, quads(g, editionIri, statements)));
    }

    private static List<Quad> quads(Term.Iri g, String editionIri, List<String[]> statements) {
        List<Quad> quads = new ArrayList<>();
        for (String[] st : statements) {
            Term o = st[2].startsWith("urn:") || st[2].startsWith("http") ? new Term.Iri(st[2]) : Term.Literal.of(st[2]);
            quads.add(new Quad(g, new Term.Iri(st[0].isEmpty() ? editionIri : st[0]), new Term.Iri(st[1]), o));
        }
        return quads;
    }

    private static void apply(DataSource ds, GraphStores stores, GraphChange change) throws Exception {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            stores.writer().apply(c, List.of(change));
            c.commit();
        }
    }

    void sqlRun(String statement) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement()) {
            st.execute(statement);
        }
    }

    List<String> sql(String query) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pw); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(query)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }
}
