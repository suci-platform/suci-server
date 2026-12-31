// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.eval.exam.ExamReport;
import com.ash.suci.eval.gate.GateParts;
import com.ash.suci.llm.Hashes;
import com.ash.suci.ml.lock.ModelsLock;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.trust.sign.SigningKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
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
 * R2 gate, S12 §6 item 6, on a fresh database built from the full schema file: every model in use (each entry of {@code models.lock}, given by
 * {@code SUCI_R2_MODELS_LOCK}, and each {@code models/<model>/pieces.json} of this repository) must have a shipped card whose lock entry names
 * the same files and hashes; the card is written, given its signed exam report and approved with four eyes, and the model gate must then open
 * for its hash; a model swapped for one without a card must be refused.
 *
 * <p>Release 2 covers the models of {@code models.lock}. A folder under {@code models/} that the lock does not name and for which no card ships (the
 * bundled language model) is not in Release 2: it is recorded as held, and the enforcing gate must refuse its hash.
 *
 * <p>The exam reports come from {@code SUCI_R2_EXAM_EVIDENCE}: a folder holding, at any depth, the {@code report.json} and
 * {@code report.sig.json} that {@code suci-eval exam run} wrote for the card (matched by the card's SHA-256; a PASSED verdict and a signature
 * that verifies with the exam's purpose are required). Without that folder each card is given a report made and signed here, marked as a
 * fixture: the approval path runs in every build, and the gate refuses fixtures. Writes {@code models.json} for the gate.
 */
@SpringBootTest
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class R2GateModelsServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-r2gate";
    static final ObjectMapper JSON = new ObjectMapper();
    static String admin, name, url, user, pw;
    static Path testHome;

    @Autowired
    MockMvc mvc;
    @Autowired
    ModelGate gate;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_r2gate_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(60);
            for (String p : List.of("mv1", "mv2")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
                ac.assignRole(p, "model-validator", null, before, "setup");
            }
        }
        testHome = Files.createTempDirectory("suci-r2gate-home");
        registry.add("suci.node.id", () -> "r2gate-1");
        registry.add("suci.node.address", () -> "http://localhost:19497");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "4");
        registry.add("suci.home", testHome::toString);
        registry.add("suci.lake.root", () -> testHome.resolve("lake").toString());
        registry.add("suci.auth.token-secret", () -> SECRET);
        registry.add("suci.search.embed.models-dir", () -> testHome.resolve("no-models").toString());
        registry.add(ModelGate.ENFORCE, () -> "true");
        Runtime.getRuntime().addShutdownHook(new Thread(R2GateModelsServerTest::dropDatabase));
    }

    static void dropDatabase() {
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        } catch (Exception ignored) {
            // a throwaway database on a test server
        }
    }

    @AfterAll
    static void cleanUp() throws Exception {
        if (testHome != null && Files.exists(testHome)) {
            try (var all = Files.walk(testHome)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    /** A model in use: its files and hashes as pinned (by models.lock or pieces.json), and the card.md hash pieces.json pins. */
    record InUse(String model, String source, Map<String, String> files, String cardMd) {
    }

    static Map<String, InUse> inUse() throws Exception {
        Map<String, InUse> out = new TreeMap<>();
        String lock = System.getenv("SUCI_R2_MODELS_LOCK");
        if (lock != null && !lock.isBlank()) {
            ModelsLock l = ModelsLock.read(Path.of(lock));
            l.models().forEach((n, e) -> {
                Map<String, String> files = new TreeMap<>();
                e.files().forEach((f, h) -> files.put(f, h.sha256()));
                out.put(n, new InUse(n, "models.lock", files, e.card().map(ModelsLock.Card::sha256).orElse(null)));
            });
        }
        Path models = Path.of("../../models");
        if (Files.isDirectory(models)) {
            try (var dirs = Files.list(models)) {
                for (Path d : dirs.filter(p -> Files.isRegularFile(p.resolve("pieces.json"))).sorted().toList()) {
                    JsonNode pieces = JSON.readTree(Files.readAllBytes(d.resolve("pieces.json")));
                    Map<String, String> files = new TreeMap<>();
                    pieces.path("files").fields().forEachRemaining(f -> {
                        if (!f.getKey().equals("card.md") && !f.getKey().equals("LICENSE")) {
                            files.put(f.getKey(), f.getValue().path("sha256").asText());
                        }
                    });
                    String n = d.getFileName().toString();
                    InUse before = out.get(n);
                    if (before == null && shippedCard(n) == null) {
                        continue;                              // not in Release 2: see held()
                    }
                    if (before != null && !before.files().equals(files)) {
                        throw new AssertionError("models.lock and pieces.json pin different files for " + n);
                    }
                    out.put(n, new InUse(n, before == null ? "pieces.json" : "models.lock and pieces.json", files, pieces.at("/files/card.md/sha256").asText()));
                }
            }
        }
        // a card shipped with the server names a model the server may run: in use, and checked against models.lock when one is given
        for (var r : new org.springframework.core.io.support.PathMatchingResourcePatternResolver().getResources("classpath*:model-cards/*.json")) {
            String n = r.getFilename().substring(0, r.getFilename().length() - ".json".length());
            out.putIfAbsent(n, new InUse(n, "a shipped card only", null, null));
        }
        return out;
    }

    /**
     * The folders under {@code models/} that are not in Release 2 (not in the lock and no shipped card), each with the SHA-256 of its model files
     * ({@code .gguf} or {@code .onnx}).
     */
    static Map<String, List<String>> held(Set<String> inUse) throws Exception {
        Map<String, List<String>> out = new TreeMap<>();
        Path models = Path.of("../../models");
        if (Files.isDirectory(models)) {
            try (var dirs = Files.list(models)) {
                for (Path d : dirs.filter(p -> Files.isRegularFile(p.resolve("pieces.json"))).sorted().toList()) {
                    String n = d.getFileName().toString();
                    if (inUse.contains(n)) {
                        continue;
                    }
                    List<String> shas = new ArrayList<>();
                    JSON.readTree(Files.readAllBytes(d.resolve("pieces.json"))).path("files").fields().forEachRemaining(f -> {
                        if (f.getKey().endsWith(".gguf") || f.getKey().endsWith(".onnx")) {
                            shas.add(f.getValue().path("sha256").asText());
                        }
                    });
                    out.put(n, shas);
                }
            }
        }
        return out;
    }

    /** The card shipped with the server for a model, or null. */
    static JsonNode shippedCard(String model) throws Exception {
        try (InputStream in = R2GateModelsServerTest.class.getResourceAsStream("/model-cards/" + model + ".json")) {
            return in == null ? null : JSON.readTree(in);
        }
    }

    /** Where the card's lock entry differs from what is pinned, or null when it names the same files and hashes. */
    static String mismatch(JsonNode card, InUse m) {
        if (m.files() == null) {
            return "no models.lock or pieces.json pins it (give the lock with SUCI_R2_MODELS_LOCK)";
        }
        Map<String, String> named = new TreeMap<>();
        card.path("lockEntry").path("files").fields().forEachRemaining(f -> named.put(f.getKey(), f.getValue().path("sha256").asText()));
        if (!named.equals(m.files())) {
            return "the card names " + named.keySet() + " and " + m.source() + " pins " + m.files().keySet() + " with other hashes";
        }
        String cardMd = card.path("lockEntry").path("card").path("sha256").asText(null);
        if (m.cardMd() != null && !m.cardMd().equals(cardMd)) {
            return "card.md is " + m.cardMd() + " but the card names " + cardMd;
        }
        return null;
    }

    @Test
    void everyModelInUseHasAnApprovedCardWithASignedExamReportAndASwapIsRefused() throws Exception {
        CardFixture f = new CardFixture(mvc, url, user, pw, SECRET);
        String evidence = System.getenv("SUCI_R2_EXAM_EVIDENCE");
        List<Map<String, Object>> models = new ArrayList<>();
        String anyKind = null;
        for (InUse m : inUse().values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("model", m.model());
            row.put("pinnedBy", m.source());
            models.add(row);
            JsonNode doc = shippedCard(m.model());
            row.put("card", doc != null);
            if (doc == null) {
                continue;
            }
            String why = mismatch(doc, m);
            row.put("hashMatches", why == null);
            if (why != null) {
                row.put("mismatch", why);
            }
            String card = f.created("mv1", "{\"builtin\":\"" + m.model() + "\"}").get("cardId").asText();
            String cardSha = f.sql("SELECT card_sha256 FROM suci.model_cards WHERE model_card_id = ?::uuid", card);
            String kind = f.sql("SELECT kind FROM suci.model_cards WHERE model_card_id = ?::uuid", card);
            String modelSha = f.sql("SELECT model_sha256 FROM suci.model_cards WHERE model_card_id = ?::uuid", card);
            row.put("kind", kind);
            row.put("cardSha256", cardSha);
            row.put("modelSha256", modelSha);
            boolean answers = doc.path("usages").toString().contains(ModelGate.ANSWER);       // such a card needs the Librarian's exam (S14)
            Map<String, Object> exam = evidence == null || evidence.isBlank() ? fixture(card, cardSha, answers ? "ANSWER" : "SEARCH")
                    : evidence(Path.of(evidence), cardSha);
            row.put("exam", exam);
            if (Boolean.TRUE.equals(exam.get("verified")) && "PASSED".equals(exam.get("verdict"))) {
                attach(f, card, cardSha, exam);
                String change = f.body(f.propose("mv1", card, "approve")).get("changeId").asText();
                f.body(f.approve("mv2", change));
            }
            for (String k : List.of("canonical", "signature", "mlDsaPublic", "ed25519Public")) {
                exam.remove(k);                                // the part keeps what identifies the report, not its bytes
            }
            row.put("approved", "APPROVED".equals(f.sql("SELECT state FROM suci.model_cards WHERE model_card_id = ?::uuid", card)));
            row.put("gateOpen", (answers ? gate.card(kind, modelSha, ModelGate.ANSWER) : gate.card(kind, modelSha)).isPresent());
            anyKind = kind;
        }
        assertTrue(gate.enforcing(), "the gate is on");
        List<Map<String, Object>> heldModels = new ArrayList<>();
        for (var h : held(inUse().keySet()).entrySet()) {
            assertFalse(h.getValue().isEmpty(), h.getKey() + " pins no model file");
            for (String sha : h.getValue()) {
                for (String k : List.of("LLM", "EMBED", "EXTRACT_T2")) {
                    assertThrows(ModelHeld.class, () -> gate.require(k, sha, h.getKey()), h.getKey() + " as " + k);
                }
                heldModels.add(Map.of("model", h.getKey(), "modelSha256", sha, "status", "not in Release 2: held", "refused", true));
            }
        }
        Map<String, Object> swap = new LinkedHashMap<>();
        String swapped = Hashes.sha256("a model put in place of the approved one");
        String kind = anyKind == null ? "EMBED" : anyKind;
        ModelHeld held = assertThrows(ModelHeld.class, () -> gate.require(kind, swapped, "The swapped model"));
        swap.put("kind", kind);
        swap.put("modelSha256", swapped);
        swap.put("refused", true);
        swap.put("sentence", held.getMessage());
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("models", models);
        part.put("held", heldModels);
        part.put("swap", swap);
        part.put("evidence", evidence == null || evidence.isBlank() ? "fixtures made by the test (refused by the gate)" : evidence);
        GateParts.write(GateParts.dir(), "models", part);

        for (String shipped : List.of("multilingual-e5-small", "gliner_medium-v2.1")) {
            assertTrue(models.stream().anyMatch(r -> shipped.equals(r.get("model")) && Boolean.TRUE.equals(r.get("card"))), shipped + " has a card: " + models);
        }
        for (Map<String, Object> r : models) {
            if (Boolean.TRUE.equals(r.get("card")) && (evidence == null || evidence.isBlank())) {
                if (!"a shipped card only".equals(r.get("pinnedBy"))) {
                    assertEquals(true, r.get("hashMatches"), String.valueOf(r));
                }
                assertEquals(true, r.get("approved"), String.valueOf(r));
                assertEquals(true, r.get("gateOpen"), String.valueOf(r));
            }
        }
    }

    /** A report made and signed here for the card, so the approval path runs in every build; marked as a fixture, which the gate refuses. */
    static Map<String, Object> fixture(String card, String cardSha, String examKind) {
        SigningKey key = SigningKey.generate();
        Map<String, Object> body = new TreeMap<>();
        body.put("format", "suci-library-exam/1");
        body.put("exam", Map.of("id", "r2-gate-fixture", "version", "1", "kind", examKind, "sha256", "e".repeat(64)));
        body.put("corpus", Map.of("sha256", "f".repeat(64), "files", 0));
        body.put("modelCard", Map.of("id", card, "sha256", cardSha));
        body.put("verdict", "PASSED");
        body.put("fixture", true);
        ExamReport r = ExamReport.of(withReportFields(body));
        byte[] sig = r.sign(key).signature();
        Map<String, Object> m = check(r.canonical(), sig, key.publicKeys());
        m.put("fixture", true);
        return m;
    }

    private static Map<String, Object> withReportFields(Map<String, Object> body) {
        body.put("subject", "a fixture");
        body.put("thresholds", List.of());
        body.put("scores", Map.of());
        body.put("failures", List.of());
        return body;
    }

    /** The PASSED report for this card in the evidence folder, its signature checked; or why there is none. */
    static Map<String, Object> evidence(Path dir, String cardSha) throws Exception {
        if (!Files.isDirectory(dir)) {
            return new LinkedHashMap<>(Map.of("verified", false, "why", "there is no evidence folder " + dir));
        }
        List<Path> reports;
        try (var all = Files.walk(dir)) {
            reports = all.filter(p -> p.getFileName().toString().equals("report.json")).sorted().toList();
        }
        Map<String, Object> last = new LinkedHashMap<>(Map.of("verified", false, "why", "no exam report in " + dir + " names the card " + cardSha));
        for (Path p : reports) {
            Path sigFile = p.resolveSibling("report.sig.json");
            String canonical = Files.readString(p, StandardCharsets.UTF_8);
            JsonNode report = JSON.readTree(canonical);
            if (!cardSha.equals(report.path("modelCard").path("sha256").asText()) || !Files.isRegularFile(sigFile)) {
                continue;
            }
            JsonNode sig = JSON.readTree(Files.readString(sigFile, StandardCharsets.UTF_8));
            Base64.Decoder b64 = Base64.getDecoder();
            SigningKey.PublicKeys keys = new SigningKey.PublicKeys(sig.path("keyId").asText(), b64.decode(sig.path("mlDsaPublic").asText()),
                    b64.decode(sig.path("ed25519Public").asText()));
            Map<String, Object> m = check(canonical, b64.decode(sig.path("signature").asText()), keys);
            m.put("report", p.toString());
            m.put("fixture", report.path("fixture").asBoolean(false));
            last = m;
            if (Boolean.TRUE.equals(m.get("verified")) && "PASSED".equals(m.get("verdict"))) {
                return m;
            }
        }
        return last;
    }

    /** What the gate records of a report: whether its signature verifies with the exam's purpose and its key id, and its verdict. */
    static Map<String, Object> check(String canonical, byte[] signature, SigningKey.PublicKeys keys) {
        Map<String, Object> m = new LinkedHashMap<>();
        boolean idOk = SigningKey.keyIdOf(keys.mlDsa(), keys.ed25519()).equals(keys.keyId());
        boolean ok = idOk && ExamReport.verify(keys, canonical, signature);
        JsonNode report;
        try {
            report = JSON.readTree(canonical);
        } catch (Exception e) {
            return new LinkedHashMap<>(Map.of("verified", false, "why", "the report is not JSON"));
        }
        m.put("verified", ok);
        if (!ok) {
            m.put("why", "its signature does not verify with its key");
        }
        m.put("verdict", report.path("verdict").asText());
        m.put("examId", report.path("exam").path("id").asText());
        m.put("examVersion", report.path("exam").path("version").asText("1"));
        m.put("examKind", report.path("exam").path("kind").asText());
        m.put("examSha256", report.path("exam").path("sha256").asText());
        m.put("corpusSha256", report.path("corpus").path("sha256").asText());
        m.put("reportSha256", Hashes.sha256(canonical));
        m.put("keyId", keys.keyId());
        m.put("canonical", canonical);
        m.put("signature", Base64.getEncoder().encodeToString(signature));
        m.put("mlDsaPublic", Base64.getEncoder().encodeToString(keys.mlDsa()));
        m.put("ed25519Public", Base64.getEncoder().encodeToString(keys.ed25519()));
        return m;
    }

    /** The report as the exam harness records a finished run, against the card in this database; its key beside it. */
    static void attach(CardFixture f, String card, String cardSha, Map<String, Object> exam) throws Exception {
        Base64.Decoder b64 = Base64.getDecoder();
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO suci.signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) "
                    + "VALUES (?, 'r2-gate', ?, ?, 'LOCAL') ON CONFLICT DO NOTHING")) {
                ps.setString(1, (String) exam.get("keyId"));
                ps.setBytes(2, b64.decode((String) exam.get("mlDsaPublic")));
                ps.setBytes(3, b64.decode((String) exam.get("ed25519Public")));
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO suci.exam_runs (exam_id, exam_version, exam_kind, exam_sha256, corpus_sha256, "
                    + "model_card_id, model_card_sha256, state, started_by, started_at, finished_at, report, report_sha256, signature, signing_key_id) "
                    + "VALUES (?, ?, ?, ?, ?, ?::uuid, ?, 'PASSED', 'mv1', now(), now(), ?::jsonb, ?, ?, ?)")) {
                int i = 1;
                ps.setString(i++, (String) exam.get("examId"));
                ps.setString(i++, (String) exam.get("examVersion"));
                ps.setString(i++, (String) exam.get("examKind"));
                ps.setString(i++, (String) exam.get("examSha256"));
                ps.setString(i++, (String) exam.get("corpusSha256"));
                ps.setString(i++, card);
                ps.setString(i++, cardSha);
                ps.setString(i++, (String) exam.get("canonical"));
                ps.setString(i++, (String) exam.get("reportSha256"));
                ps.setBytes(i++, b64.decode((String) exam.get("signature")));
                ps.setString(i, (String) exam.get("keyId"));
                ps.executeUpdate();
            }
        }
    }
}
