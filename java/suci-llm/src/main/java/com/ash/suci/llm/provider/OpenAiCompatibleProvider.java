// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.provider;

import com.ash.suci.hosted.HostedException;
import com.ash.suci.hosted.HostedHttp;
import com.ash.suci.hosted.HostedSettings;
import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.LlmProvider;
import com.ash.suci.llm.spi.ProviderException;
import com.ash.suci.llm.spi.ProviderInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;

/**
 * The OpenAI-compatible chat completions API: vLLM, llama.cpp server, Ollama and Azure OpenAI speak it, so this one adapter is the
 * air-gapped default. One POST, no streaming, no tools: {@code messages} (system, user), {@code temperature}, {@code seed} where the
 * provider honours one, {@code max_tokens} and {@code response_format} with the JSON Schema.
 *
 * <p>S15: it reaches its endpoint only through {@link HostedHttp}, so it keeps the hosted rules (S15 §5): https, or plain http to a loopback
 * address only; redirects never followed (a redirect could carry the passage somewhere the residency class does not allow); no proxy unless
 * one is named; the key read once at start from its file or the environment and sent in its header only; a provider's error body never read.
 * The wire format is unchanged.
 */
public final class OpenAiCompatibleProvider implements LlmProvider, AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final LlmSettings.Provider config;
    private final ProviderInfo info;
    private final HostedHttp http;
    private final Duration requestTimeout;

    /** With the provider's own settings only (no CA file, client certificate or proxy): what the bundled model and the exam tools use. */
    public OpenAiCompatibleProvider(LlmSettings.Provider config, Duration connectTimeout, Duration requestTimeout) {
        this(config, HostedRoute.settings(config, null), connectTimeout, requestTimeout);
    }

    /**
     * @param hosted the endpoint ({@link HostedRoute#settings}), with the TLS and proxy settings the launch settings give
     * @throws IllegalArgumentException with one sentence when the endpoint cannot be opened (a CA or certificate file that cannot be used)
     */
    public OpenAiCompatibleProvider(LlmSettings.Provider config, HostedSettings hosted, Duration connectTimeout, Duration requestTimeout) {
        this.config = config;
        this.info = new ProviderInfo(config.name(), ProviderInfo.OPENAI, config.residency(), config.model(), config.modelDigest(), config.seed());
        this.requestTimeout = requestTimeout;
        this.http = HostedRoute.open(hosted, connectTimeout);
    }

    @Override
    public ProviderInfo info() {
        return info;
    }

    @Override
    public Completion complete(CompletionRequest r) throws ProviderException {
        ObjectNode body = JSON.createObjectNode();
        body.put("model", config.model());
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", r.system());
        messages.addObject().put("role", "user").put("content", r.user());
        body.put("temperature", r.temperature());
        if (r.seed() != null && config.seed()) {
            body.put("seed", r.seed());
        }
        body.put("max_tokens", Math.min(r.maxTokens(), config.maxTokens()));
        body.put("stream", false);
        ObjectNode format = body.putObject("response_format");
        format.put("type", "json_schema");
        ObjectNode js = format.putObject("json_schema");
        js.put("name", r.schemaName());
        try {
            js.set("schema", JSON.readTree(r.schemaJson()));
        } catch (IOException e) {
            throw new ProviderException(ProviderException.Kind.REJECTED, "The answer's schema is not JSON.");
        }
        HostedHttp.Response resp;
        try {
            resp = http.post(body.toString(), Map.of(), requestTimeout);
        } catch (HostedException e) {
            // the body of an error is never read: a provider may echo the prompt back
            throw HostedRoute.failure(config.name(), e);
        }
        JsonNode root;
        try {
            root = JSON.readTree(resp.body());
        } catch (IOException e) {
            throw new ProviderException(ProviderException.Kind.UNAVAILABLE, "The provider " + config.name() + " answered something that is not JSON.", null, null);
        }
        JsonNode choice = root.path("choices").path(0);
        JsonNode message = choice.path("message");
        boolean refused = message.hasNonNull("refusal") && !message.get("refusal").asText().isBlank()
                || "content_filter".equals(choice.path("finish_reason").asText());
        String text = message.path("content").isTextual() ? message.get("content").asText() : "";
        JsonNode usage = root.path("usage");
        String digest = root.path("system_fingerprint").isTextual() ? root.get("system_fingerprint").asText() : null;
        return new Completion(text, Math.max(0, usage.path("prompt_tokens").asInt(0)), Math.max(0, usage.path("completion_tokens").asInt(0)), digest,
                refused);
    }

    /** The endpoint's host, for status and audit (never the full URL, which may name a deployment). */
    public String host() {
        return http.host();
    }

    /** Lets the connection go (the bundled model's wire, when its child is replaced). */
    @Override
    public void close() {
        http.close();
    }
}
