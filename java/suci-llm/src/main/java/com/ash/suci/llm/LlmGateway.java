// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import com.ash.suci.core.CallNumber;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The Tier 3 gateway (Sprint 10, §2): the one door through which a passage of an Edition reaches a language model. Built by the s10-llm
 * lane; this is its contract with the Dock ({@code extract3}) and the API ({@code POST /api/v1/editions/{id}/extract3}, {@code llm.use}).
 *
 * <p>Whatever the implementation, a call goes through these steps in order, and each refusal is recorded in {@code llm_calls} with its
 * status: the policy nearest the Edition's node (off by default; {@code POLICY}), the budgets that cover it, reserved before any network call
 * ({@code OVER_BUDGET}, with when it resets), the replay cache of this Edition only, redaction for any provider that is not local, the
 * provider (no tools, a fixed template, temperature 0), the answer's JSON Schema ({@code INVALID_OUTPUT}) and span grounding (an item whose
 * quoted span is not in the passage verbatim, or whose value is not in its span, is dropped).
 */
public interface LlmGateway {

    /** Maker-checker kinds (admin_changes.kind): widening a policy or setting a budget needs a second person; narrowing applies at once. */
    String POLICY_SET = "llm.policy.set";
    String BUDGET_SET = "llm.budget.set";
    /** Permissions: run Tier 3 on Editions in a subtree; propose policies and budgets. */
    String USE = "llm.use";
    String MANAGE = "llm.manage";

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
     */
    record Request(UUID cardId, CallNumber at, String principal, String promptId, String passage, String outputSchema) {
        public Request {
            Objects.requireNonNull(cardId, "cardId");
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(principal, "principal");
            Objects.requireNonNull(promptId, "promptId");
            Objects.requireNonNull(passage, "passage");
            Objects.requireNonNull(outputSchema, "outputSchema");
        }
    }

    /**
     * What a call gave.
     *
     * @param callId     its row in {@code llm_calls}
     * @param outputJson the grounded items (JSON), only when {@code status} is OK
     * @param replayed   the answer came from the replay cache
     * @param retryAt    for OVER_BUDGET: when the tightest exhausted budget resets
     */
    record Result(UUID callId, Status status, String outputJson, boolean replayed, Optional<Instant> retryAt) {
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
            return new Result(null, Status.POLICY, null, false, Optional.empty());
        }
    };
}
