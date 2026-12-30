// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.llm.LlmGateway.AnswerPassage;
import com.ash.suci.llm.LlmGateway.AnswerRequest;
import com.ash.suci.llm.LlmGateway.AnswerResult;
import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.LlmGateway.Result;
import com.ash.suci.llm.LlmGateway.Status;
import com.ash.suci.llm.provider.AnthropicProvider;
import com.ash.suci.llm.provider.StubProvider;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.LlmProvider;
import com.ash.suci.llm.spi.ProviderException;
import com.ash.suci.llm.spi.ProviderInfo;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.llm.store.LlmPolicies;
import com.ash.suci.persistence.PgDirectory;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The hosted LLM adapter behind the gateway (S15 §4, §7) against PostgreSQL and {@link FakeMessagesServer}: EXTRACT through the Messages API
 * gives the same checked output as the stub; the evidence names the pinned identity; the model card gate holds a digest without a card before
 * anything is sent; and ANSWER is refused on a hosted route, in code, whatever its residency says.
 */
class HostedGatewayTest {

    static final String MODEL = "claude-sonnet-4-6";
    static final String PASSAGE = "The facility is capped at EUR 5,000,000 for the borrower; the arrangement fee is USD 1200 and the margin 2.5%.";
    static LlmTestDb db;
    static CallNumber wing;

    @BeforeAll
    static void up() throws Exception {
        db = LlmTestDb.create();
        wing = CallNumber.parse("ou=Hosted,o=Bank");
        new PgDirectory(db.ds).add(wing, com.ash.suci.core.directory.NodeType.WING, "Hosted");
        Jdbc.tx(db.ds, c -> {
            LlmPolicies.set(c, wing, new LlmPolicies.Policy(true, Residency.BANK_CLOUD, false, false), "test", null);
            return null;
        });
    }

    @AfterAll
    static void down() throws Exception {
        if (db != null) {
            db.close();
        }
    }

    /** A gateway over one provider named {@code name}, configured by {@code settings} and built by {@code build}. */
    static Gateway gateway(Map<String, String> settings, Function<LlmSettings.Provider, LlmProvider> build, ModelCards cards) {
        LlmSettings s = LlmSettings.from(settings::get);
        Gateway g = new Gateway(db.ds, s, Gateway.routes(s, build, d -> { }), cards);
        g.prompts().ensure(Prompt.FACTS, Prompt.FACTS_TEMPLATE, Prompt.FACTS_SCHEMA, "test");
        g.prompts().ensure(Prompt.ANSWER, Prompt.ANSWER_TEMPLATE, Prompt.ANSWER_SCHEMA, "test");
        return g;
    }

    static Map<String, String> anthropic(String url, String model) {
        Map<String, String> p = new HashMap<>();
        p.put("suci.llm.providers", "claude");
        p.put("suci.llm.provider.claude.kind", "anthropic");
        p.put("suci.llm.provider.claude.residency", "bank-cloud");
        p.put("suci.llm.provider.claude.base-url", url);
        p.put("suci.llm.provider.claude.model", model);
        p.put("suci.llm.provider.claude.max-tokens", "256");
        return p;
    }

    static Map<String, String> stub(String name, Residency r) {
        Map<String, String> p = new HashMap<>();
        p.put("suci.llm.providers", name);
        p.put("suci.llm.provider." + name + ".kind", "stub");
        p.put("suci.llm.provider." + name + ".model", "stub-model");
        p.put("suci.llm.provider." + name + ".residency", r.wire());
        p.put("suci.llm.provider." + name + ".max-tokens", "256");
        return p;
    }

    /** A Messages server that answers as the stub does: the stub's default answer to the system and user texts it was sent. */
    static FakeMessagesServer likeTheStub() throws Exception {
        return FakeMessagesServer.answering(r -> {
            JsonNode sent = r.json();
            CompletionRequest asked = new CompletionRequest(sent.get("system").asText(), sent.get("messages").get(0).get("content").asText(), "tier3",
                    sent.get("output_config").get("format").get("schema").toString(), 0.0, null, sent.get("max_tokens").asInt());
            Completion c = StubProvider.amounts(asked);
            return FakeMessagesServer.message(sent.get("model").asText(), c.text(), "end_turn", c.tokensIn(), c.tokensOut());
        });
    }

    static Function<LlmSettings.Provider, LlmProvider> anthropicBuild() {
        return p -> new AnthropicProvider(p, Duration.ofSeconds(2), Duration.ofSeconds(5));
    }

