// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.llm.LlmGateway.AnswerPassage;
import com.ash.suci.llm.LlmGateway.AnswerRequest;
import com.ash.suci.llm.LlmGateway.AnswerResult;
import com.ash.suci.llm.LlmGateway.Purpose;
import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.LlmGateway.Status;
import com.ash.suci.llm.change.Payloads;
import com.ash.suci.llm.provider.StubProvider;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.llm.store.LlmBudgets;
import com.ash.suci.llm.store.LlmPolicies;
import com.ash.suci.persistence.PgDirectory;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The two purposes of a language model (S14 §0): ANSWER (the Librarian) is off everywhere by default, also where EXTRACT is on; each purpose
 * has its own policies and budgets, and the extract path reads only its own, as before; a lock of either purpose closes the Librarian below
 * it; the Librarian goes to a local model only; the maker-checker payload carries the purpose and an EXTRACT payload is unchanged. And the
 * answer door's contract: until it is built, every gateway refuses with POLICY and records nothing.
 */
class LlmPurposeTest {

    static LlmTestDb db;

    @BeforeAll
    static void up() throws Exception {
        db = LlmTestDb.create();
    }

    @AfterAll
    static void down() throws Exception {
        if (db != null) {
            db.close();
        }
    }

    static CallNumber wing(String name) throws Exception {
        CallNumber w = CallNumber.parse("ou=" + name + ",o=Bank");
        new PgDirectory(db.ds).add(w, NodeType.WING, name);
        return w;
    }

    static void policy(CallNumber node, LlmPolicies.Policy p, Purpose purpose) {
        Jdbc.tx(db.ds, c -> {
            LlmPolicies.set(c, node, p, "test", null, purpose);
            return null;
        });
    }

    static LlmPolicies.Effective effective(CallNumber at, Purpose purpose) {
        return Jdbc.tx(db.ds, c -> LlmPolicies.effective(c, at, purpose));
    }

    static final LlmPolicies.Policy ON = new LlmPolicies.Policy(true, Residency.LOCAL, false, false);
    static final LlmPolicies.Policy LOCKED = new LlmPolicies.Policy(false, Residency.LOCAL, true, false);

    @Test
    void theLibrarianIsOffEverywhereByDefaultEvenWhereTier3IsOn() throws Exception {
        CallNumber w = wing("Quiet");
        CallNumber volume = db.volumeOf(db.card(w));
        assertFalse(effective(volume, Purpose.ANSWER).enabled(), "no policy at all: off");
        assertTrue(effective(volume, Purpose.ANSWER).from().isEmpty());
        policy(w, new LlmPolicies.Policy(true, Residency.BANK_CLOUD, false, true), Purpose.EXTRACT);
        assertTrue(effective(volume, Purpose.EXTRACT).enabled(), "Tier 3 is on here");
        assertFalse(effective(volume, Purpose.ANSWER).enabled(), "an EXTRACT policy never turns the Librarian on");
        assertTrue(effective(volume, Purpose.ANSWER).from().isEmpty());
        assertEquals(List.of("EXTRACT"), db.all("SELECT purpose FROM llm_policies WHERE scope_path = '" + w.ltree() + "'"));

        Gateway g = GatewayTest.gateway(db.ds, Map.of(), new StubProvider("local", Residency.LOCAL));
        assertTrue(g.enabledFor(volume), "the extract path as before");
        assertFalse(g.answersAt(volume));
        AnswerResult r = g.answer(request(volume));
        assertEquals(Status.POLICY, r.status());
        assertNull(r.callId(), "nothing recorded");
        assertTrue(r.reason().endsWith(".") && Character.isUpperCase(r.reason().charAt(0)), "one sentence: " + r.reason());
        assertEquals(Status.POLICY, LlmGateway.OFF.answer(request(volume)).status());
        assertFalse(LlmGateway.OFF.answersAt(volume));
        assertEquals("0", db.one("SELECT count(*) FROM llm_calls WHERE answer_id IS NOT NULL"));
    }

