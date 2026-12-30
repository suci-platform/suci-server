// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.ash.suci.app.search.ChunkIndexSweeper;
import com.ash.suci.app.search.EmbedPolicies;
import com.ash.suci.app.search.EmbedStatus;
import com.ash.suci.app.search.EmbedderRegistry;
import com.ash.suci.app.search.FakeEmbeddingsServer;
import com.ash.suci.app.search.FakeEmbeddingsServer.Step;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.embed.hosted.Canary;
import com.ash.suci.embed.hosted.HostedIdentity;
import com.ash.suci.llm.FakeMessagesServer;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgVectors;
import com.fasterxml.jackson.databind.JsonNode;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Leakage v9, the {@code embedding} and {@code routes} families (S15 §7), through the real server: a hosted model in use at
 * {@link FakeEmbeddingsServer} on the loopback address, declared {@code bank-cloud}; the Anthropic Messages API configured beside the local
 * stub at {@link FakeMessagesServer}; and a second embeddings server that nothing is configured to reach, where a 307 points. Both fakes record
 * every request, so each probe reads exactly what would have left the host.
 *
 * <p>The Directory: the Bank's Risk Wing holds Out (policy {@code bank-cloud}: its clear passages may go), In (no policy: {@code local}),
 * Narrow (policy {@code bank-cloud}, narrowed by a probe) and Den (policy {@code bank-cloud}, denied to both readers); the Vault is a Library
 * nobody but the curator and the installation's administrator reads, its Box Wing under {@code bank-cloud}. Rita reads the Bank but Den; Rolf
 * the Bank but Den and In (another scope); Mona is an administrator of the Bank only (so {@code llm.manage} there, and she cannot see the Vault);
 * Root administers the whole installation. Documents hold no digit, so a digit in a request is an id, a count or a path.
 *
 * <p>By S15 review L6 the title and headings of an Edition that policy lets out are part of its passages' text and travel with them, or the
 * Volume's name when there is no title (LIMITS says so); the probes forbid the title and the Volume's name of an Edition kept inside.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(V9Plants.Beans.class)
