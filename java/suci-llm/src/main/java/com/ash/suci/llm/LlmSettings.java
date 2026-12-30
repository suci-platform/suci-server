// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import com.ash.suci.llm.LlmGateway.Residency;
import com.ash.suci.llm.spi.ProviderInfo;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * The gateway's settings ({@code suci.llm.*}). Launch settings only: an Admin override row may not set them, because they say where a
 * passage may be sent. With no provider named the gateway is off everywhere, whatever the policies say.
 *
 * <pre>
 * llm.providers: local-vllm,bank-azure                 # ',' between names, in order of preference; none or empty: Tier 3 off
 *                                                      # (unset: bundled, when this node has the bundled model and its runtime)
 * llm.provider.local-vllm.kind: openai                 # openai (vLLM, llama.cpp server, Ollama, Azure OpenAI), anthropic (S15), bundled or stub (tests only)
 * llm.provider.local-vllm.residency: local             # local, bank-cloud or external
 * llm.provider.local-vllm.base-url: http://127.0.0.1:8000/v1
 * llm.provider.local-vllm.path: /chat/completions      # Azure: /openai/deployments/&lt;name&gt;/chat/completions?api-version=...
 * llm.provider.local-vllm.model: qwen2.5-7b-instruct
 * llm.provider.local-vllm.model-digest:                # the digest or pinned version; part of the replay key
 * llm.provider.local-vllm.api-key-file:                # a file holding the key (never the key itself in a setting)
 * llm.provider.local-vllm.auth-header: Authorization   # Authorization (sent as Bearer), api-key (Azure) or x-api-key (anthropic's default)
 * llm.provider.local-vllm.ca-file: .client-cert-file: .client-key-file: .proxy:   # S15: read by HostedSettings, as the hosted embedder's
 * llm.provider.local-vllm.seed: true                   # the provider honours a seed
 * llm.provider.local-vllm.max-tokens: 2048  .concurrency: 4  .cost-in-per-1k: 0  .cost-out-per-1k: 0  .currency:
 * llm.connect-timeout-seconds: 5  .request-timeout-seconds: 60  .attempts: 3  .backoff-millis: 500
 * llm.breaker-failures: 5  .breaker-open-seconds: 30  .reservation-seconds: 300
 * llm.passage-chars: 6000  .max-passages: 64
 * llm.allow-external: false  .allow-external-signature:  .owner-public-key-file:
 * </pre>
 *
 * <p>The kind {@code bundled} (Sprint 13) is the model that ships with the server, run by {@code suci-llm-bundled} as a child process on
 * this node: it has no base URL, its residency is always {@code local} (fixed in code: the Librarian and every local-only rule rest on it),
 * its model defaults to {@value #BUNDLED_MODEL}, and it answers one request at a time.
 *
 * <p>The kind {@code anthropic} (S15) is the Anthropic Messages API: its path defaults to {@value #ANTHROPIC_PATH}, its key header to
 * {@code x-api-key}, its model is a pinned model id with no default, and its residency is never {@code local}, so it serves Tier 3 only and never
 * a passage that must stay in the installation.
 */
public record LlmSettings(List<Provider> providers, Duration connectTimeout, Duration requestTimeout, int attempts, Duration backoff,
        int breakerFailures, Duration breakerOpen, Duration reservation, int passageChars, int maxPassages, boolean allowExternal,
        String allowExternalSignature, String ownerPublicKeyFile) {

    public static final String PREFIX = "suci.llm.";
    public static final String ALLOW_EXTERNAL = PREFIX + "allow-external";
    /** The provider kind run by {@code suci-llm-bundled}. */
    public static final String BUNDLED = "bundled";
    /** The bundled model unless {@code llm.provider.<name>.model} names another model folder (Sprint 13, owner decision 8). */
    public static final String BUNDLED_MODEL = "phi-4-mini-instruct-q4km";
    /** {@code llm.providers: none}: no provider, as empty is; written where the bundled default must be turned off explicitly. */
    public static final String NONE = "none";
    /** The Messages API's path under the base URL (S15). */
    public static final String ANTHROPIC_PATH = "/v1/messages";
    /** The headers a key may go in: Bearer in Authorization, or the key itself in api-key (Azure) or x-api-key (Anthropic). */
    public static final java.util.Set<String> AUTH_HEADERS = java.util.Set.of("Authorization", "api-key", "x-api-key");

    /**
     * One configured provider.
     *
     * @param costInPer1k  price of 1,000 request tokens in {@code currency} (zero: free, as a local model is)
     */
    public record Provider(String name, String kind, Residency residency, String baseUrl, String path, String model, String modelDigest,
            String apiKeyFile, String authHeader, boolean seed, int maxTokens, int concurrency, BigDecimal costInPer1k, BigDecimal costOutPer1k,
            String currency) {
        public Provider {
            require(name.matches("[a-z0-9][a-z0-9-]{0,62}"), "a provider name is lower-case letters, digits and '-': " + name);
            require(kind.equals(ProviderInfo.OPENAI) || kind.equals(ProviderInfo.ANTHROPIC) || kind.equals(BUNDLED) || kind.equals(ProviderInfo.STUB),
                    "llm.provider." + name + ".kind is openai, anthropic, bundled or stub");
            require(!(kind.equals(ProviderInfo.OPENAI) || kind.equals(ProviderInfo.ANTHROPIC)) || baseUrl != null && baseUrl.matches("https?://.+"),
                    "llm.provider." + name + ".base-url is an http or https URL");
            require(!kind.equals(BUNDLED) || residency == Residency.LOCAL, "llm.provider." + name + " is the bundled model, which is always local");
            // a cloud API is never this installation's own model, whatever is typed: sealed passages and the Librarian stay off it (S15 §4)
            require(!kind.equals(ProviderInfo.ANTHROPIC) || residency != Residency.LOCAL,
                    "llm.provider." + name + " is the Anthropic Messages API, which is never local: its residency is bank-cloud or external");
            require(model != null && !model.isBlank(), "llm.provider." + name + ".model is required");
            require(maxTokens >= 16 && maxTokens <= 32_768, "llm.provider." + name + ".max-tokens must be between 16 and 32768");
            require(concurrency >= 1 && concurrency <= 256, "llm.provider." + name + ".concurrency must be between 1 and 256");
            require(costInPer1k.signum() >= 0 && costOutPer1k.signum() >= 0, "llm.provider." + name + " costs are not negative");
            require(currency == null || currency.isEmpty() || currency.matches("[A-Z]{3}"), "llm.provider." + name + ".currency is ISO 4217");
            require(AUTH_HEADERS.contains(authHeader), "llm.provider." + name + ".auth-header is Authorization, api-key or x-api-key");
            currency = currency == null || currency.isEmpty() ? null : currency;
        }

        /** Whether it costs money: then a cost budget needs its currency. */
        public boolean priced() {
            return costInPer1k.signum() > 0 || costOutPer1k.signum() > 0;
        }
    }

    public LlmSettings {
        providers = List.copyOf(providers);
        require(connectTimeout.toMillis() >= 100, "llm.connect-timeout-seconds is too short");
        require(requestTimeout.toMillis() >= 100, "llm.request-timeout-seconds is too short");
        require(attempts >= 1 && attempts <= 10, "llm.attempts must be between 1 and 10");
        require(breakerFailures >= 1, "llm.breaker-failures must be at least 1");
        require(passageChars >= 200 && passageChars <= 100_000, "llm.passage-chars must be between 200 and 100000");
        require(maxPassages >= 1 && maxPassages <= 10_000, "llm.max-passages must be between 1 and 10000");
        require(reservation.compareTo(requestTimeout) > 0, "llm.reservation-seconds must be longer than a request");
    }

    /** No provider: Tier 3 is off on this node. */
    public static LlmSettings off() {
        return from(k -> null);
    }

    public boolean enabled() {
        return !providers.isEmpty();
    }

    /** From the server's properties ({@code get}: a property's value, or null). */
    public static LlmSettings from(Function<String, String> get) {
        List<Provider> providers = new ArrayList<>();
        for (String name : new LinkedHashSet<>(List.of(opt(get, "providers", "").split(",")))) {
            name = name.strip();
            if (name.isEmpty() || name.equals(NONE)) {
                continue;
            }
            String p = "provider." + name + ".";
            // the provider named bundled is the bundled model unless its kind says otherwise, so the default needs no other setting
            String kind = opt(get, p + "kind", name.equals(BUNDLED) ? BUNDLED : "openai").toLowerCase(Locale.ROOT);
            boolean bundled = kind.equals(BUNDLED), anthropic = kind.equals(ProviderInfo.ANTHROPIC);
            providers.add(new Provider(name, kind, Residency.of(opt(get, p + "residency", "local")),
                    opt(get, p + "base-url", null), opt(get, p + "path", anthropic ? ANTHROPIC_PATH : "/chat/completions"),
                    opt(get, p + "model", bundled ? BUNDLED_MODEL : null), opt(get, p + "model-digest", null), opt(get, p + "api-key-file", null),
                    opt(get, p + "auth-header", anthropic ? "x-api-key" : "Authorization"),
                    Boolean.parseBoolean(opt(get, p + "seed", "true")), integer(get, p + "max-tokens", 2048), integer(get, p + "concurrency", bundled ? 1 : 4),
                    decimal(get, p + "cost-in-per-1k"), decimal(get, p + "cost-out-per-1k"), opt(get, p + "currency", null)));
        }
        return new LlmSettings(providers, Duration.ofSeconds(integer(get, "connect-timeout-seconds", 5)),
                Duration.ofSeconds(integer(get, "request-timeout-seconds", 60)), integer(get, "attempts", 3),
                Duration.ofMillis(integer(get, "backoff-millis", 500)), integer(get, "breaker-failures", 5),
                Duration.ofSeconds(integer(get, "breaker-open-seconds", 30)), Duration.ofSeconds(integer(get, "reservation-seconds", 300)),
                integer(get, "passage-chars", 6000), integer(get, "max-passages", 64), Boolean.parseBoolean(opt(get, "allow-external", "false")),
                opt(get, "allow-external-signature", null), opt(get, "owner-public-key-file", null));
    }

    /** The providers a passage of residency {@code allowed} may go to, in order of preference. */
    public List<Provider> within(Residency allowed) {
        return providers.stream().filter(p -> p.residency().ordinal() <= allowed.ordinal()).toList();
    }

    /**
     * What the production profile refuses, each one sentence: the stub (tests only), and any external provider unless the owner signed an
     * allowance for exactly the external providers configured ({@link ExternalAllowance}). Empty when there is nothing to refuse.
     */
    public List<String> productionRefusals() {
        List<String> out = new ArrayList<>();
        for (Provider p : providers) {
            if (p.kind().equals("stub")) {
                out.add(PREFIX + "provider." + p.name() + " is the stub, which exists for tests");
            }
        }
        List<Provider> external = providers.stream().filter(p -> p.residency() == Residency.EXTERNAL).toList();
        if (!external.isEmpty()) {
            String why = ExternalAllowance.refusal(this);
            if (why != null) {
                out.add(why);
            }
        }
        return out;
    }

    private static String opt(Function<String, String> get, String key, String dflt) {
        String v = get.apply(PREFIX + key);
        return v == null || v.isBlank() ? dflt : v.strip();
    }

    private static int integer(Function<String, String> get, String key, int dflt) {
        String v = opt(get, key, String.valueOf(dflt));
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("llm." + key + " must be a whole number: " + v);
        }
    }

    private static BigDecimal decimal(Function<String, String> get, String key) {
        String v = opt(get, key, "0");
        try {
            return new BigDecimal(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("llm." + key + " must be a number: " + v);
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }
}
