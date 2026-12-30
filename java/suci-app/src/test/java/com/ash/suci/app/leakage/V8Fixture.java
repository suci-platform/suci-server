// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.app.graph.GraphStores;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.llm.LlmGateway.Purpose;
import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.store.LlmBudgets;
import com.ash.suci.llm.store.LlmPolicies;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * What the leakage v8 server tests share: a throwaway database with the schema, a home under {@code ~/suci-bench-scratch/tmp} (never /tmp),
 * the Librarian on the stub provider with an APPROVED ANSWER card for its digest and an installation budget, tokens, publishing an Edition
 * through the Dock, a Domain KG and its slices, SQL, and the shape of a refusal (what may differ by nothing but the id named).
 */
public final class V8Fixture {

    /** The stub's digest, which the ANSWER card names. */
    public static final String DIGEST = "c".repeat(64);

    final String secret;
    String admin, name, url, user, pw;
    Path home;
    public final ObjectMapper json = new ObjectMapper();

    public V8Fixture(String secret) {
        this.secret = secret;
    }

    /** Seed work run on the fresh database before the server starts. */
    @FunctionalInterface
    public interface Seed {
        void run(DataSource ds) throws Exception;
    }

    /**
     * Creates the database with the schema, runs {@code seed} on it, adds the ANSWER card and the installation's ANSWER budget, and points
     * the server at it, with the stub provider (local) as the only model. Its database is dropped at shutdown.
     */
    public void database(DynamicPropertyRegistry registry, String prefix, String nodeId, Seed seed) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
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
        try (var ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgAccessControl people = new PgAccessControl(ds);
            people.addPrincipal("v8-m1", PrincipalKind.USER, "v8-m1");
            people.addPrincipal("v8-c1", PrincipalKind.USER, "v8-c1");
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                // an APPROVED card that lets the stub's digest answer questions, as an approved model.card.approve would leave it
                st.execute("INSERT INTO admin_changes (change_id, kind, payload, proposed_by, reason) VALUES ('00000000-0000-4000-8000-0000000000c8', "
                        + "'model.card.approve', '{}', 'v8-m1', 'leakage v8')");
                st.execute("INSERT INTO model_cards (model, version, kind, lock_entry, lock_entry_sha256, model_sha256, intended_use, out_of_scope_use, "
                        + "limits, training_data, risk_tier, owner, monitoring, human_oversight, card, card_sha256, created_by, languages, usages, state, "
                        + "proposed_by, proposed_at, approved_by, approved_at, approve_change_id) VALUES ('stub-model', 1, 'LLM', '{}', repeat('a', 64), '"
                        + DIGEST + "', 'i', 'o', 'l', 't', 'LOW', 'v8-m1', 'm', 'h', '{}', repeat('b', 64), 'v8-m1', ARRAY['en'], ARRAY['ANSWER'], 'APPROVED', "
                        + "'v8-m1', now(), 'v8-c1', now(), '00000000-0000-4000-8000-0000000000c8')");
                c.setAutoCommit(false);
                LlmBudgets.set(c, null, "DAY", 10_000_000L, null, null, false, "setup", null, Purpose.ANSWER);
                c.commit();
            }
            seed.run(ds);
        }
        registry.add("suci.node.id", () -> nodeId);
        registry.add("suci.node.address", () -> "http://localhost:19620");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "8");
        Path base = Path.of(System.getProperty("user.home"), "suci-bench-scratch", "tmp");
        Files.createDirectories(base);
        home = Files.createTempDirectory(base, "suci-leakv8-home");
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> secret);
        registry.add("suci.dock.poll-millis", () -> "200");
        registry.add("suci.llm.providers", () -> "local-stub");
        registry.add("suci.llm.provider.local-stub.kind", () -> "stub");
        registry.add("suci.llm.provider.local-stub.model", () -> "stub-model");
        registry.add("suci.llm.provider.local-stub.model-digest", () -> DIGEST);
        registry.add("suci.llm.provider.local-stub.residency", () -> "local");
        registry.add("suci.llm.provider.local-stub.max-tokens", () -> "512");
        String a = admin, n = name, u = user, p = pw;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> drop(a, n, u, p)));
    }

    /** Turns the Librarian's ANSWER policy on at {@code node} (local only), as an approved {@code llm.policy.set} would. */
    public static void answerOn(DataSource ds, String node) throws Exception {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            LlmPolicies.set(c, CallNumber.parse(node), new LlmPolicies.Policy(true, Residency.LOCAL, false, false), "setup", null, Purpose.ANSWER);
            c.commit();
        }
    }

    /** Deletes the server's home (the database goes at shutdown, in case a test stopped early). */
    public void cleanUp() throws java.io.IOException {
        if (home != null && Files.exists(home)) {
            try (var all = Files.walk(home)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    Files.deleteIfExists(f);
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

    /** A token for {@code sub}, good for two hours (a loaded run outlasts ten minutes, and an expired token reads as a miss, not a leak). */
    public String bearer(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(7200), secret.getBytes(StandardCharsets.UTF_8));
    }

    /** A Markdown document with a title and a body. */
    public static String doc(String title, String body) {
        return "---\ntitle: " + title + "\n---\n# " + title + "\n\n" + body + "\n";
    }

    /** Publishes a Markdown Edition (classification and effective time optional) and waits for the Dock: {cardId, edition, graph, keyId, ...}. */
    public JsonNode publish(MockMvc mvc, String who, String volume, String text, String classification, String effectiveAt) throws Exception {
        return publish(mvc, who, volume, text, classification, effectiveAt, "DONE");
    }

    /** {@link #publish(MockMvc, String, String, String, String, String)} ending in {@code finalState} (HELD: the SHACL gate held it). */
    public JsonNode publish(MockMvc mvc, String who, String volume, String text, String classification, String effectiveAt, String finalState)
            throws Exception {
        MockHttpServletRequestBuilder req = post("/api/v1/editions").param("volume", volume).param("fileName", "doc.md").header("Authorization", bearer(who))
                .contentType(MediaType.parseMediaType("text/markdown")).content(text);
        if (classification != null) {
            req = req.param("classification", classification);
        }
        if (effectiveAt != null) {
            req = req.param("effectiveAt", effectiveAt);
        }
        JsonNode out = json.readTree(mvc.perform(req).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String acq = out.path("acquisition").path("acquisitionId").asText();
        String state = null;
        for (int i = 0; i < 600 && (state == null || "RUNNING".equals(state)); i++) {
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

    /** A Domain KG defined at a node (as an approved graph.domain.create would leave it), routing one ontology. */
    public static void kg(DataSource ds, String slug, String node, String ontology) throws Exception {
        exec(ds, "INSERT INTO domain_kgs (slug, iri, display_name, node_id, created_by) SELECT '" + slug + "', 'urn:kg:" + slug + "', '" + slug
                + "', node_id, 'setup' FROM library_nodes WHERE call_number = '" + node + "'");
        exec(ds, "INSERT INTO domain_routes (kg_id, ontology_iri) SELECT kg_id, '" + ontology + "' FROM domain_kgs WHERE slug = '" + slug + "'");
    }

    /** Writes a Domain KG slice of an Edition, {@code urn:kg:<slug>/<cardId>}, through the graph store's own writer: [subject, predicate, object] IRIs. */
    public static void slice(DataSource ds, GraphStores stores, String slug, String cardId, List<String[]> statements) throws Exception {
        Term.Iri g = new Term.Iri("urn:kg:" + slug + "/" + cardId);
        List<Quad> quads = new ArrayList<>();
        for (String[] st : statements) {
            Term o = st[2].startsWith("urn:") || st[2].startsWith("http") ? new Term.Iri(st[2]) : Term.Literal.of(st[2]);
            quads.add(new Quad(g, new Term.Iri(st[0]), new Term.Iri(st[1]), o));
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            stores.writer().apply(c, List.of(new GraphChange.CreateGraph("slice:" + g.value(), g, GraphTier.DOMAIN, quads)));
            c.commit();
        }
    }

    public static void exec(DataSource ds, String statement) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(statement);
        }
    }

    public static List<String> sql(DataSource ds, String query) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(query)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }

    public static String one(DataSource ds, String query) throws Exception {
        List<String> out = sql(ds, query);
        return out.isEmpty() ? null : out.getFirst();
    }

    /** An HTTP answer: status, body (an empty object when there is none) and the raw text. */
    public record Answer(int status, JsonNode body, String raw) {
    }

    public Answer call(MockMvc mvc, String who, MockHttpServletRequestBuilder r, String body) throws Exception {
        r.header("Authorization", bearer(who));
        if (body != null) {
            r.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        var res = mvc.perform(r).andReturn().getResponse();
        String raw = res.getContentAsString(StandardCharsets.UTF_8);
        JsonNode parsed;
        try {
            parsed = raw.isBlank() ? json.createObjectNode() : json.readTree(raw);
        } catch (Exception e) {
            parsed = json.createObjectNode();                 // not JSON (an Edition's bytes): the raw text stands
        }
        return new Answer(res.getStatus(), parsed, raw);
    }

    /** The parts of a refusal that may differ by nothing but the id named: status, code, sentence (the id as X) and the body's fields. */
    public static String shape(Answer a, String id) {
        return a.status() + " " + a.body().path("code").asText() + " " + a.body().path("detail").asText().replace(id, "X") + " " + fields(a.body());
    }

    public static Set<String> fields(JsonNode n) {
        Set<String> out = new TreeSet<>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }

    /** The answer with what differs between any two asks removed (its id, instants and the passages' order), for byte-for-byte comparison. */
    public static String normalised(JsonNode answer) {
        var copy = answer.deepCopy();
        if (copy instanceof com.fasterxml.jackson.databind.node.ObjectNode o) {
            o.remove(List.of("answerId", "validAt", "knownAt"));
        }
        return copy.toString();
    }

    /** Every text value anywhere in a JSON tree, with its path, for searching answers for what must not be in them. */
    public static void texts(JsonNode n, String path, Map<String, String> out) {
        if (n.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = n.fields(); it.hasNext();) {
                Map.Entry<String, JsonNode> e = it.next();
                texts(e.getValue(), path + "." + e.getKey(), out);
            }
        } else if (n.isArray()) {
            for (int i = 0; i < n.size(); i++) {
                texts(n.get(i), path + "[" + i + "]", out);
            }
        } else if (n.isTextual()) {
            out.put(path, n.asText());
        }
    }
}
