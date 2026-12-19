// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.spi;

import java.util.Objects;

/**
 * What a provider is sent: a system text and a user text from the fixed template, the JSON Schema of the answer, and the parameters.
 * There are no tools and no conversation history.
 *
 * @param system      the instructions
 * @param user        the passage between its delimiters
 * @param schemaName  a short name for the schema (some wire formats require one)
 * @param schemaJson  the JSON Schema the answer must meet
 * @param temperature always 0 from the gateway
 * @param seed        the seed, or null when the provider takes none
 * @param maxTokens   the most tokens of the answer
 */
public record CompletionRequest(String system, String user, String schemaName, String schemaJson, double temperature, Long seed, int maxTokens) {
    public CompletionRequest {
        Objects.requireNonNull(system, "system");
        Objects.requireNonNull(user, "user");
        Objects.requireNonNull(schemaName, "schemaName");
        Objects.requireNonNull(schemaJson, "schemaJson");
        if (maxTokens < 1) {
            throw new IllegalArgumentException("maxTokens must be positive");
        }
    }

    /** Never prints the texts: a request may end up in a log line by accident. */
    @Override
    public String toString() {
        return "CompletionRequest[schema=" + schemaName + ", temperature=" + temperature + ", seed=" + seed + ", maxTokens=" + maxTokens + "]";
    }
}
