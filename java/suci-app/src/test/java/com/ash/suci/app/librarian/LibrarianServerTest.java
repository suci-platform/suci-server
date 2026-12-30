// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.librarian;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.Tokens;
import com.ash.suci.llm.LlmGateway.Purpose;
import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.store.LlmBudgets;
import com.ash.suci.llm.store.LlmPolicies;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgPeople;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.shelves.NodeScope;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.TypeExpander;
import com.ash.suci.shelves.Viewer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The Librarian end to end (S14 §1 to §3, §6), against PostgreSQL and the stub provider only (no network, no model). The stub answers one
 * sentence quoting passage 1 and one sentence citing nothing, which the quote check must drop.
 *
 * <p>The Bank holds Policy (its ANSWER policy on) and Ops (off); the Vault holds Secret. The Shelf "Exposures", homed at the Bank, holds
 * Policy and Secret; "Operations" holds Ops. Rita reads the Bank; Vic reads the Vault only; Rita's agent reads the Bank. Cara curates both.
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
@ExtendWith(OutputCaptureExtension.class)
class LibrarianServerTest {

    static final String SECRET = "test-token-secret-0123456789abcdef-librarian";
    static final String DIGEST = "c".repeat(64);
    static final String BANK = "o=Bank", RISK = "ou=Risk,o=Bank", CREDIT = "ou=Credit,ou=Risk,o=Bank", POLICY = "cn=Policy,ou=Credit,ou=Risk,o=Bank";
    static final String OPSW = "ou=Ops,o=Bank", DESK = "ou=Desk,ou=Ops,o=Bank", OPS = "cn=Runbook,ou=Desk,ou=Ops,o=Bank";
    static final String VAULT = "o=Vault", BOX = "ou=Box,o=Vault", SAFE = "ou=Safe,ou=Box,o=Vault", SECRET_V = "cn=Secret,ou=Safe,ou=Box,o=Vault";
    /** Words of the passages and questions that must never reach a log line or the audit log. */
    static final String CANARY = "PELICANCANARY", QCANARY = "Marmalade";
    static final String QUESTION = "What must large exposures not exceed " + QCANARY + "?";
    static String admin, name, url, user, pw;
    static java.nio.file.Path home;
    static UUID exposures, operations;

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
        name = "suci_lib_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        try (HikariDataSource seed = Database.open(new SuciConfig.Database(url, user, pw, 2), "seed")) {
            PgDirectory dir = new PgDirectory(seed);
            dir.add(CallNumber.parse(BANK), NodeType.LIBRARY, "Bank");
            dir.add(CallNumber.parse(RISK), NodeType.WING, "Risk");
            dir.add(CallNumber.parse(CREDIT), NodeType.STACK, "Credit");
            dir.add(CallNumber.parse(POLICY), NodeType.VOLUME, "Policy");
            dir.add(CallNumber.parse(OPSW), NodeType.WING, "Ops");
            dir.add(CallNumber.parse(DESK), NodeType.STACK, "Desk");
            dir.add(CallNumber.parse(OPS), NodeType.VOLUME, "Runbook");
            dir.add(CallNumber.parse(VAULT), NodeType.LIBRARY, "Vault");
            dir.add(CallNumber.parse(BOX), NodeType.WING, "Box");
            dir.add(CallNumber.parse(SAFE), NodeType.STACK, "Safe");
            dir.add(CallNumber.parse(SECRET_V), NodeType.VOLUME, "Secret");
            PgAccessControl ac = new PgAccessControl(seed);
            Instant before = Instant.now().minusSeconds(60);
            for (String p : List.of("cara", "rita", "vic", "m1", "c1")) {
                ac.addPrincipal(p, PrincipalKind.USER, p);
            }
            ac.assignRole("cara", "curator", CallNumber.parse(BANK), before, "setup");
            ac.assignRole("cara", "curator", CallNumber.parse(VAULT), before, "setup");
            ac.assignRole("rita", "reader", CallNumber.parse(BANK), before, "setup");
            ac.assignRole("vic", "reader", CallNumber.parse(VAULT), before, "setup");
            new PgPeople(seed).add("rita-bot", "AGENT", "Rita's assistant", null, "rita");
            ac.assignRole("rita-bot", "reader", CallNumber.parse(BANK), before, "setup");
            try (Connection c = seed.getConnection(); Statement st = c.createStatement()) {
                // an APPROVED card that lets the stub's digest answer questions, as an approved model.card.approve would leave it
                st.execute("INSERT INTO admin_changes (change_id, kind, payload, proposed_by, reason) VALUES ('00000000-0000-4000-8000-0000000000c1', "
                        + "'model.card.approve', '{}', 'm1', 'test')");
                st.execute("INSERT INTO model_cards (model, version, kind, lock_entry, lock_entry_sha256, model_sha256, intended_use, out_of_scope_use, "
                        + "limits, training_data, risk_tier, owner, monitoring, human_oversight, card, card_sha256, created_by, languages, usages, state, "
                        + "proposed_by, proposed_at, approved_by, approved_at, approve_change_id) VALUES ('stub-model', 1, 'LLM', '{}', repeat('a', 64), '"
                        + DIGEST + "', 'i', 'o', 'l', 't', 'LOW', 'm1', 'm', 'h', '{}', repeat('b', 64), 'm1', ARRAY['en'], ARRAY['ANSWER'], 'APPROVED', "
                        + "'m1', now(), 'c1', now(), '00000000-0000-4000-8000-0000000000c1')");
                c.setAutoCommit(false);
                LlmPolicies.set(c, CallNumber.parse(RISK), new LlmPolicies.Policy(true, Residency.LOCAL, false, false), "setup", null, Purpose.ANSWER);
                LlmBudgets.set(c, null, "DAY", 10_000_000L, null, null, false, "setup", null, Purpose.ANSWER);
                c.commit();
            }
        }
        registry.add("suci.node.id", () -> "librarian-1");
        registry.add("suci.node.address", () -> "http://localhost:19514");
        registry.add("suci.database.url", () -> url);
        registry.add("suci.database.user", () -> user);
        registry.add("suci.database.password", () -> pw);
        registry.add("suci.database.pool-size", () -> "8");
        java.nio.file.Path base = java.nio.file.Path.of(System.getProperty("user.home"), "suci-bench-scratch", "tmp");
        java.nio.file.Files.createDirectories(base);
        home = java.nio.file.Files.createTempDirectory(base, "suci-lib-home");
        registry.add("suci.home", home::toString);
        registry.add("suci.lake.root", () -> home.resolve("lake").toString());
        registry.add("suci.editions.max-bytes", () -> "1048576");
        registry.add("suci.cluster.heartbeat-seconds", () -> "1");
        registry.add("suci.cluster.lease-seconds", () -> "3");
        registry.add("suci.auth.token-secret", () -> SECRET);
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

    @AfterAll
    static void cleanUp() throws Exception {
        if (home != null && java.nio.file.Files.exists(home)) {
            try (var all = java.nio.file.Files.walk(home)) {
                for (var f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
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

    // ---------------------------------------------------------------------------------------------------------------------------- world

    static String doc(String title, String body) {
        return "---\ntitle: " + title + "\n---\n# " + title + "\n\n" + body + "\n";
    }

    synchronized void world() throws Exception {
        if (exposures != null) {
            return;
        }
        publish(POLICY, doc("Policy", "Large exposures must not exceed EUR 250m for any single counterparty group, says " + CANARY + "."));
        publish(OPS, doc("Runbook", "Large exposures are reported by the desk every morning before the market opens."));
        publish(SECRET_V, doc("Secret", "Large exposures to the sovereign are secret and must not exceed EUR 900m."));
        NodeScope all = NodeScope.of(List.of(CallNumber.parse(BANK), CallNumber.parse(VAULT)), List.of());
        Viewer cara = Viewer.person("cara", all, all, false, (perm, node) -> true);
        PgShelves shelves = new PgShelves(ds, "librarian-1", TypeExpander.NONE);
        exposures = shelves.create(cara, new PgShelves.Draft("SHELF", CallNumber.parse(BANK), "Exposures", "Limits", "STATIC", null, null)).id();
        shelves.addMembers(cara, exposures, List.of(new PgShelves.MemberSpec(CallNumber.parse(POLICY), "INCLUDE", null),
                new PgShelves.MemberSpec(CallNumber.parse(SECRET_V), "INCLUDE", null)));
        operations = shelves.create(cara, new PgShelves.Draft("SHELF", CallNumber.parse(BANK), "Operations", null, "STATIC", null, null)).id();
        shelves.addMembers(cara, operations, List.of(new PgShelves.MemberSpec(CallNumber.parse(OPS), "INCLUDE", null)));
    }

    void publish(String volume, String text) throws Exception {
        JsonNode out = json.readTree(mvc.perform(post("/api/v1/editions").param("volume", volume).param("fileName", "doc.md")
                .header("Authorization", bearer("cara")).contentType(MediaType.parseMediaType("text/markdown")).content(text))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        String acq = out.path("acquisition").path("acquisitionId").asText();
        String state = null;
        for (int i = 0; i < 400 && (state == null || "RUNNING".equals(state)); i++) {
            if (i > 0) {
                Thread.sleep(50);
            }
            state = json.readTree(mvc.perform(get("/api/v1/acquisitions/" + acq).header("Authorization", bearer("cara"))).andReturn().getResponse()
                    .getContentAsString()).path("state").asText();
        }
        if (!"DONE".equals(state)) {
            throw new AssertionError("acquisition " + acq + " is " + state);
        }
    }

    static String bearer(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(7200), SECRET.getBytes(StandardCharsets.UTF_8));
    }

    record Answer(int status, JsonNode body) {
    }

    Answer ask(String who, Object shelf, String question, String askKey) throws Exception {
        ObjectNode body = json.createObjectNode().put("question", question).put("askKey", askKey);
        var r = mvc.perform(post("/api/v1/reading-rooms/" + shelf + "/ask").header("Authorization", bearer(who)).contentType(MediaType.APPLICATION_JSON)
                .content(body.toString())).andReturn().getResponse();
        String text = r.getContentAsString();
        return new Answer(r.getStatus(), text.isBlank() ? json.createObjectNode() : json.readTree(text));
    }

    Answer call(String who, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req) throws Exception {
        var r = mvc.perform(req.header("Authorization", bearer(who))).andReturn().getResponse();
        String text = r.getContentAsString();
        return new Answer(r.getStatus(), text.isBlank() ? json.createObjectNode() : json.readTree(text));
    }

    static String key() {
        return "k-" + UUID.randomUUID();
    }

    List<String> sql(String query) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(query)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        }
    }

    void exec(String statement) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(statement);
        }
    }

    // ---------------------------------------------------------------------------------------------------------------------------- tests

    @Test
    void anAnswerKeepsOnlyTheSentencesWhoseQuotesAreInThePassages() throws Exception {
        world();
        Answer a = ask("rita", exposures, QUESTION, key());
        assertEquals(200, a.status(), a.body().toString());
        assertEquals("ANSWERED", a.body().path("result").asText(), a.body().toString());
        assertEquals(1, a.body().path("sentences").size(), "the stub's uncited sentence is dropped");
        assertEquals(1, a.body().path("dropped").asInt());
        JsonNode cite = a.body().path("sentences").get(0).path("cites").get(0);
        assertTrue(cite.path("quote").asText().length() >= 20);
        assertTrue(cite.path("span").asText().startsWith("char="));
        JsonNode passages = a.body().path("passages");
        assertTrue(passages.size() >= 1);
        for (JsonNode p : passages) {
            assertFalse(p.path("volume").asText().equals(SECRET_V), "a member Rita cannot see is never a passage");
            assertTrue(p.has("cardId") && p.has("title") && p.has("used") && p.has("injectionSuspect") && p.has("via") && p.has("chunk"));
        }
        assertEquals(cite.path("cardId").asText(), passages.get(0).path("cardId").asText(), "cite p=1 is passage rank 1");
        assertTrue(a.body().has("validAt") && a.body().has("knownAt"));
        String id = a.body().path("answerId").asText();
        assertEquals(List.of("ANSWERED"), sql("SELECT result FROM librarian_answers WHERE answer_id = '" + id + "'"));
        assertEquals(List.of(id), sql("SELECT answer_id::text FROM llm_calls WHERE call_id = (SELECT call_id FROM librarian_answers WHERE answer_id = '"
                + id + "')"));
        assertEquals(List.of("t"), sql("SELECT (question_enc IS NOT NULL AND response_enc IS NOT NULL AND key_enc IS NOT NULL AND model_card_id IS NOT NULL)::text "
                + "FROM librarian_answers WHERE answer_id = '" + id + "'").stream().map(s -> s.substring(0, 1)).toList());
        assertEquals(List.of("ALLOWED"), sql("SELECT outcome FROM audit_log WHERE action = 'librarian.ask' AND target = '" + id + "'"));
        assertEquals(List.of("librarian"), sql("SELECT DISTINCT detail->>'via' FROM audit_log WHERE action = 'search.query' AND principal_id = 'rita' "
                + "AND detail->>'via' = 'librarian'"));

        Answer again = ask("rita", exposures, QUESTION, "same-key-1");
        Answer retry = ask("rita", exposures, QUESTION, "same-key-1");
        assertEquals(again.body().path("answerId"), retry.body().path("answerId"), "a retry with the same askKey gets the recorded answer");
        assertEquals(again.body().path("sentences"), retry.body().path("sentences"));
        Answer clash = ask("rita", exposures, "Who reviews large exposures?", "same-key-1");
        assertEquals(409, clash.status());
        assertEquals("This askKey was already used for another question.", clash.body().path("detail").asText());

        Answer read = call("rita", get("/api/v1/reading-rooms/answers/" + id));
        assertEquals(200, read.status());
        assertEquals(a.body().path("sentences"), read.body().path("sentences"), "re-read from the sealed record");
        assertEquals(404, call("vic", get("/api/v1/reading-rooms/answers/" + id)).status(), "another reader's answer is not theirs");
        Answer mine = call("rita", get("/api/v1/reading-rooms/answers"));
        assertTrue(mine.body().path("answers").toString().contains(id));
    }

    @Test
    void noHitIsTheFixedRefusalAndNoModelCall() throws Exception {
        world();
        String calls = sql("SELECT count(*) FROM llm_calls").getFirst();
        Answer a = ask("rita", exposures, "zebra quasar xylophone", key());
        assertEquals(200, a.status());
        assertEquals("NO_SUPPORT", a.body().path("result").asText());
        assertEquals(Librarian.REFUSAL, a.body().path("message").asText());
        assertEquals(0, a.body().path("sentences").size());
        assertEquals(calls, sql("SELECT count(*) FROM llm_calls").getFirst(), "nothing to read, nothing sent");
        assertEquals(List.of("ALLOWED"), sql("SELECT outcome FROM audit_log WHERE action = 'librarian.ask' AND target = '"
                + a.body().path("answerId").asText() + "'"));
    }

    @Test
    void passagesWhosePolicyIsOffAreListedButNotSentAndTheAnswerIsPolicy() throws Exception {
        world();
        String calls = sql("SELECT count(*) FROM llm_calls").getFirst();
        Answer a = ask("rita", operations, "large exposures reported", key());
        assertEquals(200, a.status());
        assertEquals("POLICY", a.body().path("result").asText(), a.body().toString());
        assertTrue(a.body().path("passages").size() >= 1);
        a.body().path("passages").forEach(p -> assertFalse(p.path("used").asBoolean(), "Ops has no ANSWER policy"));
        assertEquals(calls, sql("SELECT count(*) FROM llm_calls").getFirst());
        assertEquals(List.of("DENIED"), sql("SELECT outcome FROM audit_log WHERE action = 'librarian.ask' AND target = '"
                + a.body().path("answerId").asText() + "'"));
    }

    @Test
    void anInstallationBudgetSpentIsOverBudgetWithItsResetTime() throws Exception {
        world();
        try {
            setRoot(10L);
            Answer a = ask("rita", exposures, QUESTION, key());
            assertEquals(200, a.status());
            assertEquals("OVER_BUDGET", a.body().path("result").asText(), a.body().toString());
            assertTrue(a.body().has("retryAt"));
            assertEquals(List.of("DENIED"), sql("SELECT outcome FROM audit_log WHERE action = 'librarian.ask' AND target = '"
                    + a.body().path("answerId").asText() + "'"));
            setRoot(null);
            Answer none = ask("rita", exposures, QUESTION, key());
            assertEquals("POLICY", none.body().path("result").asText(), "with no installation budget the Librarian does not run");
        } finally {
            setRoot(10_000_000L);
        }
    }

    void setRoot(Long tokens) throws Exception {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            LlmBudgets.set(c, null, "DAY", tokens, null, null, tokens == null, "test", null, Purpose.ANSWER);
            c.commit();
        }
    }

    @Test
    void aReplayOfAnAnswerIsTheSame() throws Exception {
        world();
        Answer a = ask("rita", exposures, QUESTION, key());
        assertEquals("ANSWERED", a.body().path("result").asText(), a.body().toString());
        String id = a.body().path("answerId").asText();
        Answer r = call("rita", post("/api/v1/reading-rooms/answers/" + id + "/replay"));
        assertEquals(200, r.status(), r.body().toString());
        assertEquals("SAME", r.body().path("replay").asText(), r.body().toString());
        assertTrue(r.body().path("requestSha256Matches").asBoolean(), "the prompt rebuilt from the record is the one sent");
        assertFalse(r.body().path("retrievalDrift").asBoolean());
        assertEquals(404, call("vic", post("/api/v1/reading-rooms/answers/" + id + "/replay")).status(), "only the asker replays");
        assertEquals(List.of(id), sql("SELECT DISTINCT a.answer_id::text FROM llm_calls c JOIN librarian_answers a ON a.call_id = c.replayed_from "
                + "WHERE a.answer_id = '" + id + "'"));
    }

    @Test
    void anAgentIsRefusedAsAHiddenShelfIs() throws Exception {
        world();
        UUID missing = UUID.randomUUID();
        Answer agent = ask("rita-bot", exposures, QUESTION, key());
        Answer absent = ask("rita-bot", missing, QUESTION, key());
        assertEquals(404, agent.status());
        assertEquals("There is no shelf " + exposures + ".", agent.body().path("detail").asText());
        assertEquals(absent.body().path("detail").asText().replace(missing.toString(), exposures.toString()), agent.body().path("detail").asText());
        assertEquals(List.of("0"), sql("SELECT count(*) FROM librarian_answers WHERE principal = 'rita-bot'"));
        assertTrue(sql("SELECT DISTINCT outcome FROM audit_log WHERE action = 'librarian.ask' AND principal_id = 'rita-bot'").equals(List.of("DENIED")));
        assertEquals(List.of("0"), sql("SELECT count(*) FROM audit_log WHERE action = 'search.query' AND principal_id = 'rita-bot'"), "refused before any search");
        assertEquals(0, call("rita-bot", get("/api/v1/reading-rooms")).body().path("rooms").size());
    }

    @Test
    void aShelfTheReaderCannotSeeIsTheOne404() throws Exception {
        world();
        UUID missing = UUID.randomUUID();
        Answer hidden = ask("vic", exposures, QUESTION, key());
        Answer absent = ask("vic", missing, QUESTION, key());
        assertEquals(404, hidden.status());
        assertEquals(404, absent.status());
        assertEquals(absent.body().path("detail").asText().replace(missing.toString(), exposures.toString()), hidden.body().path("detail").asText());
        assertEquals(absent.body().path("code").asText(), hidden.body().path("code").asText());
        assertEquals(404, ask("rita", "not-a-shelf", QUESTION, key()).status());
        List<String> rooms = new ArrayList<>();
        call("rita", get("/api/v1/reading-rooms")).body().path("rooms").forEach(r -> rooms.add(r.path("shelfId").asText()));
        assertTrue(rooms.contains(exposures.toString()));
        List<String> vics = new ArrayList<>();
        call("vic", get("/api/v1/reading-rooms")).body().path("rooms").forEach(r -> vics.add(r.path("shelfId").asText()));
        assertFalse(vics.contains(exposures.toString()));
        JsonNode first = call("rita", get("/api/v1/reading-rooms")).body().path("rooms").get(0);
        assertTrue(first.has("shelfId") && first.has("name") && first.has("description") && first.has("home"));
    }

    @Test
    void getOnAskIs405AndABadBodyIs400() throws Exception {
        world();
        assertEquals(405, call("rita", get("/api/v1/reading-rooms/" + exposures + "/ask")).status());
        var r = mvc.perform(post("/api/v1/reading-rooms/" + exposures + "/ask").header("Authorization", bearer("rita"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"question\":\"x\",\"askKey\":\"k\",\"extra\":1}")).andReturn().getResponse();
        assertEquals(400, r.getStatus());
        assertEquals(400, ask("rita", exposures, "", key()).status());
        assertEquals(400, ask("rita", exposures, "x".repeat(1001), key()).status());
    }

    @Test
    void neitherTheQuestionNorAPassageReachesALogLineOrTheAuditLog(CapturedOutput output) throws Exception {
        world();
        Answer a = ask("rita", exposures, QUESTION, key());
        assertEquals("ANSWERED", a.body().path("result").asText(), a.body().toString());
        assertTrue(a.body().toString().contains(CANARY), "the passage is in the reader's own answer");
        ask("rita", operations, "large exposures reported " + QCANARY, key());
        ask("vic", exposures, QUESTION, key());
        call("rita", post("/api/v1/reading-rooms/answers/" + a.body().path("answerId").asText() + "/replay"));
        for (String bad : List.of(CANARY, QCANARY, "Large exposures must not exceed", "large exposures not exceed")) {
            assertFalse(output.getAll().contains(bad), "a log line carries " + bad);
            assertEquals(List.of("0"), sql("SELECT count(*) FROM audit_log WHERE detail::text ILIKE '%" + bad + "%' OR target ILIKE '%" + bad + "%'"), bad);
        }
        assertEquals(List.of("0"), sql("SELECT count(*) FROM llm_calls WHERE answer_id IS NOT NULL AND (prompt_text IS NOT NULL OR response_text IS NOT NULL)"));
        assertNotEquals(List.of("0"), sql("SELECT count(*) FROM audit_log WHERE action = 'librarian.ask' AND detail->>'questionMac' IS NOT NULL"));
        for (String outcome : sql("SELECT DISTINCT outcome FROM audit_log WHERE action LIKE 'librarian.%'")) {
            assertTrue(List.of("ALLOWED", "DENIED", "FAILED").contains(outcome), outcome);
        }
    }

    @Test
    void aReplayAfterTheLibrarianIsTurnedOffSendsNothing() throws Exception {
        world();
        Answer a = ask("rita", exposures, QUESTION, key());
        assertEquals("ANSWERED", a.body().path("result").asText(), a.body().toString());
        String id = a.body().path("answerId").asText();
        String calls = sql("SELECT count(*) FROM llm_calls").getFirst();
        try {
            answerPolicy(false);
            Answer r = call("rita", post("/api/v1/reading-rooms/answers/" + id + "/replay"));
            assertEquals(200, r.status());
            assertEquals("CANNOT_REPLAY", r.body().path("replay").asText(), r.body().toString());
            assertEquals(Librarian.POLICY_OFF, r.body().path("message").asText());
            assertEquals(calls, sql("SELECT count(*) FROM llm_calls").getFirst(), "turning it off applies at once (Fable B2)");
            assertEquals(List.of("DENIED"), sql("SELECT outcome FROM audit_log WHERE action = 'librarian.answer.replay' AND target = '" + id + "'"));
        } finally {
            answerPolicy(true);
        }
    }

    /** S14 §7: without an APPROVED card that lists ANSWER for the running model's digest, ask is refused and nothing is sent. */
    @Test
    void withoutAnApprovedCardAskIsRefused() throws Exception {
        world();
        String calls = sql("SELECT count(*) FROM llm_calls").getFirst();
        try {
            exec("UPDATE model_cards SET state = 'RETIRED', retired_by = 'c1', retired_at = now() WHERE model = 'stub-model' AND state = 'APPROVED'");
            Answer a = ask("rita", exposures, QUESTION, key());
            assertEquals(200, a.status(), a.body().toString());
            assertEquals("POLICY", a.body().path("result").asText(), a.body().toString());
            assertEquals("No APPROVED model card lets the Librarian's model answer questions.", a.body().path("message").asText());
            assertEquals(0, a.body().path("sentences").size());
            assertEquals(calls, sql("SELECT count(*) FROM llm_calls").getFirst(), "nothing sent to the model");
        } finally {
            // a retired card never comes back, so the next version is approved for the tests that follow
            exec("INSERT INTO model_cards (model, version, kind, lock_entry, lock_entry_sha256, model_sha256, intended_use, out_of_scope_use, "
                    + "limits, training_data, risk_tier, owner, monitoring, human_oversight, card, card_sha256, created_by, languages, usages, state, "
                    + "proposed_by, proposed_at, approved_by, approved_at, approve_change_id) SELECT model, version + 1, kind, lock_entry, "
                    + "lock_entry_sha256, model_sha256, intended_use, out_of_scope_use, limits, training_data, risk_tier, owner, monitoring, "
                    + "human_oversight, card, repeat('9', 64), created_by, languages, usages, 'APPROVED', proposed_by, now(), approved_by, now(), "
                    + "approve_change_id FROM model_cards WHERE model = 'stub-model' AND version = 1");
        }
    }

    void answerPolicy(boolean on) throws Exception {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            LlmPolicies.set(c, CallNumber.parse(RISK), on ? new LlmPolicies.Policy(true, Residency.LOCAL, false, false) : LlmPolicies.Policy.OFF, "test",
                    null, Purpose.ANSWER);
            c.commit();
        }
    }

    @Test
    void theLibrariansSearchIsAuditedByTheQuestionsMacNeverItsHash() throws Exception {
        world();
        String question = "What must large exposures not exceed, asked once?";
        Answer a = ask("rita", exposures, question, key());
        assertEquals("ANSWERED", a.body().path("result").asText(), a.body().toString());
        String mac = sql("SELECT question_mac FROM librarian_answers WHERE answer_id = '" + a.body().path("answerId").asText() + "'").getFirst();
        String sha = com.ash.suci.llm.Hashes.sha256(question);
        assertEquals(List.of("0"), sql("SELECT count(*) FROM audit_log WHERE target ILIKE '%" + sha + "%' OR detail::text ILIKE '%" + sha + "%'"),
                "no audit line keeps the question's plain SHA-256 (Fable B1)");
        assertEquals(List.of("mac:" + mac), sql("SELECT DISTINCT target FROM audit_log WHERE action = 'search.query' AND principal_id = 'rita' "
                + "AND target = 'mac:" + mac + "'"));
    }
}
