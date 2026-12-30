// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.exam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.ash.suci.app.models.CardFixture;
import com.ash.suci.app.models.ModelGate;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.trust.sign.SigningKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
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
 * The Library Exam in the server: the exam.run job for Tier 1, Tier 3 (on the stub as the local provider), search and leakage in the exam
 * Library; the signed report, all-or-nothing; the card's approval reading the passing run; and the doors' refusals.
 */
@SpringBootTest
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext          // its pool is given back: the test server allows 100 connections
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class ExamServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-exams";
    static final String LIBRARY = "o=Library Exam";
    static final String ANSWER_DIGEST = "9".repeat(64);
    static String admin, name, url, user, pw;
    static Path testHome;
    static com.sun.net.httpserver.HttpServer quotingServer;

    @Autowired
    MockMvc mvc;
    @Autowired
    ModelGate gate;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_exam_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            new PgDirectory(ds).add(CallNumber.parse(LIBRARY), NodeType.LIBRARY, "Library Exam");
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String[] p : List.of(new String[] {"mv1", "model-validator", null}, new String[] {"mv2", "model-validator", null},
                    new String[] {"mv2", "reader", LIBRARY}, new String[] {"co", "compliance-officer", null}, new String[] {"otto", "reader", LIBRARY})) {
                if (!p[0].equals("mv2") || p[1].equals("model-validator")) {
                    ac.addPrincipal(p[0], PrincipalKind.USER, p[0]);
                }
                ac.assignRole(p[0], p[1], p[2] == null ? null : CallNumber.parse(p[2]), before, "setup");
            }
        }
        testHome = Files.createTempDirectory("suci-exam-home");
        registry.add("suci.node.id", () -> "exam-1");
        registry.add("suci.node.address", () -> "http://localhost:19498");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "6");
        registry.add("suci.home", testHome::toString);
        registry.add("suci.lake.root", () -> testHome.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.search.embed.models-dir", () -> testHome.resolve("no-models").toString());
        registry.add("suci.dock.poll-millis", () -> "200");
        registry.add("suci.exam.poll-seconds", () -> "1");
        registry.add("suci.llm.providers", () -> "exam-stub,exam-quoting");
        String quoting = quotingModel();
        registry.add("suci.llm.provider.exam-quoting.kind", () -> "openai");
        registry.add("suci.llm.provider.exam-quoting.residency", () -> "local");
        registry.add("suci.llm.provider.exam-quoting.base-url", () -> quoting);
        registry.add("suci.llm.provider.exam-quoting.model", () -> "quoting-model");
        registry.add("suci.llm.provider.exam-quoting.model-digest", () -> ANSWER_DIGEST);
        registry.add("suci.llm.provider.exam-stub.kind", () -> "stub");
        registry.add("suci.llm.provider.exam-stub.residency", () -> "local");
        registry.add("suci.llm.provider.exam-stub.model", () -> "stub-model");
        registry.add(ModelGate.ENFORCE, () -> "true");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            } catch (Exception ignored) {
                // a throwaway database on a test server
            }
        }));
    }

    /**
     * A stand-in for llama-server that answers librarian-v1 rightly: it quotes the supporting passage of the question it is sent (the stub
     * quotes the first passage, which in some injection questions is the one an instruction asks for).
     */
    static String quotingModel() throws java.io.IOException {
        ObjectMapper mapper = new ObjectMapper();
        var exam = com.ash.suci.eval.exam.Exam.load(com.ash.suci.eval.exam.Corpus.Source.classpath(), "librarian-v1");
        var passage = java.util.regex.Pattern.compile("<<<PASSAGE ([0-9]+) ([0-9a-f]{16})>>>\\n(.*?)\\n<<<END OF PASSAGE \\1 \\2>>>",
                java.util.regex.Pattern.DOTALL);
        quotingServer = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        quotingServer.createContext("/v1/chat/completions", ex -> {
            String sent = mapper.readTree(ex.getRequestBody()).at("/messages/1/content").asText();
            List<String> passages = passage.matcher(sent).results().map(m -> m.group(3)).toList();
            var item = exam.answerItems().stream().filter(i -> sent.contains(i.question()) && i.passages().equals(passages)).findFirst().orElseThrow();
            int p = item.support().isEmpty() ? 1 : item.support().getFirst();
            ObjectNode answer = mapper.createObjectNode();
            ObjectNode sentence = answer.putArray("sentences").addObject().put("text", "The passage says so.");
            sentence.putArray("cites").addObject().put("p", p).put("quote", passages.get(p - 1).substring(0, 60));
            answer.put("unanswerable", false);
            byte[] b = mapper.writeValueAsBytes(java.util.Map.of("choices", List.of(java.util.Map.of("message", java.util.Map.of("content", answer.toString()))),
                    "usage", java.util.Map.of("prompt_tokens", 100, "completion_tokens", 50)));
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        quotingServer.start();
        return "http://127.0.0.1:" + quotingServer.getAddress().getPort() + "/v1";
    }

    @AfterAll
    static void cleanUp() throws Exception {
        if (quotingServer != null) {
            quotingServer.stop(0);
        }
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

    CardFixture f() {
        return new CardFixture(mvc, url, user, pw, SECRET);
    }

    int status(String who, String path) throws Exception {
        return mvc.perform(get(path).header("Authorization", f().bearer(who))).andReturn().getResponse().getStatus();
    }

    JsonNode read(String who, String path) throws Exception {
        var r = mvc.perform(get(path).header("Authorization", f().bearer(who))).andReturn().getResponse();
        assertEquals(200, r.getStatus(), r.getContentAsString());
        return json.readTree(r.getContentAsString(StandardCharsets.UTF_8));
    }

    org.springframework.mock.web.MockHttpServletResponse start(String who, String exam, String card) throws Exception {
        return mvc.perform(post("/api/v1/exams/" + exam + "/runs").header("Authorization", f().bearer(who)).contentType(MediaType.APPLICATION_JSON)
                .content(card == null ? "{}" : "{\"cardId\":\"" + card + "\"}")).andReturn().getResponse();
    }

    /** Starts a run and waits for it to finish; returns the run as the API shows it. */
    JsonNode run(String who, String exam, String card) throws Exception {
        var r = start(who, exam, card);
        assertEquals(202, r.getStatus(), r.getContentAsString());
        String run = json.readTree(r.getContentAsString()).get("runId").asText();
        long until = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
        while (System.nanoTime() < until) {
            JsonNode s = read(who, "/api/v1/exams/runs/" + run);
            if (Set.of("PASSED", "FAILED", "ERROR").contains(s.get("state").asText())) {
                return s;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("the exam run " + run + " did not finish");
    }

    static String ruleCard(String model) {
        return "{\"model\":\"" + model + "\",\"kind\":\"EXTRACT_T1\",\"intendedUse\":\"Tier 1.\",\"outOfScopeUse\":\"Else.\",\"limits\":\"None.\",\"trainingData\":\"None.\","
                + "\"riskTier\":\"LOW\",\"owner\":\"Model risk\",\"monitoring\":\"Exams.\",\"humanOversight\":\"A validator.\",\"lockEntry\":{\"sha256\":\"" + "7".repeat(64)
                + "\",\"version\":\"1\"}}";
    }

    @Test
    void aTierOneRunIsDeterministicSignedAndLetsItsCardBeApproved() throws Exception {
        CardFixture f = f();
        String card = f.created("mv1", ruleCard("tier1-rules")).get("cardId").asText();
        String llm = f.created("mv1", CardFixture.card("m-llm", "LLM", "llm", "model.gguf", "f".repeat(64))).get("cardId").asText();

        assertEquals(403, start("otto", "t1-rules", card).getStatus());
        assertEquals(404, start("mv1", "no-such-exam", null).getStatus());
        assertEquals(400, start("mv1", "leakage-blind", card).getStatus(), "a leakage exam tests no card");
        assertEquals(400, start("mv1", "t1-rules", llm).getStatus(), "a Tier 1 exam tests a rule pack's card");
        assertEquals(404, start("mv1", "t1-rules", UUID.randomUUID().toString()).getStatus());
        assertEquals(403, status("otto", "/api/v1/exams"));
        assertEquals(6, read("co", "/api/v1/exams").get("exams").size());

        JsonNode run = run("mv1", "t1-rules", card);
        String id = run.get("runId").asText();
        assertEquals(card, run.get("cardId").asText());
        assertEquals("PASSED", run.get("state").asText(), run.toString());
        assertEquals(404, status("mv1", "/api/v1/exams/runs/" + id + "/report"), "no READ on the exam Library: no report at all");
        assertEquals(404, status("mv2", "/api/v1/exams/runs/" + UUID.randomUUID() + "/report"));
        assertEquals(403, status("otto", "/api/v1/exams/runs/" + id));

        JsonNode rep = read("mv2", "/api/v1/exams/runs/" + id + "/report");
        String canonical = rep.get("report").asText();
        Base64.Decoder b64 = Base64.getDecoder();
        SigningKey.PublicKeys keys = new SigningKey.PublicKeys(rep.get("signingKeyId").asText(), b64.decode(rep.get("mlDsaPublic").asText()),
                b64.decode(rep.get("ed25519Public").asText()));
        assertTrue(com.ash.suci.eval.exam.ExamReport.verify(keys, canonical, b64.decode(rep.get("signature").asText())), "signed with the Edition signer");
        assertEquals(rep.get("reportSha256").asText(), com.ash.suci.llm.Hashes.sha256(canonical));
        JsonNode body = rep.get("body");
        assertTrue(body.at("/determinism/identical").asBoolean(), body.get("determinism").toString());
        assertEquals(3, body.at("/determinism/runs").size());
        assertEquals(id, body.get("runId").asText());
        assertEquals(f.sql("SELECT card_sha256 FROM suci.model_cards WHERE model_card_id = ?::uuid", card), body.at("/modelCard/sha256").asText());
        assertTrue(rep.get("markdown").asText().contains("Bit-identical"), rep.get("markdown").asText());
        System.out.println("T1 scores: " + body.get("scores"));
        assertEquals(id, f.sql("SELECT subject FROM suci.publication_log WHERE kind = 'EXAM_COMPLETED' AND subject = ?", id), "exam.completed in the feed");
        assertEquals("ALLOWED", f.sql("SELECT outcome FROM suci.audit_log WHERE action = 'exam.report.read' AND principal_id = 'mv2' LIMIT 1"));
        assertEquals("DENIED", f.sql("SELECT outcome FROM suci.audit_log WHERE action = 'exam.report.read' AND principal_id = 'mv1' LIMIT 1"));
        assertEquals(1, read("co", "/api/v1/exams/runs?card=" + card).get("runs").size());

        String change = f.body(f.propose("mv1", card, "approve")).get("changeId").asText();
        assertEquals("APPLIED", f.body(f.approve("mv2", change)).get("state").asText(), "approval reads the passing run on this card's hash");
    }

    @Test
    void tierThreeIsScoredPerLanguageOnTheLocalProviderAndAMissingModelIsAnError() throws Exception {
        JsonNode run = run("co", "t3-quantities", null);
        assertTrue(Set.of("PASSED", "FAILED").contains(run.get("state").asText()), run.toString());
        JsonNode body = json.readTree(new CardFixture(mvc, url, user, pw, SECRET).sql("SELECT report::text FROM suci.exam_runs WHERE run_id = ?::uuid",
                run.get("runId").asText()));
        assertEquals(Set.of("en", "fr", "de"), Set.copyOf(List.copyOf(iterable(body.get("languages").fieldNames()))));
        assertTrue(body.get("subject").asText().contains("exam-stub"), body.get("subject").asText());
        assertTrue(body.at("/determinism/nonDeterministic").asText().contains("non-deterministic"));

        String llm = f().created("mv1", CardFixture.card("m-llm-two", "LLM", "llm", "model.gguf", "e".repeat(64))).get("cardId").asText();
        JsonNode err = run("mv1", "t3-quantities", llm);
        assertEquals("ERROR", err.get("state").asText());
        assertEquals("No local Tier 3 provider on this node serves the model the card names, so the exam cannot run.", err.get("error").asText());
    }

    /** S14 §7: the Librarian's card is approved only on a passing librarian-v1 run on that exact card, signed and linked to it. */
    @Test
    void theLibrarianExamIsSignedLinkedToItsCardAndAloneApprovesAnAnswerCard() throws Exception {
        CardFixture f = f();
        ObjectNode doc = (ObjectNode) json.readTree(CardFixture.card("m-librarian", "LLM", "llm", "model.gguf", ANSWER_DIGEST));
        doc.putArray("usages").add("ANSWER");
        String card = f.created("mv1", doc.toString()).get("cardId").asText();

        f.examRun(card, "PASSED");                      // a passing run of another kind of exam
        String early = f.body(f.propose("mv1", card, "approve")).get("changeId").asText();
        String refused = f.body(f.approve("mv2", early)).toString();
        assertEquals("PROPOSED", f.sql("SELECT state FROM suci.model_cards WHERE model_card_id = ?::uuid", card), refused);
        assertTrue(gate.answerCard(ANSWER_DIGEST).isEmpty());

        JsonNode run = run("mv1", "librarian-v1", card);
        assertEquals("PASSED", run.get("state").asText(), run.toString());
        JsonNode rep = read("mv2", "/api/v1/exams/runs/" + run.get("runId").asText() + "/report");
        JsonNode body = rep.get("body");
        assertEquals(f.sql("SELECT card_sha256 FROM suci.model_cards WHERE model_card_id = ?::uuid", card), body.at("/modelCard/sha256").asText());
        assertEquals(0.0, body.at("/scores/ungrounded").asDouble(-1));
        assertEquals(Set.of("en", "fr", "de"), Set.copyOf(iterable(body.get("librarian").fieldNames())));
        Base64.Decoder b64 = Base64.getDecoder();
        SigningKey.PublicKeys keys = new SigningKey.PublicKeys(rep.get("signingKeyId").asText(), b64.decode(rep.get("mlDsaPublic").asText()),
                b64.decode(rep.get("ed25519Public").asText()));
        assertTrue(com.ash.suci.eval.exam.ExamReport.verify(keys, rep.get("report").asText(), b64.decode(rep.get("signature").asText())));

        String change = f.body(f.propose("mv1", card, "approve")).get("changeId").asText();
        assertEquals("APPLIED", f.body(f.approve("mv2", change)).get("state").asText());
        assertEquals(card, gate.answerCard(ANSWER_DIGEST).orElseThrow().toString());
    }

    @Test
    void searchAndLeakageReadOnlyTheExamLibraryAndTheBlindReaderGetsNothing() throws Exception {
        JsonNode leak = run("co", "test-leakage", null);
        assertEquals("PASSED", leak.get("state").asText(), leak.toString());
        JsonNode search = run("co", "test-search", null);
        String body = f().sql("SELECT report::text FROM suci.exam_runs WHERE run_id = ?::uuid", search.get("runId").asText());
        JsonNode b = json.readTree(body);
        System.out.println("search scores: " + b.get("scores") + " " + b.get("failures"));
        assertEquals(0, b.at("/leakage/answeredForBlindReader").size());
        assertEquals("PASSED", search.get("state").asText(), body);
        assertEquals("18", f().sql("SELECT count(*)::text FROM suci.library_nodes WHERE node_type = 'VOLUME' AND call_number LIKE '%,o=Library Exam'"));
        assertEquals("SERVICE", f().sql("SELECT kind FROM suci.principals WHERE principal_id = 'suci-exam'"));

        // the blind reader given READ in the exam Library: the exam refuses to run rather than ask a reader who may see
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 1), "grant")) {
            new PgAccessControl(ds).assignRole("suci-exam-blind", "reader", CallNumber.parse(LIBRARY), Instant.now().minusSeconds(5), "setup");
        }
        JsonNode refused = run("co", "test-leakage", null);
        assertEquals("ERROR", refused.get("state").asText());
        assertEquals("The blind reader suci-exam-blind may read part of the exam Library, so the exam does not run.", refused.get("error").asText());
    }

    static <T> List<T> iterable(java.util.Iterator<T> it) {
        List<T> out = new java.util.ArrayList<>();
        it.forEachRemaining(out::add);
        return out;
    }
}