    @Test
    void eachPurposeHasItsOwnPoliciesAndALockOfEitherClosesTheLibrarian() throws Exception {
        CallNumber w = wing("Open");
        CallNumber volume = db.volumeOf(db.card(w));
        policy(w, ON, Purpose.ANSWER);
        assertTrue(effective(volume, Purpose.ANSWER).enabled(), "turned on for its subtree");
        assertEquals(Optional.of(w.toString()), effective(volume, Purpose.ANSWER).from());
        assertFalse(effective(volume, Purpose.EXTRACT).enabled(), "an ANSWER policy never turns Tier 3 on");

        // narrowing applies at once, widening waits for a second person: the same rule for both purposes
        Jdbc.tx(db.ds, c -> {
            assertFalse(LlmPolicies.widens(LlmPolicies.effective(c, w, Purpose.ANSWER), LlmPolicies.own(c, w, false, Purpose.ANSWER), LlmPolicies.Policy.OFF));
            assertTrue(LlmPolicies.widens(LlmPolicies.effective(c, w, Purpose.EXTRACT), LlmPolicies.own(c, w, false, Purpose.EXTRACT), ON));
            return null;
        });

        CallNumber mnpi = CallNumber.parse("ou=Deal,ou=Open,o=Bank");
        new PgDirectory(db.ds).add(mnpi, NodeType.STACK, "Deal");
        CallNumber inside = db.volumeOf(db.card(mnpi));
        policy(mnpi, LOCKED, Purpose.EXTRACT);
        LlmPolicies.Effective closed = effective(inside, Purpose.ANSWER);
        assertFalse(closed.enabled(), "an EXTRACT lock closes the Librarian below it");
        assertEquals(Optional.of(mnpi.toString()), closed.lockedAt());
        assertTrue(effective(volume, Purpose.ANSWER).enabled(), "and nothing beside it");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> policy(inside, ON, Purpose.ANSWER));
        assertEquals("The Librarian is locked off above " + inside + ", so it cannot be turned on there.", e.getMessage());

        assertThrows(IllegalArgumentException.class, () -> policy(w, new LlmPolicies.Policy(true, Residency.BANK_CLOUD, false, false), Purpose.ANSWER),
                "the Librarian uses only a local model (owner decision 2)");
        assertThrows(IllegalArgumentException.class, () -> policy(w, new LlmPolicies.Policy(true, Residency.LOCAL, false, true), Purpose.ANSWER),
                "and has no after-publish queue");

