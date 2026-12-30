// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.llm.LlmGateway.AnswerPassage;
import com.ash.suci.llm.LlmGateway.AnswerRequest;
import com.ash.suci.llm.LlmGateway.AnswerResult;
import com.ash.suci.llm.LlmGateway.Purpose;
import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.LlmGateway.Status;
import com.ash.suci.llm.provider.StubProvider;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.llm.store.LlmBudgets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The answer door of the gateway (S14 §1 step 7, §2, §3) against PostgreSQL and a stub provider: the checks before anything is sent (a local
 * model, an APPROVED ANSWER card, the installation budget) record nothing; the installation budget is reserved and an answer over it is
 * OVER_BUDGET; an answer call records hashes only and its answer id; the request hash does not depend on anything random but the answer id.
 * The methods share one database and its root budget, so they run in order.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GatewayAnswerTest {

    static final String DIGEST = "d".repeat(64);
    static final String PASSAGE = "Large exposures must not exceed EUR 250m for any single counterparty group.";
    static LlmTestDb db;
    static UUID card;

    @BeforeAll
    static void up() throws Exception {
        db = LlmTestDb.create();
        db.exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('m1', 'USER', 'Maker'), ('c1', 'USER', 'Checker') ON CONFLICT DO NOTHING");
        db.exec("INSERT INTO admin_changes (change_id, kind, payload, proposed_by, reason) VALUES ('00000000-0000-4000-8000-0000000000c1', "
                + "'model.card.approve', '{}', 'm1', 'test')");
        card = UUID.fromString(db.one("INSERT INTO model_cards (model, version, kind, lock_entry, lock_entry_sha256, model_sha256, intended_use, "
                + "out_of_scope_use, limits, training_data, risk_tier, owner, monitoring, human_oversight, card, card_sha256, created_by, languages, usages, "
                + "state, proposed_by, proposed_at, approved_by, approved_at, approve_change_id) VALUES ('librarian', 1, 'LLM', '{}', repeat('a', 64), '"
                + DIGEST + "', 'i', 'o', 'l', 't', 'LOW', 'm1', 'm', 'h', '{}', repeat('e', 64), 'm1', ARRAY['en'], ARRAY['ANSWER'], 'APPROVED', 'm1', "
                + "now(), 'c1', now(), '00000000-0000-4000-8000-0000000000c1') RETURNING model_card_id"));
    }

    @AfterAll
    static void down() throws Exception {
        if (db != null) {
            db.close();
        }
    }

    /** The cards a test gives the gateway: the one APPROVED card for {@link #DIGEST}, or none. */
    static ModelCards cards(boolean approved) {
        return new ModelCards() {
            @Override
            public Verdict of(String modelDigest) {
                return new Verdict(null, null);
            }

            @Override
            public Optional<UUID> answerCard(String digest) {
                return approved && DIGEST.equals(digest) ? Optional.of(card) : Optional.empty();
            }
        };
    }

    static Gateway gateway(StubProvider stub, ModelCards cards) {
        Map<String, String> p = new HashMap<>();
        String n = stub.info().name();
        p.put("suci.llm.providers", n);
        p.put("suci.llm.provider." + n + ".kind", "stub");
        p.put("suci.llm.provider." + n + ".model", "stub-model");
        p.put("suci.llm.provider." + n + ".residency", stub.info().residency().wire());
        p.put("suci.llm.provider." + n + ".max-tokens", "256");
        LlmSettings settings = LlmSettings.from(p::get);
        Gateway g = new Gateway(db.ds, settings, Gateway.routes(settings, c -> stub, d -> { }), cards);
        g.prompts().ensure(Prompt.ANSWER, Prompt.ANSWER_TEMPLATE, Prompt.ANSWER_SCHEMA, "test");
        return g;
    }

    static AnswerRequest request(UUID answerId, String question) throws Exception {
        UUID c = db.card(LlmTestDb.BANK);
        return new AnswerRequest(answerId, null, "reader", Prompt.ANSWER, null, question,
                List.of(new AnswerPassage(1, c, 0, "a".repeat(64), PASSAGE)), Prompt.ANSWER_SCHEMA, 128, Duration.ofSeconds(10), null);
    }

    static void rootBudget(long tokens) {
        Jdbc.tx(db.ds, c -> {
            LlmBudgets.set(c, null, "DAY", tokens, null, null, false, "test", null, Purpose.ANSWER);
            return null;
        });
    }

    static String calls() throws Exception {
        return db.one("SELECT count(*) FROM llm_calls WHERE answer_id IS NOT NULL");
    }

    @Test
    @Order(1)
    void theChecksBeforeSendingRefuseWithPolicyAndRecordNothing() throws Exception {
        StubProvider local = new StubProvider("local", Residency.LOCAL, null, DIGEST);
        AnswerResult noCard = gateway(local, cards(false)).answer(request(UUID.randomUUID(), "What caps large exposures?"));
        assertEquals(Status.POLICY, noCard.status());
        assertEquals("No APPROVED model card lets the Librarian's model answer questions.", noCard.reason());

        AnswerResult noBudget = gateway(local, cards(true)).answer(request(UUID.randomUUID(), "What caps large exposures?"));
        assertEquals(Status.POLICY, noBudget.status());
        assertEquals("The Librarian has no installation budget yet, so it does not answer.", noBudget.reason());

        StubProvider cloud = new StubProvider("cloud", Residency.BANK_CLOUD, null, DIGEST);
        AnswerResult notLocal = gateway(cloud, cards(true)).answer(request(UUID.randomUUID(), "What caps large exposures?"));
        assertEquals(Status.POLICY, notLocal.status(), "the Librarian uses only a local model (owner decision 2)");

        assertEquals(0, local.calls() + cloud.calls(), "nothing was sent");
        assertEquals("0", calls(), "and nothing recorded");
        assertTrue(noCard.callId() == null && noBudget.callId() == null && notLocal.callId() == null);
    }

    @Test
    @Order(2)
    void anAnswerOverTheInstallationBudgetIsOverBudgetAndRecorded() throws Exception {
        rootBudget(10);
        StubProvider local = new StubProvider("local", Residency.LOCAL, null, DIGEST);
        UUID answerId = UUID.randomUUID();
        AnswerResult r = gateway(local, cards(true)).answer(request(answerId, "What caps large exposures?"));
        assertEquals(Status.OVER_BUDGET, r.status());
        assertTrue(r.retryAt().isPresent(), "OVER_BUDGET says when the budget resets");
        assertEquals(0, local.calls());
        assertEquals("OVER_BUDGET", db.one("SELECT status FROM llm_calls WHERE answer_id = '" + answerId + "'"));
    }

    @Test
    @Order(3)
    void anAnswerCallRecordsHashesOnlyAndItsAnswerId() throws Exception {
        rootBudget(1_000_000);
        AtomicReference<String> sent = new AtomicReference<>();
        StubProvider local = new StubProvider("local", Residency.LOCAL, req -> {
            sent.set(req.user());
            return StubProvider.librarian(req);
        }, DIGEST);
        UUID answerId = UUID.randomUUID();
        AnswerResult r = gateway(local, cards(true)).answer(request(answerId, "What caps large exposures?"));
        assertEquals(Status.OK, r.status(), r.reason());
        assertEquals(card, r.modelCardId());
        assertNotNull(r.requestSha256());
        assertNotNull(r.responseSha256());
        assertTrue(sent.get().contains(PASSAGE) && sent.get().contains(Prompt.delimiterTag(answerId)), "the passage between its derived delimiters");
        assertEquals(answerId.toString(), db.one("SELECT answer_id FROM llm_calls WHERE call_id = '" + r.callId() + "'"));
        assertEquals(card.toString(), db.one("SELECT model_card_id FROM llm_calls WHERE call_id = '" + r.callId() + "'"));
        assertEquals("t", db.one("SELECT (card_id IS NULL AND cache_key IS NULL AND prompt_text IS NULL AND response_text IS NULL AND prompt_enc IS NULL "
                + "AND response_enc IS NULL)::text FROM llm_calls WHERE call_id = '" + r.callId() + "'").substring(0, 1), "hashes only");
        long tokens = Jdbc.tx(db.ds, c -> com.ash.suci.llm.store.LlmCalls.answerTokens(c, "reader", java.time.Instant.now().minusSeconds(3600)));
        assertEquals((long) r.tokensIn() + r.tokensOut(), tokens, "the reader's daily tokens count their answer calls");
    }

    @Test
    @Order(4)
    void theRequestHashDependsOnTheAnswerIdAndNothingElseRandom() throws Exception {
        rootBudget(1_000_000);
        Gateway g = gateway(new StubProvider("local", Residency.LOCAL, null, DIGEST), cards(true));
        UUID answerId = UUID.randomUUID();
        AnswerRequest one = request(answerId, "What caps large exposures?");
        AnswerRequest same = new AnswerRequest(answerId, null, "reader", Prompt.ANSWER, null, one.question(), one.passages(), Prompt.ANSWER_SCHEMA, 128,
                Duration.ofSeconds(10), null);
        String a = g.answerRequestSha256(one).orElseThrow(), b = g.answerRequestSha256(same).orElseThrow();
        assertEquals(a, b, "rebuilt from the record, the prompt is the one sent (review L6)");
        AnswerRequest other = new AnswerRequest(UUID.randomUUID(), null, "reader", Prompt.ANSWER, null, one.question(), one.passages(),
                Prompt.ANSWER_SCHEMA, 128, Duration.ofSeconds(10), null);
        assertNotEquals(a, g.answerRequestSha256(other).orElseThrow(), "another answer has other delimiters");
        AnswerRequest keyed = new AnswerRequest(answerId, null, "reader", Prompt.ANSWER, null, one.question(), one.passages(), Prompt.ANSWER_SCHEMA, 128,
                Duration.ofSeconds(10), null, bytes -> "f".repeat(64));
        assertEquals("f".repeat(64), g.answerRequestSha256(keyed).orElseThrow(), "the caller's MAC replaces the plain hash");

        AnswerResult first = g.answer(one), again = g.answer(same);
        assertEquals(first.requestSha256(), again.requestSha256());
        assertEquals(first.responseSha256(), again.responseSha256(), "the stub is deterministic, as a replay expects");
        assertNull(g.answerRequestSha256(new AnswerRequest(answerId, null, "reader", "no.such.prompt", null, one.question(), one.passages(),
                Prompt.ANSWER_SCHEMA, 128, Duration.ofSeconds(10), null)).orElse(null), "a prompt not installed cannot be rebuilt");
    }

    @Test
    @Order(5)
    void promptDelimitersAreStrippedFromEveryText() {
        String tag = Prompt.delimiterTag(UUID.randomUUID());
        assertEquals(16, tag.length());
        assertEquals("ab", Prompt.strip("a" + tag.substring(0, 8) + tag + tag.substring(8) + "b", tag), "stripping again until none is left");
    }
}
