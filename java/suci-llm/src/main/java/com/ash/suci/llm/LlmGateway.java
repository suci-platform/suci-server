// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import com.ash.suci.core.CallNumber;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The Tier 3 gateway (Sprint 10, §2): the one door through which a passage of an Edition reaches a language model. Built by the s10-llm
 * lane; this is its contract with the Dock ({@code extract3}) and the API ({@code POST /api/v1/editions/{id}/extract3}, {@code llm.use}).
 *
 * <p>Whatever the implementation, a call goes through these steps in order, and each refusal is recorded in {@code llm_calls} with its
 * status: the policy nearest the Edition's node (off by default; ENVELOPE Editions only {@code local}; {@code POLICY}), the replay cache of
 * this Edition only (a replay costs nothing, so it is looked up before the budgets), the budgets that cover it, reserved before any network
 * call ({@code OVER_BUDGET}, with when it resets), redaction for any provider that is not local, the provider (no tools, a fixed template,
 * temperature 0; {@code TIMEOUT}, {@code PROVIDER_ERROR}, or {@code POLICY} when the model refuses), the answer's JSON Schema
 * ({@code INVALID_OUTPUT}) and span grounding (an item whose quoted span is not in the passage verbatim, or whose value is not in its
 * span, is dropped).
 *
 * <p>Sprint 14 adds the Librarian's door, {@link #answer}: a second purpose with its own policies, budgets and record, beside
 * {@link #extract}, which it leaves as it was (see {@link AnswerRequest}).
 */
public interface LlmGateway {

    /** Maker-checker kinds (admin_changes.kind): widening a policy or setting a budget needs a second person; narrowing applies at once. */
    String POLICY_SET = "llm.policy.set";
    String BUDGET_SET = "llm.budget.set";
    /** Permissions: run Tier 3 on Editions in a subtree; propose policies and budgets. */
    String USE = "llm.use";
    String MANAGE = "llm.manage";
    /** Audit action (Sprint 13): a node started, or failed to start, its bundled model; ALLOWED, DENIED (memory short, pins differ) or FAILED. */
    String MODEL_LOAD = "llm.model.load";
    /** The {@code work_queue} kind (Sprint 13) that runs Tier 3 again on Editions with no run under the provider and prompt now in use. */
    String REEXTRACT = "tier3.reextract";
    /** Permission (Sprint 14): ask the Librarian; readers, writers and curators hold it, the agent role does not. */
    String ASK = "librarian.ask";
    /** The {@code work_queue} kind (Sprint 14) that forgets the sealed text of answers past retention ({@code librarian_expire}). */
    String EXPIRE = "librarian.expire";

    /**
     * What a model is used for (Sprint 14); the schema's {@code purpose} on {@code llm_policies} and {@code llm_budgets}, and a usage on
     * {@code model_cards}. Each purpose has its own policies, off where none is set.
     */
    enum Purpose {
        /** Tier 3: structured items out of one passage of one Edition ({@link #extract}). */
        EXTRACT,
        /** The Librarian: a reader's question over passages LibrarySearch gave that reader ({@link #answer}). Local models only. */
        ANSWER
    }

    /** How far a passage may travel; the schema's {@code max_residency}. Ordered from nearest to furthest. */
    enum Residency {
        LOCAL("local"), BANK_CLOUD("bank-cloud"), EXTERNAL("external");

        private final String wire;

        Residency(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        public static Residency of(String wire) {
            for (Residency r : values()) {
                if (r.wire.equals(wire)) {
                    return r;
                }
            }
            throw new IllegalArgumentException("there is no residency class " + wire);
        }
    }

    /** The outcome of a call; the schema's {@code llm_calls.status}. */
    enum Status {
        OK, POLICY, OVER_BUDGET, INVALID_OUTPUT, TIMEOUT, PROVIDER_ERROR
    }

    /**
     * One extraction over one passage of one Edition.
     *
     * @param cardId        the Edition (the replay cache never crosses Editions)
     * @param at            the Edition's Volume: the policy and budgets are the ones covering it
     * @param principal     who asks (the Dock for the after-publish queue)
     * @param promptId      the template in {@code llm_prompts}, at its newest version
     * @param passage       the text the model reads; quoted spans must be found in it verbatim
     * @param outputSchema  the JSON Schema the answer must meet, derived from the bound shapes
     * @param sealer        the Edition key's sealer for an ENVELOPE Edition (its evidence is sealed, and it may use only {@code local});
     *                      null for protection NONE
     * @param sensitive     texts a provider that is not local must never see (Tier 1 identifiers, Tier 2 PERSON mentions)
     * @param generation    the run this call belongs to; a replayed answer keeps the generation it was recorded in
     * @param lang          the passage's language as the document's front matter gives it (null or {@code und}: unknown); it decides how
     *                      numbers are read when a value is grounded in its span
     */
    record Request(UUID cardId, CallNumber at, String principal, String promptId, String passage, String outputSchema, Sealer sealer,
            List<String> sensitive, int generation, String lang) {
        public Request {
            Objects.requireNonNull(cardId, "cardId");
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(principal, "principal");
            Objects.requireNonNull(promptId, "promptId");
            Objects.requireNonNull(passage, "passage");
            Objects.requireNonNull(outputSchema, "outputSchema");
            sensitive = sensitive == null ? List.of() : List.copyOf(sensitive);
            if (generation < 1) {
                throw new IllegalArgumentException("a generation is counted from 1");
            }
        }

        /** Of unknown language. */
        public Request(UUID cardId, CallNumber at, String principal, String promptId, String passage, String outputSchema, Sealer sealer,
                List<String> sensitive, int generation) {
            this(cardId, at, principal, promptId, passage, outputSchema, sealer, sensitive, generation, null);
        }

        /** A protection NONE request with nothing to redact, in the first generation. */
        public Request(UUID cardId, CallNumber at, String principal, String promptId, String passage, String outputSchema) {
            this(cardId, at, principal, promptId, passage, outputSchema, null, List.of(), 1, null);
        }

        /** Never prints the passage or the sensitive texts. */
        @Override
        public String toString() {
            return "Request[card=" + cardId + ", at=" + at + ", prompt=" + promptId + ", generation=" + generation + "]";
        }
    }

    /**
     * What a call gave.
     *
     * @param callId     its row in {@code llm_calls}
     * @param outputJson the grounded items (JSON), only when {@code status} is OK
     * @param replayed   the answer came from the replay cache
     * @param retryAt    for OVER_BUDGET: when the tightest exhausted budget resets
     * @param generation the generation of the answer (a replay keeps the recorded one)
     * @param reason     for a refusal, one plain sentence (never quoting the passage or the answer)
     */
    record Result(UUID callId, Status status, String outputJson, boolean replayed, Optional<Instant> retryAt, int generation, String reason) {
        public Result(UUID callId, Status status, String outputJson, boolean replayed, Optional<Instant> retryAt) {
            this(callId, status, outputJson, replayed, retryAt, 0, null);
        }

        @Override
        public String toString() {
            return "Result[" + callId + " " + status + (replayed ? " replayed" : "") + "]";
        }
    }

    /**
     * One passage the Librarian was given, as it goes into the prompt.
     *
     * @param number       its number in the prompt, from 1, in prompt order; a citation's {@code p}
     * @param cardId       the Edition it is from
     * @param ordinal      the passage's ordinal in that Edition (S11's unit)
     * @param chunkSha256  the SHA-256 of its text, as {@code catalog_chunks} has it
     * @param text         the text the model reads; never printed
     */
    record AnswerPassage(int number, UUID cardId, int ordinal, String chunkSha256, String text) {
        public AnswerPassage {
            Objects.requireNonNull(cardId, "cardId");
            Objects.requireNonNull(chunkSha256, "chunkSha256");
            Objects.requireNonNull(text, "text");
            if (number < 1 || ordinal < 0) {
                throw new IllegalArgumentException("a passage is numbered from 1 and has an ordinal from 0");
            }
        }

        @Override
        public String toString() {
            return "AnswerPassage[" + number + " " + cardId + "#" + ordinal + "]";
        }
    }

    /**
     * One question to the Librarian's model (Sprint 14, §1 step 7). The pipeline ({@code app/librarian}) has already authorised the asker,
     * fixed the instant, retrieved through LibrarySearch alone, left out passages whose nearest ANSWER policy is off and reserved the
     * reader's own budget; it passes only the passages that go into the prompt.
     *
     * <p>Whatever the implementation, {@code answer} then: refuses ({@code POLICY}) unless a provider with residency {@code local} is
     * configured, whatever any policy says (owner decision 2); reserves the ANSWER budgets that cover {@code at} ({@code OVER_BUDGET}, with
     * when they reset); builds the prompt from the template ({@code promptVersion}, or the newest), the question and the numbered passages,
     * each between delimiters whose tag is derived from {@code answerId} ({@code Prompt.delimiterTag}: random per ask, since the id is, yet
     * rebuilt exactly by a replay, review L6) and stripped from the question and the passage text first; asks the model once, with no tools, no
     * history, temperature 0, the fixed seed and the output held to {@code outputSchema} by grammar ({@code TIMEOUT} past {@code deadline},
     * {@code PROVIDER_ERROR}, {@code INVALID_OUTPUT} if the output does not meet the schema); records one {@code llm_calls} row with
     * {@code answer_id} and no {@code card_id}, hashes only (the schema refuses text on such a row); and settles or releases the reservation.
     * It never uses the per-Edition replay cache and never checks quotes: the pipeline checks every sentence afterwards (§1 step 8).
     *
     * @param answerId        the answer the call is for ({@code llm_calls.answer_id}); drawn by the pipeline before the call
     * @param at              where the ANSWER budgets are counted from: the Shelf's home; null for a Study Table, which has none, and then
     *                        only the installation's budget at the root applies
     * @param principal       who asks
     * @param promptId        the template in {@code llm_prompts}
     * @param promptVersion   the template's version to use: null for the newest (an ask); the recorded one for a replay
     * @param question        the reader's question as asked (at most 1,000 characters); never printed
     * @param passages        the passages in prompt order, numbered 1..n without gaps (at most 12); empty is refused, the pipeline answers
     *                        that case itself without a call
     * @param outputSchema    the JSON Schema of the output: {@code {sentences: [{text, cites: [{p, quote}]}], unanswerable}}
     * @param maxAnswerTokens the most the model may write (600 by default)
     * @param deadline        the wall time the call may take (30 s by default)
     * @param replayOf        for a replay, the call being replayed ({@code llm_calls.replayed_from}); null for an ask
     * @param requestMac      how the prompt's hash is made ({@code request_sha256}): an HMAC-SHA-256 (hex) under the question's key, since the
     *                        prompt holds the question and a plain hash would let a guess be confirmed (Fable's ruling 4); null: plain SHA-256
     */
    record AnswerRequest(UUID answerId, CallNumber at, String principal, String promptId, Integer promptVersion, String question,
            List<AnswerPassage> passages, String outputSchema, int maxAnswerTokens, Duration deadline, UUID replayOf,
            java.util.function.Function<byte[], String> requestMac) {

        /** With the prompt's hash a plain SHA-256. */
        public AnswerRequest(UUID answerId, CallNumber at, String principal, String promptId, Integer promptVersion, String question,
                List<AnswerPassage> passages, String outputSchema, int maxAnswerTokens, Duration deadline, UUID replayOf) {
            this(answerId, at, principal, promptId, promptVersion, question, passages, outputSchema, maxAnswerTokens, deadline, replayOf, null);
        }

        public AnswerRequest {
            Objects.requireNonNull(answerId, "answerId");
            Objects.requireNonNull(principal, "principal");
            Objects.requireNonNull(promptId, "promptId");
            Objects.requireNonNull(question, "question");
            Objects.requireNonNull(outputSchema, "outputSchema");
            Objects.requireNonNull(deadline, "deadline");
            passages = passages == null ? List.of() : List.copyOf(passages);
            if (passages.isEmpty()) {
                throw new IllegalArgumentException("an answer call needs at least one passage");
            }
            for (int i = 0; i < passages.size(); i++) {
                if (passages.get(i).number() != i + 1) {
                    throw new IllegalArgumentException("passages are numbered 1 to n in prompt order");
                }
            }
            if (promptVersion != null && promptVersion < 1) {
                throw new IllegalArgumentException("a prompt version is counted from 1");
            }
            if (maxAnswerTokens < 1 || deadline.isNegative() || deadline.isZero()) {
                throw new IllegalArgumentException("an answer call needs a positive token cap and deadline");
            }
        }

        /** Never prints the question or a passage. */
        @Override
        public String toString() {
            return "AnswerRequest[answer=" + answerId + ", at=" + at + ", prompt=" + promptId + ", passages=" + passages.size()
                    + (replayOf == null ? "" : ", replayOf=" + replayOf) + "]";
        }
    }

    /**
     * What an answer call gave: what the pipeline records in {@code librarian_answers}, without reading {@code llm_calls} again.
     *
     * @param callId         its row in {@code llm_calls} (null only when nothing was recorded: the gateway is not built here)
     * @param status         OK, or the refusal
     * @param outputJson     the model's output as it met the schema, before any quote check; only when OK; never printed
     * @param promptId       the template used, with {@code promptVersion}, {@code promptSha256} and {@code schemaSha256}
     * @param model          the model and its digest (the replay key), and the APPROVED card it ran under, if any
     * @param paramsJson     the parameters sent (temperature 0, the seed, the token cap), canonical JSON
     * @param requestSha256  SHA-256 of the prompt as sent; a replay rebuilds it and must find the same hash
     * @param responseSha256 SHA-256 of the output as it came; the determinism check compares it
     * @param tokensIn       request tokens, and {@code tokensOut} output tokens, as the provider counted them (0 when unknown)
     * @param retryAt        for OVER_BUDGET: when the tightest exhausted ANSWER budget resets
     * @param reason         for a refusal, one plain sentence that never quotes the question, a passage or the output
     */
    record AnswerResult(UUID callId, Status status, String outputJson, String promptId, Integer promptVersion, String promptSha256,
            String schemaSha256, String model, String modelDigest, UUID modelCardId, String paramsJson, String requestSha256, String responseSha256,
            int tokensIn, int tokensOut, Optional<Instant> retryAt, String reason) {
        public AnswerResult {
            Objects.requireNonNull(status, "status");
            retryAt = retryAt == null ? Optional.empty() : retryAt;
            if (status == Status.OK && (callId == null || outputJson == null || responseSha256 == null)) {
                throw new IllegalArgumentException("an OK answer call has its call, its output and the output's hash");
            }
        }

        /** A refusal before anything was sent: no call was made, so nothing but the status and the sentence. */
        public static AnswerResult refused(UUID callId, Status status, Optional<Instant> retryAt, String reason) {
            if (status == Status.OK) {
                throw new IllegalArgumentException("a refusal is not OK");
            }
            return new AnswerResult(callId, status, null, null, null, null, null, null, null, null, null, null, null, 0, 0, retryAt, reason);
        }

        @Override
        public String toString() {
            return "AnswerResult[" + callId + " " + status + "]";
        }
    }

    /** Whether the policy nearest {@code at} lets Tier 3 run there at all (off by default). */
    boolean enabledFor(CallNumber at);

    /** Runs one call through every step above; never throws for a refusal, which is a {@link Result} with its status. */
    Result extract(Request request);

    /**
     * Whether the ANSWER policy nearest {@code at} lets the Librarian use a model there (off by default, and off where a lock of either
     * purpose is above), and a local provider is configured.
     */
    default boolean answersAt(CallNumber at) {
        return false;
    }

    /**
     * Asks the Librarian's model once (see {@link AnswerRequest} for the steps); never throws for a refusal, which is an {@link AnswerResult}
     * with its status. A refusal before anything is sent (no local provider, no APPROVED ANSWER card, no installation budget) records nothing.
     * A gateway that is not built ({@link #OFF}) refuses with POLICY.
     */
    default AnswerResult answer(AnswerRequest request) {
        return AnswerResult.refused(null, Status.POLICY, Optional.empty(), "The Librarian is not configured on this node.");
    }

    /** The gateway when Tier 3 is not built or not configured: off everywhere. */
    LlmGateway OFF = new LlmGateway() {
        @Override
        public boolean enabledFor(CallNumber at) {
            return false;
        }

        @Override
        public Result extract(Request request) {
            return new Result(null, Status.POLICY, null, false, Optional.empty(), 0, "Tier 3 is not configured on this node.");
        }
    };
}
