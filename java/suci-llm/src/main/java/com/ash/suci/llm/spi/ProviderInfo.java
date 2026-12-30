// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.spi;

import com.ash.suci.llm.LlmGateway.Residency;
import java.util.Objects;

/**
 * A provider as configured.
 *
 * @param name        its configured name ({@code suci.llm.provider.<name>.*}); recorded in {@code llm_calls.provider}
 * @param kind        the adapter: {@link #OPENAI}, {@link #ANTHROPIC} (S15), {@code bundled} (S13) or {@link #STUB} (tests only)
 * @param residency   how far a passage travels when sent to it
 * @param model       the model id the provider is asked for
 * @param modelDigest the model's digest, or its pinned version where the provider gives no digest; part of the replay key
 * @param seeds       whether the provider honours a seed
 */
public record ProviderInfo(String name, String kind, Residency residency, String model, String modelDigest, boolean seeds) {

    /** The OpenAI-compatible chat completions API: vLLM, llama.cpp server, Ollama, Azure OpenAI and bank gateways. */
    public static final String OPENAI = "openai";
    /** The Anthropic Messages API (S15): one request, no streaming, no tools; EXTRACT only, as every provider that is not local. */
    public static final String ANTHROPIC = "anthropic";
    /** A provider that answers from a script, for tests; refused under the production profile. */
    public static final String STUB = "stub";

    public ProviderInfo {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(residency, "residency");
        Objects.requireNonNull(model, "model");
        modelDigest = modelDigest == null || modelDigest.isBlank() ? model : modelDigest;
    }
}