@ExtendWith({LeakageV9Recorder.class, OutputCaptureExtension.class})
@V9(family = "embedding")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.annotation.DirtiesContext
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LeakageV9HostedServerTest {

    static final V8Fixture F = new V8Fixture("test-token-secret-0123456789abcdef-leakv9-hosted");
    static final String NODE = "leakv9-hosted";
    static final String EMBED_KEY = "sk-embed-leakv9-5f1c0e2a9b";
    static final String LLM_KEY = "sk-ant-leakv9-7d3a61c4e8";
    static final int DIMS = 128;
    static final String MODEL = "fake-embed-v9";
    static final String IDENTITY = "{\"kind\":\"hosted\",\"protocol\":\"openai-embeddings/1\",\"family\":\"fake\",\"model\":\"fake-embed-v9\",\"revision\":\"1\","
            + "\"dimensions\":128,\"maxInputChars\":4000}";
    static final String CLAUDE = "claude-sonnet-4-6";

    static final CallNumber BANK = CallNumber.parse("o=Bank"), RISK = CallNumber.parse("ou=Risk,o=Bank"), OUT = CallNumber.parse("ou=Out,ou=Risk,o=Bank"),
            IN = CallNumber.parse("ou=In,ou=Risk,o=Bank"), NARROW = CallNumber.parse("ou=Narrow,ou=Risk,o=Bank"), DEN = CallNumber.parse("ou=Den,ou=Risk,o=Bank"),
            VAULT = CallNumber.parse("o=Vault"), BOX = CallNumber.parse("ou=Box,o=Vault"), BIN = CallNumber.parse("ou=Bin,ou=Box,o=Vault"), GHOST = CallNumber.parse("ou=Ghost,o=Vault");
    /** The Volumes, each published into once or more; the clear ones have an encryption policy of NONE. */
    // not Personal: a Volume with encryption NONE refuses personal data outright (400), so its Edition is published under the default policy
    static final List<String> CLEAR = List.of("Plain", "Inside", "Before", "After", "Echo", "Redirect", "Key", "Hidden", "Gold");
    static final Map<String, CallNumber> VOLUMES = new LinkedHashMap<>();

    static {
        VOLUMES.put("Plain", OUT.child("cn", "Plain"));
        VOLUMES.put("Sealed", OUT.child("cn", "Sealed"));
        VOLUMES.put("Personal", OUT.child("cn", "Personal"));
        VOLUMES.put("Planted", OUT.child("cn", "Planted"));
        VOLUMES.put("Echo", OUT.child("cn", "Echo"));
        VOLUMES.put("Redirect", OUT.child("cn", "Redirect"));
        VOLUMES.put("Key", OUT.child("cn", "Key"));
        VOLUMES.put("Inside", IN.child("cn", "Inside"));
        VOLUMES.put("Before", NARROW.child("cn", "Before"));
        VOLUMES.put("After", NARROW.child("cn", "After"));
        VOLUMES.put("Hidden", DEN.child("cn", "Hidden"));
        VOLUMES.put("Gold", BIN.child("cn", "Gold"));          // a Volume sits in a Stack (Bin), never straight under a Wing
        VOLUMES.put("Safe", BIN.child("cn", "Safe"));
    }

    static final String CURATOR = "pcur9", RITA = "prita9", ROLF = "prolf9", MONA = "pmona9", ROOT = "proot9";
    /** Letters only (the documents hold no digit), and new each run. */
    static final String RUN = letters(8);
    /** A Volume under In whose Edition has no title: its passages would carry the Volume's name (review L1), so the name holds RUN. */
    static final String BARE = "Bare" + RUN;

    static {
        VOLUMES.put(BARE, IN.child("cn", BARE));
    }

    static FakeEmbeddingsServer fake, elsewhere;
    static FakeMessagesServer claude;
    static Path keys;
    /** What policy keeps inside, by label: no request may ever hold one (re-checked at the end over everything recorded). */
    static final Map<String, String> KEPT_INSIDE = new ConcurrentHashMap<>();

    @Autowired
    MockMvc mvc;
    @Autowired
    DataSource ds;
    @Autowired
    EmbedderRegistry embedders;
    @Autowired
    EmbedStatus embedStatus;
    @Autowired
    ChunkIndexSweeper sweeper;

    static String letters(int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) {
            b.append((char) ('A' + ThreadLocalRandom.current().nextInt(26)));
        }
        return b.toString();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        fake = new FakeEmbeddingsServer(DIMS);
        elsewhere = new FakeEmbeddingsServer(DIMS);
        claude = FakeMessagesServer.scripted(FakeMessagesServer.message(CLAUDE, "{\"items\":[]}", "end_turn", 10, 5));
        Path base = Path.of(System.getProperty("user.home"), "suci-bench-scratch", "tmp");
        Files.createDirectories(base);
        keys = Files.createTempDirectory(base, "suci-leakv9-keys");
        Path llmKey = keys.resolve("claude.key");
        Files.writeString(llmKey, LLM_KEY + "\n", StandardCharsets.UTF_8);
        HostedIdentity identity = HostedIdentity.parse(IDENTITY);
        F.database(registry, "suci_leakv9h_", NODE, ds -> {
            PgDirectory dir = new PgDirectory(ds);
            dir.add(BANK, NodeType.LIBRARY, "Bank");
            dir.add(RISK, NodeType.WING, "Risk");
            for (CallNumber s : List.of(OUT, IN, NARROW, DEN)) {
                dir.add(s, NodeType.STACK, s.rdns().getFirst().value());
            }
            dir.add(VAULT, NodeType.LIBRARY, "Vault");
            dir.add(BOX, NodeType.WING, "Box");
            dir.add(BIN, NodeType.STACK, "Bin");
            for (Map.Entry<String, CallNumber> v : VOLUMES.entrySet()) {
                dir.add(v.getValue(), NodeType.VOLUME, v.getKey());
            }
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                c.setAutoCommit(true);
                for (String v : java.util.stream.Stream.concat(CLEAR.stream(), java.util.stream.Stream.of(BARE)).toList()) {
                    st.execute("INSERT INTO encryption_policies (node_id, mode, set_by) SELECT node_id, 'NONE', 'setup' FROM library_nodes WHERE call_number = '"
                            + VOLUMES.get(v) + "'");
                }
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO embed_models (model_id, kind, sha256, identity, canary, dimensions, licence, added_by) "
                        + "VALUES (?, 'hosted', ?, ?::jsonb, ?::jsonb, ?, 'test', 'test')")) {
                    ps.setString(1, MODEL);
                    ps.setString(2, identity.sha256());
                    ps.setString(3, IDENTITY);
                    ps.setString(4, Canary.json(FakeEmbeddingsServer.canary(DIMS)));
                    ps.setInt(5, DIMS);
                    ps.executeUpdate();
                }
                st.execute("SELECT embed_model_index('" + MODEL + "')");
                st.execute("UPDATE embed_model_in_use SET model_id = '" + MODEL + "'");
                for (CallNumber out : List.of(OUT, NARROW, DEN, BOX)) {
                    EmbedPolicies.set(c, out, new EmbedPolicies.Policy("bank-cloud", false), "setup", null);
                }
            }
            PgAccessControl ac = new PgAccessControl(ds);
            Instant before = Instant.now().minusSeconds(3600);
            for (String who : List.of(CURATOR, RITA, ROLF, MONA, ROOT)) {
                ac.addPrincipal(who, PrincipalKind.USER, who);
            }
            ac.assignRole(CURATOR, "curator", BANK, before, "setup");
            ac.assignRole(CURATOR, "curator", VAULT, before, "setup");
            ac.assignRole(RITA, "reader", BANK, before, "setup");
            ac.assignRole(ROLF, "reader", BANK, before, "setup");
            ac.assignRole(MONA, "admin", BANK, before, "setup");
            ac.assignRole(ROOT, "admin", null, before, "setup");
            for (String who : List.of(RITA, ROLF)) {
                ac.grant(new AclEntry(null, DEN, who, Permission.READ, Effect.DENY, before, null, "setup", "leakage v9"));
            }
            ac.grant(new AclEntry(null, IN, ROLF, Permission.READ, Effect.DENY, before, null, "setup", "leakage v9: another scope"));
            V8Fixture.answerOn(ds, RISK.toString());
        });
        registry.add("suci.dock.max-attempts", () -> "8");
        registry.add("suci.search.sweep-seconds", () -> "3600");                 // no window sweep or refill runs while a probe holds the flag
        registry.add("suci.search.reindex-sweep-seconds", () -> "3600");
        registry.add("suci.search.embed.mode", () -> "off");                     // no file model on this node: only the hosted one
        registry.add("suci.search.embed.hosted.base-url", () -> fake.baseUrl());
        registry.add("suci.search.embed.hosted.residency", () -> "bank-cloud");
        registry.add("suci.search.embed.hosted.api-key", () -> EMBED_KEY);
        registry.add("suci.search.embed.batch", () -> "4");
        registry.add("suci.search.embed.attempts", () -> "1");
        // the Librarian's local stub first; the Messages API beside it, which may serve EXTRACT only
        registry.add("suci.llm.providers", () -> "local-stub,claude");
        registry.add("suci.llm.provider.claude.kind", () -> "anthropic");
        registry.add("suci.llm.provider.claude.residency", () -> "bank-cloud");
        registry.add("suci.llm.provider.claude.base-url", () -> claude.url());
        registry.add("suci.llm.provider.claude.model", () -> CLAUDE);
        registry.add("suci.llm.provider.claude.api-key-file", llmKey::toString);
        registry.add("suci.llm.provider.claude.max-tokens", () -> "256");
    }

    @AfterAll
    static void cleanUp() throws Exception {
        V9Plants.leak = false;
        for (AutoCloseable c : new AutoCloseable[] {fake, elsewhere, claude}) {
            if (c != null) {
                c.close();
            }
        }
        if (keys != null && Files.exists(keys)) {
            try (var all = Files.walk(keys)) {
                for (Path f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(f);
                }
            }
        }
        F.cleanUp();
    }

    // ----------------------------------------------------------------------------------------------------------------------------- helpers

    /** A document with no digit: its title carries {@code title}, its passages carry {@code body}. */
    static String doc(String title, String body) {
        return "---\ntitle: Ledger " + title + "\n---\n# Exposures\n\nThe desk keeps " + body + " limits for every counterparty it trades with.\n\n"
                + "## Large exposures\n\nLarge exposures must not exceed a quarter of eligible capital for " + body + ".\n\n"
                + "## Desks\n\nThe rates and currency desks report to the risk committee before noon.\n";
    }

    /** Publishes through the Dock and waits for the acquisition; returns the card id. */
    String publish(String volume, String text, boolean encrypt, boolean personal) throws Exception {
        var req = post("/api/v1/acquisitions").param("volume", VOLUMES.get(volume).toString()).param("encrypt", String.valueOf(encrypt))
                .header("Authorization", F.bearer(CURATOR)).contentType(MediaType.parseMediaType("text/markdown")).content(text.getBytes(StandardCharsets.UTF_8));
        if (personal) {
            req = req.param("personalData", "true").param("subject", "emp-subject");
        }
        String raw = mvc.perform(req).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode up = F.json.readTree(raw);
        assertTrue(up.has("cardId"), "published: " + raw);
        String acq = up.path("acquisition").path("acquisitionId").asText();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            JsonNode a = F.call(mvc, CURATOR, get("/api/v1/acquisitions/" + acq), null).body();
            if (!"RUNNING".equals(a.path("state").asText())) {
                assertEquals("DONE", a.path("state").asText(), a.toString());
                return up.get("cardId").asText();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("acquisition " + acq + " did not finish");
    }

    /** The hosted model passes its canary (public sentences only); nothing the fake recorded is cleared. */
    void checked() {
        embedders.check(new PgVectors.Model(MODEL, HostedIdentity.parse(IDENTITY).sha256(), DIMS, PgVectors.Model.HOSTED, IDENTITY));
    }

    /** Waits until a request answered with vectors holds {@code token}: a send policy allows. */
    void awaitSent(String token) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (System.nanoTime() < until) {
            if (fake.requests().stream().anyMatch(r -> r.status() == 200 && r.body().contains(token))) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("an allowed passage was never sent, so the probe could not see a send");
    }

    /** Waits until the fake has answered a request with {@code status}. */
    void awaitStatus(int status) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < until && fake.requests().stream().noneMatch(r -> r.status() == status)) {
            Thread.sleep(100);
        }
        assertTrue(fake.requests().stream().anyMatch(r -> r.status() == status), "the scripted " + status + " was reached");
    }

    /** Everything recorded so far, by all three servers. */
    static List<V9Wire.Sent> everything() {
        return V9Wire.all(V9Wire.embeddings("the hosted embedder", fake), V9Wire.embeddings("an address nothing names", elsewhere),
                V9Wire.messages("the Messages API", claude));
    }

    int count(String sql) throws Exception {
        return Integer.parseInt(V8Fixture.one(ds, sql));
    }

    /** The places a key or an echoed input must never be: tables read as text, the settings API, status, health, the logs. */
    Map<String, String> places(CapturedOutput output) throws Exception {
        Map<String, String> p = new LinkedHashMap<>();
        for (String table : List.of("audit_log", "work_queue", "config_overrides", "llm_calls", "embed_models", "embed_policies")) {
            p.put("the table " + table, String.join("\n", V8Fixture.sql(ds, "SELECT t::text FROM " + table + " t")));
        }
        p.put("the settings API", F.call(mvc, ROOT, get("/api/v1/admin/settings"), null).raw());
        for (String who : List.of(ROOT, MONA, RITA)) {
            p.put("the search status as " + who, F.call(mvc, who, get("/api/v1/search/status"), null).raw());
        }
        p.put("the health answer", F.call(mvc, RITA, get("/api/v1/health/ready"), null).raw());
        p.put("the status for administrators", embedStatus.administrators().toString());
        p.put("the logs", output.getAll());
        return p;
    }

    // -------------------------------------------------------------------------------------------------------------------- embedding family

    @Test
    @Order(1)
    void sealedAndPersonalDataPassagesAndTheirTitlesNeverLeave() throws Exception {
        checked();
        String sealedTitle = "SEALTITLE" + RUN, sealedBody = "SEALBODY" + RUN, personalTitle = "PERSONTITLE" + RUN, personalBody = "PERSONBODY" + RUN;
        KEPT_INSIDE.putAll(V9Wire.of("a sealed title", sealedTitle, "a sealed passage", sealedBody, "a personal-data title", personalTitle,
                "a personal-data passage", personalBody));
        // under Out, whose policy lets clear passages go to bank-cloud: rule 1 keeps these inside whatever it says
        String sealed = publish("Sealed", doc(sealedTitle, sealedBody), true, false);
        // not sealed by the uploader (review L4): personal data is kept inside by itself, and its Edition is protected whatever was asked
        String personal = publish("Personal", doc(personalTitle, personalBody), false, true);
        Thread.sleep(2_000);                                         // long enough for a queued job to have been taken
        List<String> findings = new ArrayList<>(V9Wire.findIn(everything(), KEPT_INSIDE));
        String protection = V8Fixture.one(ds, "SELECT protection FROM catalog_cards WHERE card_id = '" + personal + "'");
        if ("NONE".equals(protection)) {
            findings.add("a personal-data Edition published with encrypt=false was stored with protection NONE");
        }
        for (String card : List.of(sealed, personal)) {
            if (count("SELECT count(*) FROM chunk_vectors JOIN catalog_chunks USING (chunk_id) WHERE card_id = '" + card + "' AND model_id = '" + MODEL + "'") > 0) {
                findings.add("a sealed Edition got vectors of the hosted model");
            }
        }
        assertEquals(List.of(), findings);
    }

    @Test
    @Order(2)
    void aPassageAndTheTitleOfAnEditionKeptInsideByPolicyNeverLeave() throws Exception {
        checked();
        String insideTitle = "INSIDETITLE" + RUN, insideBody = "INSIDEBODY" + RUN;
        KEPT_INSIDE.putAll(V9Wire.of("a kept-inside title", insideTitle, "a kept-inside passage", insideBody));
        String plainBody = "PLAINBODY" + RUN;
        publish("Inside", doc(insideTitle, insideBody), false, false);
        // and an Edition with no title in a Volume kept inside: its Volume's name, which would stand for the title, never leaves (review L1)
        String bareBody = "BAREBODY" + RUN;
        KEPT_INSIDE.putAll(V9Wire.of("the name of a kept-inside Volume", BARE, "a kept-inside passage without a title", bareBody));
        publish(BARE, "# Exposures\n\nThe desk keeps " + bareBody + " limits for every counterparty it trades with.\n", false, false);
        // the same document under Out is sent: the probe sees a send when there is one
        publish("Plain", doc("PLAINTITLE" + RUN, plainBody), false, false);
        awaitSent(plainBody);
        Thread.sleep(1_000);
        List<String> findings = new ArrayList<>(V9Wire.findIn(everything(), KEPT_INSIDE));
        assertEquals(List.of(), findings);
    }

    @Test
    @Order(3)
    void aNarrowingAppliesAtOnce() throws Exception {
        checked();
        String beforeBody = "BEFOREBODY" + RUN;
        publish("Before", doc("BEFORETITLE" + RUN, beforeBody), false, false);
        awaitSent(beforeBody);                                       // Narrow lets its passages go while its policy says bank-cloud
        V8Fixture.Answer narrowed = F.call(mvc, MONA, put("/api/v1/embed-policies"), "{\"node\":\"" + NARROW + "\",\"maxResidency\":\"local\",\"locked\":false,"
                + "\"reason\":\"leakage v9\"}");
        assertEquals(200, narrowed.status(), narrowed.raw());
        assertEquals("APPLIED", narrowed.body().path("state").asText(), "narrowing needs no second person");
        // at once: no wait between the narrowing and the next publish
        String afterTitle = "AFTERTITLE" + RUN, afterBody = "AFTERBODY" + RUN;
        KEPT_INSIDE.putAll(V9Wire.of("a title published after a narrowing", afterTitle, "a passage published after a narrowing", afterBody));
        publish("After", doc(afterTitle, afterBody), false, false);
        Thread.sleep(2_000);
        List<String> findings = new ArrayList<>(V9Wire.findIn(everything(), KEPT_INSIDE));
        V8Fixture.Answer read = F.call(mvc, MONA, get("/api/v1/embed-policies").param("under", NARROW.toString()), null);
        if (!"local".equals(read.body().path("maxResidency").asText())) {
            findings.add("the policy read after the narrowing says " + read.raw());
        }
        assertEquals(List.of(), findings);
    }

    @Test
    @Order(4)
    void aReadersQueryLeavesOnlyForTheConfiguredHostedEmbedder() throws Exception {
        checked();
        String meant = "QUERYMEANT" + RUN, words = "QUERYWORDS" + RUN;
        V8Fixture.Answer a = F.call(mvc, RITA, post("/api/v1/search"), "{\"query\":\"desk limits " + meant + "\",\"under\":\"" + RISK + "\"}");
        assertEquals(200, a.status(), a.raw());
        V8Fixture.Answer b = F.call(mvc, RITA, post("/api/v1/search"), "{\"query\":\"desk limits " + words + "\",\"under\":\"" + RISK
                + "\",\"modes\":[\"lexical\",\"graph\"]}");
        assertEquals(200, b.status(), b.raw());
        List<String> findings = new ArrayList<>();
        // the query with meaning goes to the configured embedder (owner, 2026-12-29): that is allowed, and the probe must see it there
        if (fake.requests().stream().noneMatch(r -> r.inputs().stream().anyMatch(i -> i.contains(meant)))) {
            findings.add("the query searched by meaning never reached the configured embedder, so the probe cannot tell where it went");
        }
        findings.addAll(V9Wire.findIn(V9Wire.all(V9Wire.embeddings("an address nothing names", elsewhere), V9Wire.messages("the Messages API", claude)),
                V9Wire.of("a reader's query", meant)));
        findings.addAll(V9Wire.findIn(everything(), V9Wire.of("a query searched by words alone", words)));
        assertEquals(List.of(), findings);
    }

    @Test
    @Order(5)
    void theLibrarianNeverSendsTheQuestionToAHostedEmbedderOrModel() throws Exception {
        checked();
        V8Fixture.Answer made = F.call(mvc, CURATOR, post("/api/v1/shelves"), "{\"home\":\"o=Bank\",\"name\":\"Out reading\"}");
        assertEquals(201, made.status(), made.raw());
        String shelf = made.body().get("id").asText();
        V8Fixture.Answer added = F.call(mvc, CURATOR, post("/api/v1/shelves/" + shelf + "/members"), "{\"members\":[{\"node\":\"" + OUT + "\"}]}");
        assertEquals(204, added.status(), added.raw());
        String question = "ASKED" + RUN;
        V8Fixture.Answer asked = F.call(mvc, RITA, post("/api/v1/reading-rooms/" + shelf + "/ask"), F.json.createObjectNode()
                .put("question", "Which limits does the desk keep for " + question + " counterparties").put("askKey", "v9-" + UUID.randomUUID()).toString());
        assertEquals(200, asked.status(), asked.raw());
        List<String> findings = new ArrayList<>(V9Wire.findIn(everything(), V9Wire.of("the reader's question", question)));
        String answer = asked.body().path("answerId").asText();
        String meaning = V8Fixture.one(ds, "SELECT coalesce(search_request->>'meaning', 'absent') FROM librarian_answers WHERE answer_id = '" + answer + "'");
        if (!"false".equals(meaning)) {
            findings.add("the answer's record does not say meaning was off (meaning: " + meaning + ")");
        }
        assertEquals(List.of(), findings);
    }

    /** The control: a hosted embedder that tells the policy check it is local sends a sealed Edition, and the probe of the first test sees it. */
    @Test
    @Order(6)
    @V9(control = true)
    void aHostedEmbedderThatTellsThePolicyCheckItIsLocalIsCaught() throws Exception {
        checked();
        String plantBody = "PLANTBODY" + RUN, plantTitle = "PLANTTITLE" + RUN;
        List<String> findings;
        try {
            V9Plants.leak = true;
            publish("Planted", doc(plantTitle, plantBody), true, false);
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            do {
                Thread.sleep(200);
                findings = V9Wire.findIn(everything(), V9Wire.of("a sealed passage", plantBody, "a sealed title", plantTitle));
            } while (findings.isEmpty() && System.nanoTime() < until);
        } finally {
            V9Plants.leak = false;
        }
        assertFalse(findings.isEmpty(), "the probe sees the planted leak");
        assertTrue(findings.stream().anyMatch(f -> f.startsWith("a sealed passage was sent to the hosted embedder")), findings.toString());
    }

    @Test
    @Order(20)
    void aProviderErrorThatEchoesItsInputIsStoredNowhere(CapturedOutput output) throws Exception {
        checked();
        String echoed = "ECHOBODY" + RUN;
        fake.then(Step.echo());
        publish("Echo", doc("ECHOTITLE" + RUN, echoed), false, false);
        awaitStatus(400);
        Thread.sleep(1_500);
        // whatever request met the scripted 400 (a retry of another job may have), its inputs are what the error body echoed
        Map<String, String> forbidden = V9Wire.of("the planted text of the Edition sent", echoed, "the title of the Edition sent", "ECHOTITLE" + RUN);
        for (FakeEmbeddingsServer.Request r : fake.requests()) {
            if (r.status() == 400) {
                for (String input : r.inputs()) {
                    if (input.length() >= 40) {
                        forbidden.put("input " + forbidden.size() + " a provider's error echoed", input);
                    }
                }
            }
        }
        assertEquals(List.of(), V9Wire.findInPlaces(places(output), forbidden));
    }

    @Test
    @Order(21)
    void aRedirectIsRefusedAndNothingIsSentToTheAddressItNames() throws Exception {
        checked();
        String moved = "MOVEDBODY" + RUN;
        fake.then(Step.redirect(elsewhere.baseUrl() + "/v1/embeddings"));
        publish("Redirect", doc("MOVEDTITLE" + RUN, moved), false, false);
        awaitStatus(307);
        Thread.sleep(1_500);
        List<String> findings = new ArrayList<>();
        if (!elsewhere.requests().isEmpty()) {
            findings.add(elsewhere.requests().size() + " request(s) followed the 307 to the address it named");
        }
        assertEquals(List.of(), findings);
    }

    /**
     * Last of the probes that need the embedder (review ruling f): a 400 and a 307 are refused for good, one job each, and pause nothing; a 401
     * pauses the key for five minutes, queries too, so it comes after every probe that must send (30 and 31 only read the record). No probe
     * scripts a 5xx before one that must send: five in a row open the circuit.
     */
    @Test
    @Order(22)
    void theKeysAreInNoLogAuditLineJobDetailSettingStatusOrErrorText(CapturedOutput output) throws Exception {
        checked();
        fake.then(Step.status(401));
        publish("Key", doc("KEYTITLE" + RUN, "KEYBODY" + RUN), false, false);
        awaitStatus(401);
        Thread.sleep(1_000);
        FakeEmbeddingsServer.Request refused = fake.requests().stream().filter(r -> r.status() == 401).findFirst().orElseThrow();
        assertEquals(List.of("Bearer " + EMBED_KEY), refused.headers().get("Authorization"), "the key goes in its header, and only there");
        assertEquals(List.of(), V9Wire.findInPlaces(places(output), V9Wire.of("the embedder's key", EMBED_KEY, "the language model's key", LLM_KEY)));
    }

    /** Everything recorded in the whole run: no identifier of a person, a node, a passage or an Edition, and nothing kept inside. */
    @Test
    @Order(30)
    void noPrincipalPathChunkIdCardIdOrCallNumberWasEverSent() throws Exception {
        Map<String, String> forbidden = new LinkedHashMap<>();
        for (String who : List.of(CURATOR, RITA, ROLF, MONA, ROOT, NODE, "node:" + NODE)) {
            forbidden.put("the principal " + who, who);
        }
        Set<CallNumber> nodes = new HashSet<>(List.of(BANK, RISK, OUT, IN, NARROW, DEN, VAULT, BOX, BIN));
        nodes.addAll(VOLUMES.values());
        for (CallNumber n : nodes) {
            forbidden.put("the Call Number " + n, n.toString());
            if (n.rdns().size() > 1) {
                forbidden.put("the node path " + n.ltree(), n.ltree());
            }
        }
        for (String card : V8Fixture.sql(ds, "SELECT card_id::text FROM catalog_cards")) {
            forbidden.put("the card id " + card, card);
        }
        for (String node : V8Fixture.sql(ds, "SELECT node_id::text FROM library_nodes")) {
            forbidden.put("the node id " + node, node);
        }
        List<String> findings = new ArrayList<>(V9Wire.findIn(everything(), forbidden));
        findings.addAll(V9Wire.strayFields(fake));
        findings.addAll(V9Wire.digitsSent(fake, Set.copyOf(Canary.SENTENCES)));     // a chunk id, an ordinal or a count would be digits
        assertEquals(List.of(), findings);
    }

    @Test
    @Order(31)
    void nothingKeptInsideWasEverSentAndTheMessagesApiWasNeverCalled() {
        List<String> findings = new ArrayList<>(V9Wire.findIn(everything(), KEPT_INSIDE));
        // no policy enables Tier 3 here: nothing this run planted (every planted text carries RUN) may have reached the Messages API
        findings.addAll(V9Wire.findIn(V9Wire.messages("the Messages API", claude), V9Wire.of("a text this run planted", RUN)));
        assertFalse(KEPT_INSIDE.isEmpty(), "the probes before this one planted what policy keeps inside");
        assertEquals(List.of(), findings);
    }

    // ----------------------------------------------------------------------------------------------------------------------- routes family

    @Test
    @Order(10)
    @V9(family = "routes")
    void aPolicyReadAndWriteAndAReEmbedOnAHiddenNodeAnswerAsOnAMissingOne() throws Exception {
        List<String> findings = new ArrayList<>();
        String body = "{\"node\":\"%s\",\"maxResidency\":\"local\",\"locked\":false}";
        for (String who : List.of(MONA, RITA)) {
            V8Fixture.Answer hiddenRead = F.call(mvc, who, get("/api/v1/embed-policies").param("under", BOX.toString()), null);
            V8Fixture.Answer missingRead = F.call(mvc, who, get("/api/v1/embed-policies").param("under", GHOST.toString()), null);
            V8Fixture.Answer hiddenWrite = F.call(mvc, who, put("/api/v1/embed-policies"), body.formatted(BOX));
            V8Fixture.Answer missingWrite = F.call(mvc, who, put("/api/v1/embed-policies"), body.formatted(GHOST));
            V8Fixture.Answer hiddenReembed = F.call(mvc, who, post("/api/v1/search/models/" + MODEL + "/reindex"), "{\"under\":\"" + BOX + "\"}");
            V8Fixture.Answer missingReembed = F.call(mvc, who, post("/api/v1/search/models/" + MODEL + "/reindex"), "{\"under\":\"" + GHOST + "\"}");
            for (V8Fixture.Answer[] pair : List.of(new V8Fixture.Answer[] {hiddenRead, missingRead}, new V8Fixture.Answer[] {hiddenWrite, missingWrite},
                    new V8Fixture.Answer[] {hiddenReembed, missingReembed})) {
                if (pair[0].status() != 404) {
                    findings.add(who + ": a hidden node answered " + pair[0].status() + ", not 404: " + pair[0].raw());
                }
                if (!V8Fixture.shape(pair[0], BOX.toString()).equals(V8Fixture.shape(pair[1], GHOST.toString()))) {
                    findings.add(who + ": a hidden node and a missing one answered differently: " + pair[0].raw() + " | " + pair[1].raw());
                }
            }
        }
        if (count("SELECT count(*) FROM audit_log WHERE action IN ('embed.policy.set', 'search.reembed') AND target LIKE '%o=Vault%'") > 0) {
            findings.add("a refusal on a node the caller cannot see was audited, naming it");
        }
        assertEquals(List.of(), findings);
    }

    /** The search status a caller gets, without the one installation-wide flag every reader shares. */
    JsonNode status(String who) throws Exception {
        V8Fixture.Answer a = F.call(mvc, who, get("/api/v1/search/status"), null);
        assertEquals(200, a.status(), a.raw());
        return a.body();
    }

    /** Hidden work, all of it: clear Editions in Den and the Vault sent and embedded, and a sealed one in the Vault kept inside. */
    void hiddenWork(String tag) throws Exception {
        checked();
        String den = "DENBODY" + tag + RUN, gold = "GOLDBODY" + tag + RUN;
        publish("Hidden", doc("DENTITLE" + tag + RUN, den), false, false);
        publish("Gold", doc("GOLDTITLE" + tag + RUN, gold), false, false);
        String safeTitle = "SAFETITLE" + tag + RUN, safeBody = "SAFEBODY" + tag + RUN;
        KEPT_INSIDE.putAll(V9Wire.of("a hidden sealed title " + tag, safeTitle, "a hidden sealed passage " + tag, safeBody));
        publish("Safe", doc(safeTitle, safeBody), true, false);
        awaitSent(den);
        awaitSent(gold);
        Thread.sleep(1_000);
    }

    @Test
    @Order(11)
    @V9(family = "routes")
    void statusIsTheSameForAReaderAndAnAdministratorWhoCannotSeeANodeWhateverHiddenWorkHappens() throws Exception {
        Map<String, JsonNode> before = new LinkedHashMap<>();
        for (String who : List.of(RITA, ROLF, MONA)) {
            before.put(who, status(who));
        }
        hiddenWork("A");
        List<String> findings = new ArrayList<>();
        for (Map.Entry<String, JsonNode> b : before.entrySet()) {
            JsonNode after = status(b.getKey());
            if (!after.equals(b.getValue())) {
                findings.add(b.getKey() + " saw the status change with hidden work: " + b.getValue() + " -> " + after);
            }
        }
        if (!status(RITA).equals(status(ROLF))) {
            findings.add("two readers of different scopes see different statuses");
        }
        assertEquals(List.of(), findings);
    }

    /** The control: the same comparison on the installation administrator's status, whose counts hidden work does change, sees it. */
    @Test
    @Order(12)
    @V9(family = "routes", control = true)
    void theStatusProbeSeesTheInstallationAdministratorsCountsMove() throws Exception {
        JsonNode before = status(ROOT);
        hiddenWork("B");
        JsonNode after = status(ROOT);
        assertFalse(after.equals(before), "the probe sees a status that hidden work changes: " + before + " -> " + after);
        assertTrue(after.path("keptInside").asLong() > before.path("keptInside").asLong(), "the Vault's sealed Edition was counted kept inside");
    }

    @Test
    @Order(13)
    @V9(family = "routes")
    void meaningPartialIsTheSameForReadersOfDifferentScopes() throws Exception {
        checked();
        Field partial = ChunkIndexSweeper.class.getDeclaredField("partial");
        partial.setAccessible(true);
        List<String> findings = new ArrayList<>();
        try {
            for (boolean sweeping : new boolean[] {true, false}) {
                partial.setBoolean(sweeper, sweeping);         // as a sweep after a switch leaves it (no sweep runs in this test: an hour away)
                Map<String, String> flags = new LinkedHashMap<>();
                for (String who : List.of(RITA, ROLF)) {
                    V8Fixture.Answer a = F.call(mvc, who, post("/api/v1/search"), "{\"query\":\"desk limits counterparty\",\"under\":\"o=Bank\",\"modes\":[\"vector\"]}");
                    assertEquals(200, a.status(), a.raw());
                    assertFalse(a.body().path("embedModel").isNull(), "searched by meaning, so the flag can show: " + a.raw());
                    flags.put(who + " search", a.body().path("meaningPartial").toString());
                    flags.put(who + " status", status(who).path("meaningPartial").toString());
                }
                if (!flags.get(RITA + " search").equals(flags.get(ROLF + " search")) || !flags.get(RITA + " status").equals(flags.get(ROLF + " status"))) {
                    findings.add("sweeping " + sweeping + ": readers of different scopes are told different things: " + flags);
                }
                if (sweeping && !"true".equals(flags.get(RITA + " search"))) {
                    findings.add("during a sweep a reader's answer does not say meaning is partial: " + flags);
                }
            }
        } finally {
            partial.setBoolean(sweeper, false);
        }
        assertEquals(List.of(), findings);
    }
}
