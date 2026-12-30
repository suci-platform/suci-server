// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.spi;

/**
 * A language model the gateway may send a passage to (Sprint 10, §2). An adapter only speaks its wire protocol: policy, budgets, redaction,
 * output checks, retries and the evidence are the gateway's, so an adapter cannot skip them. The request carries no tools and asks for an
 * answer in a JSON Schema; an adapter that can pin a seed or a model version does so.
 *
 * <p>Adapters: the OpenAI-compatible HTTP adapter (vLLM, llama.cpp server, Ollama, Azure OpenAI; the air-gapped default), the Anthropic
 * Messages API (S15, {@code AnthropicProvider}), the bundled model (S13) and the stub for tests. A cloud adapter maps a refusal by the model to
 * {@link Completion#refused()}, which the gateway records as {@code POLICY}.
 */
public interface LlmProvider {

    /** What this provider is; fixed for its lifetime. */
    ProviderInfo info();

    /**
     * One completion. Throws {@link ProviderException} for a failure of the provider (never for an answer the gateway later rejects). The
     * exception's message must not quote the request or the answer: it is logged.
     */
    Completion complete(CompletionRequest request) throws ProviderException;

    /**
     * Whether this is a cloud API (S15 §4): then, whatever residency its configuration states, the gateway uses it for {@code EXTRACT} only,
     * never for the Librarian's {@code ANSWER} and never for a passage that must stay in the installation. Which providers are hosted is the
     * adapter's fact, so no caller branches on a kind.
     */
    default boolean hosted() {
        return false;
    }

    /**
     * Whether the request's temperature (0) is sent and honoured. False for a provider that takes none (the Anthropic Messages API refuses
     * {@code temperature} on its pinned version, so the model samples at its own default): the gateway then records {@code temperature: null},
     * never a value that was not sent.
     */
    default boolean samples() {
        return true;
    }
}
