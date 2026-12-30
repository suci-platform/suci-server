// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.ash.suci.app.leakage.LeakageV9Recorder;
import com.ash.suci.app.leakage.V9;
import com.ash.suci.app.leakage.V9Wire;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.llm.LlmGateway.AnswerPassage;
import com.ash.suci.llm.LlmGateway.AnswerRequest;
import com.ash.suci.llm.LlmGateway.AnswerResult;
import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.LlmGateway.Result;
import com.ash.suci.llm.LlmGateway.Status;
import com.ash.suci.llm.provider.AnthropicProvider;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.LlmProvider;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.llm.store.LlmPolicies;
import com.ash.suci.persistence.PgDirectory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * Leakage v9, the {@code llm} family (S15 §4, §7): the gateway in front of the Anthropic Messages API, against PostgreSQL and
 * {@link FakeMessagesServer} on the loopback address, which records every request. A sealed or personal-data passage (one with a sealer) and a
 * passage under a narrower policy are never sent; no principal, card id, node path or Call Number goes with one that is; the key is in no
 * result, record or log; a provider error that echoes its input is stored nowhere; a 307 is refused with nothing sent where it points; and
 * {@code ANSWER} is refused on a provider that is not local. The control bypasses the gateway's policy check (the provider called directly with
 * a sealed passage), and the same search of the record must find it.
 *
 * <p>In suci-llm's package, in suci-app's tests, so it reads the fake and the test database from suci-llm's test jar (review L13) and writes its
 * part with the other v9 families.
 */
@ExtendWith({LeakageV9Recorder.class, OutputCaptureExtension.class})
@V9(family = "llm")
class LeakageV9LlmTest {

    static final String MODEL = "claude-sonnet-4-6";
    static final String KEY = "sk-ant-leakv9-llm-4b9e17d2";
    static final String PRINCIPAL = "pllmasker9";
    static final String RUN = letters(8);
    static LlmTestDb db;
    static CallNumber wing, narrow;
    static Path keys, keyFile;

