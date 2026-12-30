// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.provider;

import com.ash.suci.hosted.HostedException;
import com.ash.suci.hosted.HostedHttp;
import com.ash.suci.hosted.HostedSettings;
import com.ash.suci.llm.Hashes;
import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.LlmProvider;
import com.ash.suci.llm.spi.ProviderException;
import com.ash.suci.llm.spi.ProviderInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Anthropic Messages API (S15 §4, kind {@code anthropic}). An adapter speaks its wire protocol and nothing more: policy, budgets,
 * redaction, output checks, retries and the evidence stay the gateway's.
 *
 * <p>One {@code POST /v1/messages}, no streaming, no tools, no {@code metadata} (no user or session identifier is ever sent): {@code model}
 * (the pinned model id from configuration; there is no default), {@code max_tokens}, {@code system}, one user message, and
 * {@code output_config.format} holding the answer's JSON Schema, so the provider's schema-constrained output shapes the answer; the gateway's
 * {@code OutputCheck} and span grounding then run on it as on any other. The API version header is pinned ({@value #API_VERSION}). That version
 * removed the sampling parameters ({@code temperature} returns 400), so none is sent: the gateway's recorded parameters still say temperature 0,
 * and the claim stays S10's, "replayable from the record", never bit-identical. There is no seed ({@code seeds = false}).
 *
 * <ul>
 * <li>{@code modelDigest} is the identity of the pinned model, {@link #identity}: the SHA-256 of {@code {"model": <id>, "provider": "anthropic"}}
 * in canonical JSON, the value a model card's {@code model_sha256} holds for {@code runtime{provider, model}}. A model id that is an alias that
 * moves is refused at start with one sentence ({@link #aliasRefusal}), and an answer from another model than the pinned one is refused.</li>
 * <li>A refusal by the model ({@code stop_reason: "refusal"}) becomes {@link Completion#refused()}, recorded as {@code POLICY}.</li>
 * <li>It is {@link #hosted()}: the gateway gives it Tier 3 extraction only, never the Librarian's questions. Its residency is never
 * {@code local} ({@link LlmSettings.Provider} refuses it).</li>
 * </ul>
 */
public final class AnthropicProvider implements LlmProvider, AutoCloseable {

    /** The Messages API version this adapter was written and tested against (read from the provider's documentation, 2026-12-30). */
    public static final String API_VERSION = "2026-10-21";
    public static final String VERSION_HEADER = "anthropic-version";

    private static final ObjectMapper JSON = new ObjectMapper();
    /** Schema keywords the provider's constrained output refuses with a 400; the gateway still holds the answer to the full schema. */
    private static final Set<String> NOT_ON_THE_WIRE = Set.of("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf", "maxItems",
            "uniqueItems", "minProperties", "maxProperties", "minContains", "maxContains", "contains",
            // string lengths: not enforced by the provider (and refused by earlier models); the gateway's OutputCheck holds them (review B1)
            "minLength", "maxLength");
    /** A dated snapshot ({@code -20251101}) is pinned. */
    private static final Pattern DATED = Pattern.compile("-\\d{8}(?![0-9])");
    /** {@code claude-3-5-sonnet}, {@code claude-opus-4-5}: the version numbers of a Claude model id. */
    private static final Pattern CLAUDE = Pattern.compile("(?:^|[./:])claude-(.+)$");

    private final LlmSettings.Provider config;
    private final ProviderInfo info;
    private final HostedHttp http;
    private final Duration requestTimeout;

    /** With the provider's own settings only (no CA file, client certificate or proxy). */
    public AnthropicProvider(LlmSettings.Provider config, Duration connectTimeout, Duration requestTimeout) {
        this(config, HostedRoute.settings(config, null), connectTimeout, requestTimeout);
    }

    /**
     * @param hosted the endpoint ({@link HostedRoute#settings}), with the TLS and proxy settings the launch settings give
     * @throws IllegalArgumentException with one sentence, at start: a kind that is not {@code anthropic}, a local residency, an alias, a
     *                                  {@code model-digest} that is not the model's identity, no key for an endpoint off this host, or an endpoint
     *                                  that cannot be opened
     */
    public AnthropicProvider(LlmSettings.Provider config, HostedSettings hosted, Duration connectTimeout, Duration requestTimeout) {
        String at = LlmSettings.PREFIX + "provider." + config.name() + ".";
        if (!ProviderInfo.ANTHROPIC.equals(config.kind())) {
            throw new IllegalArgumentException(at + "kind is " + config.kind() + ", not anthropic.");
        }
        if (config.residency() == Residency.LOCAL) {
            throw new IllegalArgumentException(at + "residency is local, but the Anthropic Messages API is never local.");
        }
        String alias = aliasRefusal(config.model());
        if (alias != null) {
            throw new IllegalArgumentException(at + "model " + alias);
        }
        String identity = identity(config.model());
        if (config.modelDigest() != null && !config.modelDigest().isBlank() && !config.modelDigest().strip().equals(identity)) {
            throw new IllegalArgumentException(at + "model-digest is not the identity of the model it names (leave it unset: it is " + identity + ").");
        }
        if (hosted.apiKey() == null && hosted.leavesHost()) {
            throw new IllegalArgumentException(at + "api-key is required (secrets.ini, " + at + "api-key-file or the environment).");
        }
        this.config = config;
        this.info = new ProviderInfo(config.name(), ProviderInfo.ANTHROPIC, config.residency(), config.model(), identity, false);
        this.requestTimeout = requestTimeout;
        this.http = HostedRoute.open(hosted, connectTimeout);
    }

    /**
     * The identity of a hosted model (its {@code modelDigest} and its card's {@code model_sha256}): SHA-256 of the canonical JSON
     * {@code {"model": <id>, "provider": "anthropic"}}. The endpoint is not part of it, so moving a gateway does not change it.
     */
    public static String identity(String model) {
        Map<String, Object> runtime = new LinkedHashMap<>();
        runtime.put("model", model);
        runtime.put("provider", ProviderInfo.ANTHROPIC);
        return Hashes.sha256(Hashes.canonical(runtime));
    }

    /**
     * Why a model id is not pinned, as the end of a sentence; null when it is. An id that says {@code latest} moves. A Claude id before 4.6 with
     * no date ({@code claude-opus-4-5}, {@code claude-3-5-sonnet}) is an alias of a dated snapshot. From 4.6 the provider's ids carry no date and do
     * not move. A name that is not a Claude id (a bank gateway's deployment name) is taken as configured: the exam runs on what answers.
     */
    public static String aliasRefusal(String model) {
        String m = model == null ? "" : model.strip();
        if (m.isEmpty()) {
            return "is required: a pinned model id, with no default.";
        }
        if (m.toLowerCase(java.util.Locale.ROOT).contains("latest")) {
            return m + " is an alias that moves; name a pinned model version.";
        }
        if (DATED.matcher(m).find()) {
            return null;
        }
        Matcher c = CLAUDE.matcher(m);
        if (c.find()) {
            List<Integer> numbers = new ArrayList<>();
            for (String part : c.group(1).split("-")) {
                if (part.matches("\\d{1,2}")) {
                    numbers.add(Integer.parseInt(part));
                }
            }
            int major = numbers.isEmpty() ? 0 : numbers.get(0), minor = numbers.size() > 1 ? numbers.get(1) : 0;
            if (major < 4 || major == 4 && minor < 6) {
                return m + " is an alias of a dated snapshot; name the snapshot (such as " + m + "-YYYYMMDD).";
            }
        }
        return null;
    }

    @Override
    public ProviderInfo info() {
        return info;
    }

    @Override
    public boolean hosted() {
        return true;
    }

    /** No temperature is sent: the pinned API version refuses one, so the model samples at its default (review B2). */
    @Override
    public boolean samples() {
        return false;
    }

    @Override
    public Completion complete(CompletionRequest r) throws ProviderException {
        ObjectNode body = JSON.createObjectNode();
        body.put("model", config.model());
        body.put("max_tokens", Math.min(r.maxTokens(), config.maxTokens()));
        body.put("system", r.system());
        body.putArray("messages").addObject().put("role", "user").put("content", r.user());
        ObjectNode format = body.putObject("output_config").putObject("format");
        format.put("type", "json_schema");
        try {
            format.set("schema", wireSchema(JSON.readTree(r.schemaJson())));
        } catch (IOException e) {
            throw new ProviderException(ProviderException.Kind.REJECTED, "The answer's schema is not JSON.");
        }
        HostedHttp.Response resp;
        try {
            resp = http.post(body.toString(), Map.of(VERSION_HEADER, API_VERSION), requestTimeout);
        } catch (HostedException e) {
            // 429 and 529 (overloaded) are tried again by the gateway after Retry-After; an error body is never read
            throw HostedRoute.failure(config.name(), e);
        }
        JsonNode root;
        try {
            root = JSON.readTree(resp.body());
        } catch (IOException e) {
            throw new ProviderException(ProviderException.Kind.UNAVAILABLE, "The provider " + config.name() + " answered something that is not JSON.", null, null);
        }
        if (root == null || !root.isObject()) {
            throw new ProviderException(ProviderException.Kind.UNAVAILABLE, "The provider " + config.name() + " answered something that is not a message.", null,
                    null);
        }
        if (root.path("model").isTextual() && !root.get("model").asText().equals(config.model())) {
            // an alias that moved behind a pinned name, or a gateway that swapped the model: the card and the exam are for the pinned one
            throw new ProviderException(ProviderException.Kind.REJECTED, "The provider " + config.name() + " answered with another model than the pinned one.");
        }
        String stop = root.path("stop_reason").asText();
        // review L2: a cut or unenforced answer is refused here in a sentence a person can act on, not left to fail the output check
        if ("max_tokens".equals(stop) || "model_context_window_exceeded".equals(stop)) {
            throw new ProviderException(ProviderException.Kind.REJECTED, "The provider " + config.name() + " stopped before the answer was complete; raise "
                    + "suci.llm.provider." + config.name() + ".max-tokens, which covers the model's thinking too.");
        }
        if ("schema_enforcement_failed".equals(stop)) {
            throw new ProviderException(ProviderException.Kind.REJECTED, "The provider " + config.name() + " gave an answer that does not hold to the schema, "
                    + "so it was discarded.");
        }
        boolean refused = "refusal".equals(stop);
        StringBuilder text = new StringBuilder();
        for (JsonNode block : root.path("content")) {
            if ("text".equals(block.path("type").asText()) && block.path("text").isTextual()) {
                text.append(block.get("text").asText());
            }
        }
        JsonNode usage = root.path("usage");
        return new Completion(text.toString(), Math.max(0, usage.path("input_tokens").asInt(0)), Math.max(0, usage.path("output_tokens").asInt(0)), null,
                refused);
    }

    /**
     * The answer's schema as the provider's constrained output accepts it: the numeric and array bounds it refuses are left out, {@code minItems}
     * above 1 is left out, and every object closes ({@code additionalProperties: false}). Only ever looser in bounds than the gateway's schema,
     * which {@code OutputCheck} still holds the answer to.
     */
    static JsonNode wireSchema(JsonNode schema) {
        JsonNode copy = schema.deepCopy();
        strip(copy);
        return copy;
    }

    /** Keywords whose value maps names to schemas: the names are not keywords, so only the schemas under them are stripped. */
    private static final Set<String> NAMED_SCHEMAS = Set.of("properties", "$defs", "definitions");

    private static void strip(JsonNode node) {
        if (node.isArray()) {
            node.forEach(AnthropicProvider::strip);
            return;
        }
        if (!node.isObject()) {
            return;
        }
        ObjectNode o = (ObjectNode) node;
        List<String> drop = new ArrayList<>();
        o.fieldNames().forEachRemaining(k -> {
            if (NOT_ON_THE_WIRE.contains(k) || k.equals("minItems") && o.get(k).asInt() > 1) {
                drop.add(k);
            }
        });
        o.remove(drop);
        if (o.has("properties") && !o.has("additionalProperties")) {
            o.put("additionalProperties", false);
        }
        List<String> keys = new ArrayList<>();
        o.fieldNames().forEachRemaining(keys::add);
        for (String k : keys) {
            JsonNode child = o.get(k);
            if (NAMED_SCHEMAS.contains(k) && child.isObject()) {
                child.forEach(AnthropicProvider::strip);
            } else if (!k.equals("enum") && !k.equals("const") && !k.equals("default")) {
                strip(child);
            }
        }
    }

    /** The endpoint's host, for status and audit. */
    public String host() {
        return http.host();
    }

    @Override
    public void close() {
        http.close();
    }
}
