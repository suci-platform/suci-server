// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import com.ash.suci.core.CallNumber;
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

    /** Whether the policy nearest {@code at} lets Tier 3 run there at all (off by default). */
    boolean enabledFor(CallNumber at);

    /** Runs one call through every step above; never throws for a refusal, which is a {@link Result} with its status. */
    Result extract(Request request);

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