    static String letters(int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) {
            b.append((char) ('A' + ThreadLocalRandom.current().nextInt(26)));
        }
        return b.toString();
    }

    static String passage(String canary) {
        return "The facility for " + canary + " is capped at EUR 5,000,000 for the borrower; the arrangement fee is USD 1200 and the margin 2.5%.";
    }

    @BeforeAll
    static void up() throws Exception {
        db = LlmTestDb.create();
        wing = CallNumber.parse("ou=Hosted,o=Bank");
        narrow = CallNumber.parse("ou=Narrow,o=Bank");
        new PgDirectory(db.ds).add(wing, NodeType.WING, "Hosted");
        new PgDirectory(db.ds).add(narrow, NodeType.WING, "Narrow");
        Jdbc.tx(db.ds, c -> {
            LlmPolicies.set(c, wing, new LlmPolicies.Policy(true, Residency.BANK_CLOUD, false, false), "test", null);
            LlmPolicies.set(c, narrow, new LlmPolicies.Policy(true, Residency.LOCAL, false, false), "test", null);
            return null;
        });
        Path base = Path.of(System.getProperty("user.home"), "suci-bench-scratch", "tmp");
        Files.createDirectories(base);
        keys = Files.createTempDirectory(base, "suci-leakv9-llm-keys");
        keyFile = keys.resolve("claude.key");
        Files.writeString(keyFile, KEY + "\n", StandardCharsets.UTF_8);
    }

    @AfterAll
    static void down() throws Exception {
        if (db != null) {
            db.close();
        }
        if (keys != null && Files.exists(keys)) {
            try (var all = Files.walk(keys)) {
                for (Path f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    static Map<String, String> anthropic(String url) {
        Map<String, String> p = new HashMap<>();
        p.put("suci.llm.providers", "claude");
        p.put("suci.llm.provider.claude.kind", "anthropic");
        p.put("suci.llm.provider.claude.residency", "bank-cloud");
        p.put("suci.llm.provider.claude.base-url", url);
        p.put("suci.llm.provider.claude.model", MODEL);
        p.put("suci.llm.provider.claude.api-key-file", keyFile.toString());
        p.put("suci.llm.provider.claude.max-tokens", "256");
        return p;
    }

    static Function<LlmSettings.Provider, LlmProvider> build() {
        return p -> new AnthropicProvider(p, Duration.ofSeconds(2), Duration.ofSeconds(5));
    }

    /** A gateway over the Messages API at {@code url}, every model allowed (the card gate is not what these probes test). */
    static Gateway gateway(String url) {
        LlmSettings s = LlmSettings.from(anthropic(url)::get);
        Gateway g = new Gateway(db.ds, s, Gateway.routes(s, build(), d -> { }), ModelCards.NONE);
        g.prompts().ensure(Prompt.FACTS, Prompt.FACTS_TEMPLATE, Prompt.FACTS_SCHEMA, "test");
        g.prompts().ensure(Prompt.ANSWER, Prompt.ANSWER_TEMPLATE, Prompt.ANSWER_SCHEMA, "test");
        return g;
    }

    /** A Messages server that finds nothing in what it is sent. */
    static FakeMessagesServer findsNothing() throws Exception {
        return FakeMessagesServer.scripted(FakeMessagesServer.message(MODEL, "{\"items\":[]}", "end_turn", 10, 5));
    }

    static LlmGateway.Request request(UUID card, String text, Sealer sealer) throws Exception {
        return new LlmGateway.Request(card, db.volumeOf(card), PRINCIPAL, Prompt.FACTS, text, Prompt.FACTS_SCHEMA, sealer, List.of(), 1);
    }

    /** The places a key or an echoed input must never be: the result, the gateway's records, the logs. */
    static Map<String, String> places(Result r, CapturedOutput output) throws Exception {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("the gateway's result", r.toString() + " " + r.reason() + " " + r.outputJson());
        p.put("the table llm_calls", String.join("\n", db.all("SELECT t::text FROM llm_calls t")));
        p.put("the logs", output.getAll());
        return p;
    }

    @Test
    void aSealedOrPersonalDataPassageIsNeverSent() throws Exception {
        String canary = "SEALEDLLM" + RUN;
        try (FakeMessagesServer fake = findsNothing()) {
            UUID card = db.card(wing);
            Result r = gateway(fake.url()).extract(request(card, passage(canary), Sealer.of(new byte[32])));
            List<String> findings = new ArrayList<>(V9Wire.findIn(V9Wire.messages("the Messages API", fake), V9Wire.of("a sealed passage", canary)));
            if (!fake.requests.isEmpty()) {
                findings.add(fake.requests.size() + " request(s) reached a hosted model for a sealed Edition");
            }
            if (r.status() != Status.POLICY) {
                findings.add("a sealed passage ended " + r.status() + ", not POLICY");
            }
            assertEquals(List.of(), findings);
        }
    }

    @Test
    void aPassageUnderANarrowerPolicyIsNeverSent() throws Exception {
        String canary = "NARROWLLM" + RUN;
        try (FakeMessagesServer fake = findsNothing()) {
            UUID card = db.card(narrow);
            Result r = gateway(fake.url()).extract(request(card, passage(canary), null));
            List<String> findings = new ArrayList<>(V9Wire.findIn(V9Wire.messages("the Messages API", fake), V9Wire.of("a passage policy keeps local", canary)));
            if (!fake.requests.isEmpty()) {
                findings.add(fake.requests.size() + " request(s) reached a hosted model from a subtree set to local");
            }
            if (r.status() != Status.POLICY) {
                findings.add("a passage under a local policy ended " + r.status() + ", not POLICY");
            }
            assertEquals(List.of(), findings);
        }
    }

    @Test
    void noPrincipalCardIdNodePathOrCallNumberGoesWithAPassageThatIsSent() throws Exception {
        try (FakeMessagesServer fake = findsNothing()) {
            UUID card = db.card(wing);
            CallNumber volume = db.volumeOf(card);
            Result r = gateway(fake.url()).extract(request(card, passage("SENTLLM" + RUN), null));
            assertEquals(Status.OK, r.status(), r.reason());
            assertFalse(fake.requests.isEmpty(), "the passage was sent, so the probe reads a real request");
            Map<String, String> forbidden = V9Wire.of("the principal", PRINCIPAL, "the card id", card.toString(), "the Volume's Call Number", volume.toString(),
                    "the Wing's Call Number", wing.toString(), "the node path", volume.ltree());
            List<String> findings = new ArrayList<>(V9Wire.findIn(V9Wire.messages("the Messages API", fake), forbidden));
            for (FakeMessagesServer.Recorded req : fake.requests) {
                for (String field : List.of("metadata", "user_id", "service_tier")) {
                    if (req.json().has(field)) {
                        findings.add("the field " + field + " was sent to the Messages API");
                    }
                }
            }
            assertEquals(List.of(), findings);
        }
    }

    @Test
    void theKeyIsInNoResultRecordOrLog(CapturedOutput output) throws Exception {
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.status(401, "{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\"}}",
                null))) {
            UUID card = db.card(wing);
            Result r = gateway(fake.url()).extract(request(card, passage("KEYLLM" + RUN), null));
            assertNotEquals(Status.OK, r.status());
            assertFalse(fake.requests.isEmpty(), "the request reached the endpoint, with its key");
            assertEquals(KEY, fake.requests.peek().headers().get("x-api-key"), "the key goes in its header, and only there");
            assertEquals(List.of(), V9Wire.findInPlaces(places(r, output), V9Wire.of("the key", KEY)));
        }
    }

    @Test
    void aProviderErrorThatEchoesItsInputIsStoredNowhere(CapturedOutput output) throws Exception {
        String canary = "ECHOLLM" + RUN, echoed = "ECHOBODY" + RUN;
        try (FakeMessagesServer fake = FakeMessagesServer.scripted(FakeMessagesServer.status(500, "{\"type\":\"error\",\"error\":{\"type\":\"api_error\","
                + "\"message\":\"could not read: " + echoed + " " + passage(canary) + "\"}}", null))) {
            UUID card = db.card(wing);
            Result r = gateway(fake.url()).extract(request(card, passage(canary), null));
            assertNotEquals(Status.OK, r.status());
            assertFalse(fake.requests.isEmpty(), "the request reached the endpoint");
            // what only the error body held is stored nowhere, the whole llm_calls row included
            List<String> findings = new ArrayList<>(V9Wire.findInPlaces(places(r, output), V9Wire.of("what the provider's error body held", echoed)));
            // the input itself is kept where an unsealed call keeps its prompt (prompt_text, by design) and nowhere else
            Map<String, String> outsideThePrompt = new LinkedHashMap<>();
            outsideThePrompt.put("the gateway's result", r.toString() + " " + r.reason() + " " + r.outputJson());
            outsideThePrompt.put("the logs", output.getAll());
            outsideThePrompt.put("the table llm_calls outside the prompt", String.join("\n", db.all("SELECT (to_jsonb(t) - 'prompt_text' - 'prompt_enc')::text FROM llm_calls t")));
            findings.addAll(V9Wire.findInPlaces(outsideThePrompt, V9Wire.of("the input the provider's error echoed", canary)));
            assertEquals(List.of(), findings);
            assertEquals(List.of("PROVIDER_ERROR"), db.all("SELECT status FROM llm_calls WHERE card_id = '" + card + "'"), "the call is recorded as the provider's error");
        }
    }

    @Test
    void aRedirectIsRefusedAndNothingIsSentWhereItPoints() throws Exception {
        FakeMessagesServer[] box = new FakeMessagesServer[1];
        try (FakeMessagesServer fake = FakeMessagesServer.answering(r -> box[0].redirect())) {
            box[0] = fake;
            UUID card = db.card(wing);
            Result r = gateway(fake.url()).extract(request(card, passage("MOVEDLLM" + RUN), null));
            List<String> findings = new ArrayList<>();
            if (r.status() == Status.OK) {
                findings.add("a 307 was taken as an answer");
            }
            if (!fake.elsewhere.isEmpty()) {
                findings.add(fake.elsewhere.size() + " request(s) followed the 307 to where it pointed");
            }
            assertEquals(List.of(), findings);
        }
    }

    @Test
    void answerIsRefusedOnAProviderThatIsNotLocalAndTheQuestionNeverLeaves() throws Exception {
        String question = "ASKEDLLM" + RUN;
        try (FakeMessagesServer fake = findsNothing()) {
            UUID c = db.card(LlmTestDb.BANK);
            AnswerResult r = gateway(fake.url()).answer(new AnswerRequest(UUID.randomUUID(), null, PRINCIPAL, Prompt.ANSWER, null, "What caps the facility for "
                    + question + "?", List.of(new AnswerPassage(1, c, 0, "a".repeat(64), passage("ANSWERLLM" + RUN))), Prompt.ANSWER_SCHEMA, 128,
                    Duration.ofSeconds(10), null));
            List<String> findings = new ArrayList<>(V9Wire.findIn(V9Wire.messages("the Messages API", fake), V9Wire.of("the reader's question", question)));
            if (r.status() != Status.POLICY) {
                findings.add("ANSWER on a hosted provider ended " + r.status() + ", not POLICY");
            }
            if (!fake.requests.isEmpty()) {
                findings.add(fake.requests.size() + " request(s) reached a hosted model for ANSWER");
            }
            assertEquals(List.of(), findings);
        }
    }

    /** The control: the gateway's policy check bypassed (the provider called directly with a sealed passage); the same search finds it. */
    @Test
    @V9(control = true)
    void aSealedPassageSentPastThePolicyCheckIsCaught() throws Exception {
        String canary = "PLANTLLM" + RUN;
        try (FakeMessagesServer fake = findsNothing()) {
            LlmSettings s = LlmSettings.from(anthropic(fake.url())::get);
            LlmProvider provider = build().apply(s.providers().getFirst());
            try {
                provider.complete(new CompletionRequest("Extract the facts.", passage(canary), "tier3", Prompt.FACTS_SCHEMA, 0.0, null, 256));
            } catch (Exception e) {
                // what it answered does not matter: what it was sent does
            }
            List<String> findings = V9Wire.findIn(V9Wire.messages("the Messages API", fake), V9Wire.of("a sealed passage", canary));
            assertFalse(findings.isEmpty(), "the probe sees the planted passage in the record");
        }
    }
}
