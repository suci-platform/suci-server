// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.pilot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.eval.pilot.PilotBank;
import com.ash.suci.eval.pilot.PilotClient;
import com.ash.suci.eval.pilot.PilotHome;
import com.ash.suci.eval.pilot.PilotSeed;
import com.ash.suci.eval.pilot.PilotTour;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.SchemaFile;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The tour (S18 contract §6) on a server under the demo mark: the pilot kit seeds Bank of Example over real HTTP, and each of the twelve
 * stops is asserted as its person. The answering model is a stand-in on the loopback that only quotes; its card still goes through the real
 * exam, proposal and second approval. A stop this server cannot show (it rests on S17) is skipped with that reason, never passed.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.test.annotation.DirtiesContext
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class PilotTourServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-tour";
    static final String DIGEST = "d".repeat(64);
    static final String ADMIN_PASSWORD = "kit-made-" + UUID.randomUUID();
    static final String APPROVER_PASSWORD = "kit-made-" + UUID.randomUUID();
    static String admin, name, url, user, pw;
    static Path base;

    @LocalServerPort
    int port;
    PilotHome home;
    PilotTour tour;
    List<String> owed;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_s18kit_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
            // CONFIGURATION: Sūci's sessions never log statement parameters (the DSAR search of stop 10 refuses otherwise)
            try {
                st.execute("ALTER DATABASE " + name + " SET log_parameter_max_length = 0");
            } catch (java.sql.SQLException e) {
                if (!"42501".equals(e.getSQLState())) {
                    throw e;
                }
                st.execute("DROP DATABASE " + name);
                throw new IllegalStateException(com.ash.suci.eval.pilot.PilotKit.NO_SUPERUSER, e);
            }
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        Path scratch = Path.of(System.getProperty("user.home"), "suci-bench-scratch", "tmp", "s18-kit");
        Files.createDirectories(scratch);
        base = Files.createTempDirectory(scratch, "tour");
        registry.add("suci.node.id", () -> "tour-1");
        registry.add("suci.node.address", () -> "http://localhost:19499");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "8");
        registry.add("suci.home", () -> base.resolve("server").toString());
        registry.add("suci.lake.root", () -> base.resolve("server").resolve("lake").toString());
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.demo", () -> "true");
        registry.add("suci.identity.seed-password", () -> ADMIN_PASSWORD);
        registry.add("suci.identity.seed-approver-password", () -> APPROVER_PASSWORD);
        registry.add("suci.search.embed.models-dir", () -> base.resolve("no-models").toString());
        registry.add("suci.dock.poll-millis", () -> "200");
        registry.add("suci.diff.follow-millis", () -> "200");
        registry.add("suci.diff.compute-millis", () -> "200");
        registry.add("suci.ripple.match-millis", () -> "200");
        registry.add("suci.ripple.run-millis", () -> "200");
        registry.add("suci.exam.poll-seconds", () -> "1");
        String model = quotingModel();
        registry.add("suci.llm.providers", () -> "local-quoting");
        registry.add("suci.llm.provider.local-quoting.kind", () -> "openai");
        registry.add("suci.llm.provider.local-quoting.base-url", () -> model);
        registry.add("suci.llm.provider.local-quoting.model", () -> "quoting-model");
        registry.add("suci.llm.provider.local-quoting.model-digest", () -> DIGEST);
        registry.add("suci.llm.provider.local-quoting.residency", () -> "local");
        registry.add("suci.llm.provider.local-quoting.max-tokens", () -> "512");
        Runtime.getRuntime().addShutdownHook(new Thread(PilotTourServerTest::drop));
    }

    static com.sun.net.httpserver.HttpServer modelServer;

    /**
     * A stand-in for llama-server on the loopback: an exam item is answered by quoting its supporting passage (so the card passes librarian-v1
     * as a good model would), any other question by quoting the start of the first passage sent.
     */
    static String quotingModel() throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        var exam = com.ash.suci.eval.exam.Exam.load(com.ash.suci.eval.exam.Corpus.Source.classpath(), "librarian-v1");
        var passage = java.util.regex.Pattern.compile("<<<PASSAGE ([0-9]+) ([0-9a-f]{16})>>>\\n(.*?)\\n<<<END OF PASSAGE \\1 \\2>>>",
                java.util.regex.Pattern.DOTALL);
        modelServer = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        modelServer.createContext("/v1/chat/completions", ex -> {
            String sent = mapper.readTree(ex.getRequestBody()).at("/messages/1/content").asText();
            List<String> passages = passage.matcher(sent).results().map(m -> m.group(3)).toList();
            var item = exam.answerItems().stream().filter(i -> sent.contains(i.question()) && i.passages().equals(passages)).findFirst();
            int p = item.filter(i -> !i.support().isEmpty()).map(i -> i.support().getFirst()).orElse(1);
            ObjectNode answer = mapper.createObjectNode();
            ObjectNode sentence = answer.putArray("sentences").addObject().put("text", "The passage says so.");
            String quoted = passages.get(p - 1);
            sentence.putArray("cites").addObject().put("p", p).put("quote", quoted.substring(0, Math.min(60, quoted.length())));
            answer.put("unanswerable", false);
            byte[] b = mapper.writeValueAsBytes(java.util.Map.of("choices", List.of(java.util.Map.of("message", java.util.Map.of("content",
                    answer.toString()))), "usage", java.util.Map.of("prompt_tokens", 100, "completion_tokens", 50)));
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        modelServer.start();
        return "http://127.0.0.1:" + modelServer.getAddress().getPort() + "/v1";
    }

    static void drop() {
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        } catch (Exception ignored) {
            // a throwaway database on a test server
        }
    }

    static PilotSeed.Llm stubModel() {
        ObjectNode entry = new ObjectMapper().createObjectNode().put("role", "llm").put("source", "the stub").put("revision", "1").put("licence", "MIT");
        entry.putObject("licence_evidence").put("url", "https://example.invalid").put("line", "licence: MIT");
        entry.putObject("files").putObject("model.gguf").put("sha256", DIGEST).put("size", 1);
        entry.putObject("card").put("path", "quoting-model/card.md").put("sha256", "e".repeat(64));
        return new PilotSeed.Llm("quoting-model", entry);
    }

    PilotClient client() {
        return new PilotClient("http://127.0.0.1:" + port, SECRET);
    }

    @BeforeAll
    void seed() throws IOException {
        home = new PilotHome(base.resolve("home"));
        home.addSignIn(PilotBank.ADMIN, ADMIN_PASSWORD);
        home.addSignIn(PilotBank.APPROVER, APPROVER_PASSWORD);
        owed = new PilotSeed(home, client(), stubModel(), false, System.out::println).run();
        owed.forEach(s -> System.out.println("Owed: " + s));
        tour = new PilotTour(home, client());
    }

    @AfterAll
    static void cleanUp() throws IOException {
        if (modelServer != null) {
            modelServer.stop(0);
        }
        if (base != null && Files.exists(base)) {
            try (var all = Files.walk(base)) {
                for (var f : all.sorted(Comparator.reverseOrder()).toList()) {
                    f.toFile().setWritable(true);
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    @ParameterizedTest(name = "stop {0}")
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12})
    @Order(1)
    void stop(int stop) {
        PilotTour.Result r = tour.run(stop);
        System.out.println(r.line());
        assertEquals(PilotTour.Outcome.PASS, r.outcome(), r.line());
    }

    @Test
    @Order(2)
    void aSecondSeedChangesNothingAndNoPasswordIsAudited() throws Exception {
        String state = Files.readString(home.state());
        String signIns = Files.readString(home.signIns());
        long cards = count("SELECT count(*) FROM catalog_cards");
        long grants = count("SELECT count(*) FROM role_assignments");
        long changes = count("SELECT count(*) FROM admin_changes");
        new PilotSeed(home, client(), stubModel(), false, System.out::println).run();
        assertEquals(state, Files.readString(home.state()));
        assertEquals(signIns, Files.readString(home.signIns()));
        assertEquals(cards, count("SELECT count(*) FROM catalog_cards"));
        assertEquals(grants, count("SELECT count(*) FROM role_assignments"));
        assertEquals(changes, count("SELECT count(*) FROM admin_changes"));
        for (String password : home.readSignIns().values()) {
            assertFalse(count("SELECT count(*) FROM audit_log WHERE coalesce(detail::text, '') || coalesce(target, '') LIKE '%"
                    + password + "%'") > 0, "a password is in the audit log");
        }
    }

    /** S18 review ruling 2: with the test ontology 0.2.0 bound, the gate holds FX Desk Limits and no other document. */
    @Test
    @Order(3)
    void theOntologyHoldsFxDeskLimitsAndNoOtherDocument() throws Exception {
        assertEquals(1, count("SELECT count(DISTINCT h.card_id) FROM hold_shelf h WHERE h.reason <> 'REVIEW'"), "one document held by the ontology");
        assertEquals(1, count("SELECT count(*) FROM hold_shelf h JOIN catalog_cards cc ON cc.card_id = h.card_id JOIN library_nodes n "
                + "ON n.node_id = cc.volume_node_id WHERE h.reason = 'SHACL' AND h.resolved_at IS NULL "
                + "AND n.call_number = 'cn=FX Desk Limits,ou=Market Risk,ou=Risk,o=Bank of Example'"), "FX Desk Limits is held by the SHACL gate");
    }

    long count(String sql) throws Exception {
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 1), "count"); Connection c = ds.getConnection();
             Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
