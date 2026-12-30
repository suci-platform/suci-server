// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.hosted;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/**
 * The one place in the server that opens a connection off the host (S15 §5): every request of the hosted embedder and of the hosted language-model
 * adapters goes through here, so one class is reviewed and tested for the rules below. The JDK's {@code java.net.http.HttpClient}, no native
 * code, the same on Linux and Windows.
 *
 * <ul>
 * <li>{@code https} with TLS 1.2 or later; the JDK's trust store plus {@link HostedSettings#caFile()}; the client certificate when one is set.
 * Plain {@code http} only to a loopback address ({@link HostedSettings#from} refuses anything else at start).</li>
 * <li>Plain {@code http} only when the host's resolved address {@code isLoopbackAddress()} (a name such as {@code localhost} is not taken on
 * its word); anything else is {@link HostedException.Kind#CONFIG}.</li>
 * <li>Redirects are never followed: a 3xx is {@link HostedException.Kind#REFUSED} and nothing is sent to the address it names.</li>
 * <li>No proxy unless {@link HostedSettings#proxy()} names one (never the system's default selector).</li>
 * <li>The key goes in {@link HostedSettings#authHeader()} and nowhere else; no user, session or principal identifier is ever sent.</li>
 * <li>A body is read only from a 2xx answer. Any other answer's body is discarded unread and never stored or shown: the exception carries the
 * status, the provider's {@code Retry-After} and Sūci's one sentence ({@link HostedException#kindOf}).</li>
 * </ul>
 *
 * <p>Thread-safe once open: one instance serves every caller of its endpoint (the JDK client is shared and immutable).
 *
 * <p>S15 foundation: the signatures. The {@code s15-llm} lane builds the body; until then {@link #open} refuses, so nothing can be sent.
 */
public final class HostedHttp implements AutoCloseable {

    /** A 2xx answer: its status and its body, as UTF-8 text. */
    public record Response(int status, String body) {
    }

    private final HostedSettings settings;

    private HostedHttp(HostedSettings settings) {
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /**
     * Opens the client for one endpoint: reads the CA and client certificate files and builds the TLS context, so that a file that cannot be used
     * stops the caller at start ({@link HostedException.Kind#CONFIG}, one sentence naming the setting) instead of at the first request.
     *
     * @param connectTimeout how long a connection may take to open (the query path's is short: design §4)
     */
    public static HostedHttp open(HostedSettings settings, Duration connectTimeout) throws HostedException {
        Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(connectTimeout, "connectTimeout");
        throw new HostedException(HostedException.Kind.CONFIG, 0, null, "Hosted connections are not built in this version of the server.");
    }

    /**
     * POSTs one JSON body to {@link HostedSettings#endpoint()}, with {@code Content-Type} and {@code Accept} {@code application/json}, the key's
     * header, and {@code headers} (a protocol's own, such as a pinned API version; never the key, never an identifier of a person).
     *
     * @param timeout the whole request's deadline
     * @return the 2xx answer
     * @throws HostedException for anything else; never carrying the answer's body
     */
    public Response post(String json, Map<String, String> headers, Duration timeout) throws HostedException {
        throw new HostedException(HostedException.Kind.CONFIG, 0, null, "Hosted connections are not built in this version of the server.");
    }

    public HostedSettings settings() {
        return settings;
    }

    /** The endpoint's host, for audit records and status. */
    public String host() {
        return settings.host();
    }

    @Override
    public void close() {
        // the JDK client closes with the instance in the s15-llm lane's body
    }
}