        policy(w, LlmPolicies.Policy.OFF, Purpose.ANSWER);
        assertFalse(effective(volume, Purpose.ANSWER).enabled(), "turned off at once");
        assertEquals("1", db.one("SELECT count(*) FROM llm_policies WHERE scope_path = '" + w.ltree() + "' AND purpose = 'ANSWER' AND tx_to IS NULL"));
    }

    @Test
    void budgetsAreCountedPerPurposeAndTheExtractPathSeesOnlyItsOwn() throws Exception {
        CallNumber w = wing("Counted");
        CallNumber volume = db.volumeOf(db.card(w));
        Jdbc.tx(db.ds, c -> {
            LlmBudgets.set(c, w, "DAY", 1_000L, null, null, false, "test", null, Purpose.ANSWER);
            return null;
        });
        assertEquals(List.of(), Jdbc.tx(db.ds, c -> LlmBudgets.covering(c, volume)), "the extract path does not see an ANSWER budget");
        assertEquals(1, Jdbc.tx(db.ds, c -> LlmBudgets.covering(c, volume, Purpose.ANSWER)).size());
        assertEquals(List.of(), Jdbc.tx(db.ds, c -> LlmBudgets.at(c, w)));
        LlmBudgets budgets = new LlmBudgets(db.ds);
        LlmBudgets.Reservation extract = budgets.reserve(volume, 5_000, null, null, Duration.ofMinutes(5));
        assertTrue(extract.granted(), "Tier 3 is not held by the Librarian's budget");
        budgets.release(extract.reservationId().orElseThrow(), null);
        LlmBudgets.Reservation answer = budgets.reserve(volume, 5_000, null, null, Duration.ofMinutes(5), Purpose.ANSWER);
        assertFalse(answer.granted(), "the Librarian is");
        assertTrue(answer.retryAt().isPresent());
        assertTrue(budgets.reserve(volume, 500, null, null, Duration.ofMinutes(5), Purpose.ANSWER).granted());
    }

    @Test
    void theChangePayloadCarriesThePurposeAndAnExtractPayloadIsUnchanged() {
        Payloads.PolicySet extract = Payloads.policy("{\"node\":\"ou=Risk,o=Bank\",\"enabled\":true,\"maxResidency\":\"bank-cloud\"}");
        assertEquals(Purpose.EXTRACT, extract.purpose());
        assertFalse(extract.json().contains("purpose"), "an EXTRACT payload reads and hashes as before S14");
        assertEquals(extract.json(), new Payloads.PolicySet(extract.node(), extract.policy()).json());
        Payloads.PolicySet answer = Payloads.policy("{\"node\":\"ou=Risk,o=Bank\",\"purpose\":\"ANSWER\",\"enabled\":true}");
        assertEquals(Purpose.ANSWER, answer.purpose());
        assertTrue(answer.json().contains("\"purpose\":\"ANSWER\""));
        assertEquals(answer, Payloads.policy(answer.json()), "it reads back");
        for (String bad : List.of("{\"node\":\"ou=Risk,o=Bank\",\"purpose\":\"ANSWER\",\"enabled\":true,\"maxResidency\":\"external\"}",
                "{\"node\":\"ou=Risk,o=Bank\",\"purpose\":\"ANSWER\",\"enabled\":true,\"queueAfterPublish\":true}",
                "{\"node\":\"ou=Risk,o=Bank\",\"purpose\":\"CHAT\",\"enabled\":true}")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Payloads.policy(bad), bad);
            assertTrue(e.getMessage().endsWith(".") && !e.getMessage().contains("\n"), "one sentence: " + e.getMessage());
        }
        Payloads.BudgetSet b = Payloads.budget("{\"purpose\":\"ANSWER\",\"period\":\"DAY\",\"maxTokens\":1000}");
        assertEquals(Purpose.ANSWER, b.purpose());
        assertEquals(null, b.node(), "the installation's budget");
        assertThrows(IllegalArgumentException.class, () -> Payloads.budget("{\"node\":\"o=Bank\",\"purpose\":\"ANSWER\",\"period\":\"DAY\",\"maxTokens\":1000}"),
                "no ANSWER budget at a node until per-Shelf budgets exist (Fable L11)");
        assertEquals(b, Payloads.budget(b.json()));
        assertFalse(Payloads.budget("{\"node\":\"o=Bank\",\"period\":\"DAY\",\"maxTokens\":1000}").json().contains("purpose"));
    }

    /**
     * The bytes an EXTRACT payload had before S14 (Fable L2): canonical JSON and SHA-256 as the s13-batch code writes them (sorted keys, no
     * spaces, nulls kept). A proposal made before the purpose existed must still read, and approve, against the same hash.
     */
    @Test
    void anExtractPayloadKeepsItsPreS14Bytes() {
        String policy = "{\"enabled\":true,\"locked\":false,\"maxResidency\":\"bank-cloud\",\"node\":\"ou=Risk,o=Bank\",\"queueAfterPublish\":false}";
        String json = Payloads.policy("{\"node\":\"ou=Risk,o=Bank\",\"enabled\":true,\"maxResidency\":\"bank-cloud\"}").json();
        assertEquals(policy, json);
        assertEquals("b1adadfff9940921e9d3f2b82ebc3fe676778b5fb15ef3be3526d9fc68a45133", Hashes.sha256(json));
        String budget = "{\"currency\":null,\"maxCost\":null,\"maxTokens\":1000,\"node\":\"o=Bank\",\"period\":\"DAY\",\"remove\":false}";
        String b = Payloads.budget("{\"node\":\"o=Bank\",\"period\":\"DAY\",\"maxTokens\":1000}").json();
        assertEquals(budget, b);
        assertEquals("a07d3c1310567b16520f9be6fa372337c0aac3fb3531dcc1b5266826a449682f", Hashes.sha256(b));
    }

    @Test
    void anAnswerRequestNumbersItsPassagesAndNeverPrintsThem() {
        CallNumber at = CallNumber.parse("o=Bank");
        AnswerPassage p1 = new AnswerPassage(1, UUID.randomUUID(), 0, "a".repeat(64), "SECRET PASSAGE");
        AnswerPassage p2 = new AnswerPassage(2, UUID.randomUUID(), 3, "b".repeat(64), "SECRET PASSAGE");
        AnswerRequest r = new AnswerRequest(UUID.randomUUID(), at, "u1", "librarian", null, "SECRET QUESTION", List.of(p1, p2), "{}", 600,
                Duration.ofSeconds(30), null);
        assertFalse(r.toString().contains("SECRET"), r.toString());
        assertFalse(p1.toString().contains("SECRET"));
        assertThrows(IllegalArgumentException.class, () -> new AnswerRequest(UUID.randomUUID(), at, "u1", "librarian", null, "q", List.of(p2, p1), "{}",
                600, Duration.ofSeconds(30), null), "numbered 1..n in prompt order");
        assertThrows(IllegalArgumentException.class, () -> new AnswerRequest(UUID.randomUUID(), at, "u1", "librarian", null, "q", List.of(), "{}",
                600, Duration.ofSeconds(30), null), "no passage: the pipeline refuses without a call");
        assertThrows(IllegalArgumentException.class, () -> AnswerResult.refused(null, Status.OK, Optional.empty(), "x"));
        assertThrows(IllegalArgumentException.class, () -> new AnswerResult(null, Status.OK, "{}", null, null, null, null, null, null, null, null, null,
                null, 0, 0, Optional.empty(), null), "an OK answer has its call and hash");
        new AnswerRequest(UUID.randomUUID(), null, "u1", "librarian", 1, "q", List.of(p1), "{}", 600, Duration.ofSeconds(30), UUID.randomUUID());
    }

    static AnswerRequest request(CallNumber at) {
        return new AnswerRequest(UUID.randomUUID(), at, "u1", "librarian", null, "What is the facility cap?",
                List.of(new AnswerPassage(1, UUID.randomUUID(), 0, "a".repeat(64), "The facility is capped at EUR 5,000,000.")), "{}", 600,
                Duration.ofSeconds(30), null);
    }
}