    @Test
    void extractThroughTheMessagesApiGivesTheStubsCheckedOutput() throws Exception {
        UUID viaStub = db.card(wing), viaHosted = db.card(wing);
        StubProvider stub = new StubProvider("cloud", Residency.BANK_CLOUD);
        Result expected = gateway(stub("cloud", Residency.BANK_CLOUD), p -> stub, ModelCards.NONE)
                .extract(new LlmGateway.Request(viaStub, db.volumeOf(viaStub), "tester", Prompt.FACTS, PASSAGE, Prompt.FACTS_SCHEMA));
        assertEquals(Status.OK, expected.status(), expected.reason());

        try (FakeMessagesServer fake = likeTheStub()) {
            Gateway g = gateway(anthropic(fake.url(), MODEL), anthropicBuild(), ModelCards.NONE);
            Result got = g.extract(new LlmGateway.Request(viaHosted, db.volumeOf(viaHosted), "tester", Prompt.FACTS, PASSAGE, Prompt.FACTS_SCHEMA));
            assertEquals(Status.OK, got.status(), got.reason());
            assertEquals(expected.outputJson(), got.outputJson(), "the same grounded items through the hosted path as through the stub");
            assertEquals(1, fake.requests.size());
            assertTrue(fake.requests.peek().body().contains("EUR 5,000,000"), "the passage was what was sent");

            String row = "FROM llm_calls WHERE call_id = '" + got.callId() + "'";
            assertEquals("claude", db.one("SELECT provider " + row));
            assertEquals(MODEL, db.one("SELECT model " + row));
            assertEquals(AnthropicProvider.identity(MODEL), db.one("SELECT model_digest " + row), "the evidence names the pinned identity");
            assertEquals("bank-cloud", db.one("SELECT residency " + row));
            assertEquals("{\"seed\": null, \"maxTokens\": 256, \"temperature\": null}", db.one("SELECT params::text " + row),
                    "neither a seed nor a temperature is claimed: none was sent (review B2)");
            assertNotNull(db.one("SELECT tokens_in " + row));

            Result again = g.extract(new LlmGateway.Request(viaHosted, db.volumeOf(viaHosted), "tester", Prompt.FACTS, PASSAGE, Prompt.FACTS_SCHEMA));
            assertTrue(again.replayed(), "replayed from the record");
            assertEquals(1, fake.requests.size(), "a replay sends nothing");
            assertEquals(got.outputJson(), again.outputJson());
        }
    }

    @Test
    void theCardGateHoldsADigestWithoutACardBeforeAnythingIsSent() throws Exception {
        String approved = AnthropicProvider.identity(MODEL);
        ModelCards cards = digest -> approved.equals(digest) ? new ModelCards.Verdict(null, null)
                : new ModelCards.Verdict(null, "No APPROVED model card covers this Tier 3 model.");
        try (FakeMessagesServer fake = likeTheStub()) {
            UUID card = db.card(wing);
            Result held = gateway(anthropic(fake.url(), "claude-opus-4-6"), anthropicBuild(), cards)
                    .extract(new LlmGateway.Request(card, db.volumeOf(card), "tester", Prompt.FACTS, PASSAGE, Prompt.FACTS_SCHEMA));
            assertEquals(Status.POLICY, held.status(), "another pinned model is another identity, with no card");
            assertTrue(fake.requests.isEmpty(), "held before anything is sent");

            UUID other = db.card(wing);
            Result ok = gateway(anthropic(fake.url(), MODEL), anthropicBuild(), cards)
                    .extract(new LlmGateway.Request(other, db.volumeOf(other), "tester", Prompt.FACTS, PASSAGE, Prompt.FACTS_SCHEMA));
            assertEquals(Status.OK, ok.status(), ok.reason());
            assertEquals(1, fake.requests.size());
        }
    }

    /** A cloud API that its configuration calls local: the gateway must not believe it. */
    static LlmProvider hostedButCalledLocal(StubProvider behind) {
        return new LlmProvider() {
            @Override
            public ProviderInfo info() {
                return behind.info();
            }

            @Override
            public Completion complete(CompletionRequest request) throws ProviderException {
                return behind.complete(request);
            }

            @Override
            public boolean hosted() {
                return true;
            }
        };
    }

    static AnswerRequest question() throws Exception {
        UUID c = db.card(LlmTestDb.BANK);
        return new AnswerRequest(UUID.randomUUID(), null, "reader", Prompt.ANSWER, null, "What caps the facility?",
                List.of(new AnswerPassage(1, c, 0, "a".repeat(64), PASSAGE)), Prompt.ANSWER_SCHEMA, 128, Duration.ofSeconds(10), null);
    }

    @Test
    void answerIsRefusedOnAHostedRouteWhateverItsResidency() throws Exception {
        String before = db.one("SELECT count(*) FROM llm_calls WHERE answer_id IS NOT NULL");
        try (FakeMessagesServer fake = likeTheStub()) {
            Gateway g = gateway(anthropic(fake.url(), MODEL), anthropicBuild(), ModelCards.NONE);
            AnswerResult r = g.answer(question());
            assertEquals(Status.POLICY, r.status());
            assertEquals("The Librarian answers only with a local model, and every model on this node is hosted or not local.", r.reason());
            assertTrue(fake.requests.isEmpty(), "the reader's question never leaves through the Librarian");
            assertTrue(!g.answersAt(LlmTestDb.BANK), "nowhere does a hosted model answer");
        }

        StubProvider behind = new StubProvider("called-local", Residency.LOCAL);
        Gateway g = gateway(stub("called-local", Residency.LOCAL), p -> hostedButCalledLocal(behind), ModelCards.NONE);
        AnswerResult r = g.answer(question());
        assertEquals(Status.POLICY, r.status(), "a hosted provider never answers, even when its configuration says local");
        assertEquals(0, behind.calls());
        assertEquals(before, db.one("SELECT count(*) FROM llm_calls WHERE answer_id IS NOT NULL"), "refused before sending: nothing recorded");

        // nor does it take a passage that must stay local
        CallNumber localOnly = CallNumber.parse("ou=LocalOnly,o=Bank");
        new PgDirectory(db.ds).add(localOnly, com.ash.suci.core.directory.NodeType.WING, "LocalOnly");
        Jdbc.tx(db.ds, c -> {
            LlmPolicies.set(c, localOnly, new LlmPolicies.Policy(true, Residency.LOCAL, false, false), "test", null);
            return null;
        });
        UUID card = db.card(localOnly);
        Result kept = g.extract(new LlmGateway.Request(card, db.volumeOf(card), "tester", Prompt.FACTS, PASSAGE, Prompt.FACTS_SCHEMA));
        assertEquals(Status.POLICY, kept.status());
        assertEquals(0, behind.calls(), "zero bytes to a hosted provider from a subtree set to local");
    }
}
