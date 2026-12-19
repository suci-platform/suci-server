// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.provider;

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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/**
 * The OpenAI-compatible chat completions API: vLLM, llama.cpp server, Ollama and Azure OpenAI speak it, so this one adapter is the
 * air-gapped default. One POST, no streaming, no tools: {@code messages} (system, user), {@code temperature}, {@code seed} where the
 * provider honours one, {@code max_tokens} and {@code response_format} with the JSON Schema. Redirects are never followed (a redirect could
 * carry the passage somewhere the residency class does not allow).
 */
public final class OpenAiCompatibleProvider implements LlmProvider {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final LlmSettings.Provider config;
    private final ProviderInfo info;
    private final HttpClient http;
    private final Duration requestTimeout;
    private final URI uri;

    public OpenAiCompatibleProvider(LlmSettings.Provider config, Duration connectTimeout, Duration requestTimeout) {
        this.config = config;
        this.info = new ProviderInfo(config.name(), "openai", config.residency(), config.model(), config.modelDigest(), config.seed());
        this.requestTimeout = requestTimeout;
        this.uri = URI.create(stripSlash(config.baseUrl()) + (config.path().startsWith("/") ? config.path() : "/" + config.path()));
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1).build();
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
        HttpRequest.Builder req = HttpRequest.newBuilder(uri).timeout(requestTimeout).header("Content-Type", "application/json")
                .header("Accept", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        String key = apiKey();
        if (key != null) {
            req.header(config.authHeader(), config.authHeader().equals("Authorization") ? "Bearer " + key : key);
        }
        HttpResponse<String> resp;
        try {
            resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpConnectTimeoutException e) {
            throw new ProviderException(ProviderException.Kind.UNAVAILABLE, "The provider " + config.name() + " did not accept a connection in time.", null, e);
        } catch (HttpTimeoutException e) {
            throw new ProviderException(ProviderException.Kind.TIMEOUT, "The provider " + config.name() + " did not answer in time.", null, e);
        } catch (IOException e) {
            throw new ProviderException(ProviderException.Kind.UNAVAILABLE, "The provider " + config.name() + " could not be reached.", null, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException(ProviderException.Kind.UNAVAILABLE, "The call to " + config.name() + " was interrupted.", null, e);
        }
        int status = resp.statusCode();
        // the body of an error is never put in the message: a provider may echo the prompt back
        if (status == 429 || status == 503 || status == 502 || status == 504 || status >= 500) {
            throw new ProviderException(status == 504 ? ProviderException.Kind.TIMEOUT : ProviderException.Kind.UNAVAILABLE,
                    "The provider " + config.name() + " answered HTTP " + status + ".", retryAfter(resp), null);
        }
        if (status != 200) {
            throw new ProviderException(ProviderException.Kind.REJECTED, "The provider " + config.name() + " refused the request with HTTP " + status + ".");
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

    private String apiKey() throws ProviderException {
        if (config.apiKeyFile() == null) {
            return null;
        }
        try {
            String k = Files.readString(Path.of(config.apiKeyFile()), StandardCharsets.UTF_8).strip();
            return k.isEmpty() ? null : k;
        } catch (IOException e) {
            throw new ProviderException(ProviderException.Kind.REJECTED, "The key file of the provider " + config.name() + " cannot be read.");
        }
    }

    /** Retry-After in seconds or as an HTTP date; anything else is ignored. */
    static Duration retryAfter(HttpResponse<?> resp) {
        String v = resp.headers().firstValue("Retry-After").orElse(null);
        if (v == null || v.isBlank()) {
            return null;
        }
        v = v.strip();
        try {
            long s = Long.parseLong(v);
            return s < 0 ? null : Duration.ofSeconds(s);
        } catch (NumberFormatException e) {
            try {
                Duration d = Duration.between(Instant.now(), ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return d.isNegative() ? Duration.ZERO : d;
            } catch (RuntimeException ignored) {
                return null;
            }
        }
    }

    private static String stripSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
