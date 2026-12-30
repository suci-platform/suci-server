// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.provider;

import com.ash.suci.hosted.HostedException;
import com.ash.suci.hosted.HostedHttp;
import com.ash.suci.hosted.HostedSettings;
import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.spi.ProviderException;
import java.time.Duration;
import java.util.Map;
import java.util.function.Function;

/**
 * How a language-model adapter that speaks HTTP reaches its endpoint (S15 §4, §5): through {@link HostedHttp} only, with the endpoint's
 * {@link HostedSettings} made from the provider's own settings ({@code suci.llm.provider.<name>.*}), and every failure turned into a
 * {@link ProviderException} that carries the HTTP status and Sūci's one sentence, never the provider's body and never the key.
 */
public final class HostedRoute {

    private HostedRoute() {
    }

    /**
     * The endpoint of one configured provider. Its base URL, path, residency, key file and key header are the provider's settings as
     * {@link LlmSettings} read them; the TLS and proxy settings ({@code ca-file}, {@code client-cert-file}, {@code client-key-file},
     * {@code proxy}) and a key given as {@code api-key} (secrets.ini or the environment) come from {@code launch} under the same prefix.
     *
     * @param launch the launch settings (a property's value, or null); null reads none, as a provider built in code has none
     * @throws IllegalArgumentException with one sentence naming the setting, at start
     */
    public static HostedSettings settings(LlmSettings.Provider p, Function<String, String> launch) {
        String prefix = LlmSettings.PREFIX + "provider." + p.name() + ".";
        Map<String, String> fixed = new java.util.HashMap<>();
        fixed.put(HostedSettings.BASE_URL, p.baseUrl());
        fixed.put(HostedSettings.PATH, p.path());
        fixed.put(HostedSettings.RESIDENCY, p.residency().wire());
        fixed.put(HostedSettings.AUTH_HEADER, p.authHeader());
        fixed.put(HostedSettings.API_KEY + "-file", p.apiKeyFile());
        Function<String, String> get = k -> {
            if (k.startsWith(prefix)) {
                String local = k.substring(prefix.length());
                if (fixed.containsKey(local)) {
                    return fixed.get(local);
                }
            }
            return launch == null ? null : launch.apply(k);
        };
        return HostedSettings.from(prefix, p.path(), get)
                .orElseThrow(() -> new IllegalArgumentException(prefix + HostedSettings.BASE_URL + " is required for a provider of kind " + p.kind() + "."));
    }

    /** Opens the endpoint at start: a CA or certificate file that cannot be used stops the provider here, with one sentence. */
    static HostedHttp open(HostedSettings s, Duration connectTimeout) {
        try {
            return HostedHttp.open(s, connectTimeout);
        } catch (HostedException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    /** A failure of the endpoint as the gateway's retry wrapper reads it: 429, 529 and 5xx try again (after Retry-After), the rest do not. */
    static ProviderException failure(String provider, HostedException e) {
        ProviderException.Kind kind = switch (e.kind()) {
            case UNAVAILABLE -> ProviderException.Kind.UNAVAILABLE;
            case TIMEOUT -> ProviderException.Kind.TIMEOUT;
            case UNAUTHORIZED, REFUSED, CONFIG -> ProviderException.Kind.REJECTED;
        };
        String sentence = switch (e.kind()) {
            case UNAUTHORIZED -> "The provider " + provider + " refused its key with HTTP " + e.status() + ".";
            case TIMEOUT -> e.status() > 0 ? "The provider " + provider + " answered HTTP " + e.status() + "." : "The provider " + provider + " did not answer in time.";
            case UNAVAILABLE -> e.status() > 0 ? "The provider " + provider + " answered HTTP " + e.status() + "." : "The provider " + provider + " could not be reached.";
            case REFUSED -> e.status() > 0 ? "The provider " + provider + " refused the request with HTTP " + e.status() + "."
                    : "The provider " + provider + " answered something its protocol does not allow.";
            case CONFIG -> "The provider " + provider + " cannot be used with its settings.";
        };
        // the cause is not kept: HostedException carries no body or key, but nothing below it is needed in a log line
        return new ProviderException(kind, sentence, e.retryAfter(), null);
    }
}
