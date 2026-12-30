// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.hosted;

import com.ash.suci.tools.settings.Secrets;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * One hosted endpoint as the launch settings name it, under a prefix ({@code suci.search.embed.hosted.} for the hosted embedder,
 * {@code suci.llm.provider.<name>.} for a hosted language model). No Admin override row can set these (the prefixes are launch settings only),
 * and a model's own facts (name, revision, dimensions) are never among them: they are the model's identity, approved by two people.
 *
 * <pre>
 * base-url: https://gateway.bank.example        # none (the default): nothing hosted on this node
 * path: /v1/embeddings                          # the caller's default when unset (Azure: /openai/deployments/&lt;name&gt;/embeddings?api-version=...)
 * residency: bank-cloud                         # required: local, bank-cloud or external
 * api-key:                                      # a secret: secrets.ini, the api-key-file twin or the environment only
 * auth-header: Authorization                    # sent as "Bearer &lt;key&gt;"; any other name (api-key, x-api-key) carries the key as it is
 * ca-file: client-cert-file: client-key-file:   # PEM files: a CA trusted beside the JDK's, and a client certificate (mutual TLS)
 * proxy: host:port                              # none unless named
 * </pre>
 *
 * <p>Refused at start, each with one sentence: a URL that is not http or https, or carries a user, query or fragment; plain {@code http} to a
 * host that is not a loopback address; no residency, or one that is not a class; a header name that is not a plain token; a client
 * certificate without its key; a proxy that is not {@code host:port}.
 *
 * @param endpoint       the URL every request goes to: the base URL and the path
 * @param residency      how far a text travels when sent there ({@link Residencies})
 * @param apiKey         the key, or null when the endpoint takes none (a loopback model server)
 * @param authHeader     the header the key goes in
 * @param caFile         a PEM file of CA certificates trusted beside the JDK's, or null
 * @param clientCertFile the client certificate's PEM file, or null
 * @param clientKeyFile  its private key's PEM file (PKCS#8), or null
 * @param proxy          the proxy to go through, unresolved, or null for none
 */
public record HostedSettings(URI endpoint, String residency, Secret apiKey, String authHeader, Path caFile, Path clientCertFile, Path clientKeyFile,
        InetSocketAddress proxy) {

    public static final String BASE_URL = "base-url";
    public static final String PATH = "path";
    public static final String RESIDENCY = "residency";
    public static final String API_KEY = "api-key";
    public static final String AUTH_HEADER = "auth-header";
    public static final String CA_FILE = "ca-file";
    public static final String CLIENT_CERT_FILE = "client-cert-file";
    public static final String CLIENT_KEY_FILE = "client-key-file";
    public static final String PROXY = "proxy";
    public static final String DEFAULT_AUTH_HEADER = "Authorization";

    /** Headers the JDK or HTTP itself owns: never the key's. */
    private static final Set<String> NOT_FOR_THE_KEY = Set.of("host", "connection", "content-length", "content-type", "expect", "upgrade", "accept",
            "transfer-encoding", "te", "trailer", "via", "proxy-authorization");

    /**
     * Every rule on where a text may go is kept here, so a record built in code is held to them as one read from the settings (S15 §5);
     * {@link #from} parses, and names the setting in its sentence.
     */
    public HostedSettings {
        Objects.requireNonNull(endpoint, "endpoint");
        residency = Residencies.of(residency);
        Objects.requireNonNull(authHeader, "authHeader");
        switch (fault(endpoint)) {
            case SCHEME -> throw new IllegalArgumentException("A hosted endpoint is an https URL with a host.");
            case PARTS -> throw new IllegalArgumentException("A hosted endpoint carries no user or fragment.");
            case PLAIN_HTTP -> throw new IllegalArgumentException("A hosted endpoint uses plain http to " + bare(endpoint.getHost())
                    + ", which is not this host; only https may leave it.");
            case NONE -> {
            }
        }
        if (!header(authHeader)) {
            throw new IllegalArgumentException("A hosted endpoint's key goes in a header of its own, such as Authorization, api-key or x-api-key.");
        }
        if ((clientCertFile == null) != (clientKeyFile == null)) {
            throw new IllegalArgumentException("A client certificate and its key go together.");
        }
    }

    /** What is wrong with an endpoint. A query may come from the path (Azure's {@code api-version}): only {@link #from} refuses one in the base URL. */
    enum Fault { NONE, SCHEME, PARTS, PLAIN_HTTP }

    static Fault fault(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        if (!(scheme.equals("https") || scheme.equals("http")) || host == null || host.isEmpty()) {
            return Fault.SCHEME;
        }
        if (uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            return Fault.PARTS;
        }
        return scheme.equals("http") && !loopback(host) ? Fault.PLAIN_HTTP : Fault.NONE;
    }

    /** A plain header token that HTTP or the JDK does not own. */
    static boolean header(String name) {
        return name.matches("[A-Za-z0-9][A-Za-z0-9-]{0,63}") && !NOT_FOR_THE_KEY.contains(name.toLowerCase(Locale.ROOT));
    }

    /**
     * The endpoint under {@code prefix}, or none when its {@code base-url} is not set: hosted work is off unless the operator names an endpoint.
     *
     * @param prefix      the settings' prefix, ending in a dot
     * @param defaultPath the path when {@code path} is not set
     * @param get         a setting's value, or null
     */
    public static Optional<HostedSettings> from(String prefix, String defaultPath, Function<String, String> get) {
        Function<String, String> at = k -> {
            String v = get.apply(prefix + k);
            return v == null || v.isBlank() ? null : v.strip();
        };
        String base = at.apply(BASE_URL);
        if (base == null) {
            return Optional.empty();
        }
        URI uri;
        try {
            uri = new URI(base);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(prefix + BASE_URL + " is not a URL.");
        }
        Fault fault = fault(uri);
        if (fault == Fault.NONE && uri.getRawQuery() != null) {
            fault = Fault.PARTS;                                  // a query belongs to the path, never the base URL
        }
        switch (fault) {
            case SCHEME -> throw new IllegalArgumentException(prefix + BASE_URL + " is an https URL with a host.");
            case PARTS -> throw new IllegalArgumentException(prefix + BASE_URL + " carries no user, query or fragment (the key goes in " + prefix + API_KEY
                    + ").");
            case PLAIN_HTTP -> throw new IllegalArgumentException(prefix + BASE_URL + " uses plain http to " + bare(uri.getHost())
                    + ", which is not this host; only https may leave it.");
            case NONE -> {
            }
        }
        String path = Optional.ofNullable(at.apply(PATH)).orElse(defaultPath);
        URI endpoint;
        try {
            endpoint = new URI(stripSlash(base) + (path.startsWith("/") ? path : "/" + path));
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(prefix + PATH + " is not a URL path.");
        }
        String residency = at.apply(RESIDENCY);
        if (residency == null || !Residencies.ALL.contains(residency)) {
            throw new IllegalArgumentException(prefix + RESIDENCY + " is required, and is local, bank-cloud or external.");
        }
        String header = Optional.ofNullable(at.apply(AUTH_HEADER)).orElse(DEFAULT_AUTH_HEADER);
        if (!header(header)) {
            throw new IllegalArgumentException(prefix + AUTH_HEADER + " is a header name of its own, such as Authorization, api-key or x-api-key.");
        }
        String written = Secrets.secret(at, prefix, API_KEY);
        if (at.apply(API_KEY + "-file") != null && (written == null || written.isBlank())) {
            // an empty mounted secret would send every request without its key
            throw new IllegalArgumentException(prefix + API_KEY + "-file names a file whose first line is empty.");
        }
        Secret key = Secret.of(written);
        Path cert = path(prefix, CLIENT_CERT_FILE, at), clientKey = path(prefix, CLIENT_KEY_FILE, at);
        if ((cert == null) != (clientKey == null)) {
            throw new IllegalArgumentException(prefix + CLIENT_CERT_FILE + " and " + prefix + CLIENT_KEY_FILE + " are set together or not at all.");
        }
        return Optional.of(new HostedSettings(endpoint, residency, key, header, path(prefix, CA_FILE, at), cert, clientKey, proxy(prefix, at.apply(PROXY))));
    }

    /** The endpoint's host, as written to every audit record of a send (never the full URL, which may name a deployment). */
    public String host() {
        return bare(endpoint.getHost());
    }

    /** Whether a text sent here leaves this host. */
    public boolean leavesHost() {
        return !loopback(endpoint.getHost());
    }

    /** The key's header value: {@code Bearer <key>} in {@code Authorization}, the key itself in any other header; null without a key. */
    String authValue() {
        if (apiKey == null) {
            return null;
        }
        return authHeader.equalsIgnoreCase(DEFAULT_AUTH_HEADER) ? "Bearer " + apiKey.reveal() : apiKey.reveal();
    }

    /**
     * Whether {@code host} (a name or an address, IPv6 with or without brackets) is this host by a loopback address or {@code localhost}. By the
     * name only: {@link HostedHttp} connects over plain http only when the resolved address {@code isLoopbackAddress()} too.
     */
    public static boolean loopback(String host) {
        String h = bare(host).toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.equals("::1") || h.equals("0:0:0:0:0:0:0:1") || h.matches("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }

    private static String bare(String host) {
        String h = host == null ? "" : host;
        return h.startsWith("[") && h.endsWith("]") ? h.substring(1, h.length() - 1) : h;
    }

    private static String stripSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static Path path(String prefix, String key, Function<String, String> at) {
        String v = at.apply(key);
        try {
            return v == null ? null : Path.of(v);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException(prefix + key + " is not a file path on this system.");
        }
    }

    /** {@code host:port} or {@code [v6]:port}, unresolved: nothing is looked up at start. */
    private static InetSocketAddress proxy(String prefix, String v) {
        if (v == null) {
            return null;
        }
        int colon = v.lastIndexOf(':');
        String host = colon < 0 ? "" : bare(v.substring(0, colon));
        try {
            int port = Integer.parseInt(v.substring(colon + 1));
            if (!host.isEmpty() && port >= 1 && port <= 65_535) {
                return InetSocketAddress.createUnresolved(host, port);
            }
        } catch (NumberFormatException e) {
            // the sentence below
        }
        throw new IllegalArgumentException(prefix + PROXY + " is host:port.");
    }
}
