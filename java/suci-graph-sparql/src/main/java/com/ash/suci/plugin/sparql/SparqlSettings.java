// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.plugin.sparql;

import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.tools.settings.SettingSpec;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The {@code sparql} provider's options ({@code graph.options} in {@code suci.yaml}), checked once when the store is opened. An error names
 * the option, never its value: a value may be a credential. Immutable.
 *
 * @param queryEndpoint    the SPARQL 1.1 query endpoint ({@code http://host:3030/ds/query} on Fuseki)
 * @param updateEndpoint   the SPARQL 1.1 update endpoint ({@code .../ds/update})
 * @param username         HTTP basic user, or null
 * @param password         HTTP basic password, or null (secret)
 * @param bearerToken      a bearer token, or null (secret); basic and bearer exclude each other
 * @param connectTimeout   how long to wait for a connection
 * @param queryTimeoutCap  the longest a query may run, whatever the caller asks
 * @param writeTimeout     the longest an update may run
 * @param maxScopeGraphs   the most graphs one query may be restricted to (contract §4: starts at 2,000 and is measured)
 * @param maxRequestBytes  the largest query text sent; a larger one is refused with the scope sentence
 * @param maxResponseBytes the largest answer read; a larger one is refused
 * @param timeoutHint      how the store is told the time limit as well: {@code fuseki} (the {@code timeout} parameter, in seconds) or
 *                         {@code none} (set the store's own limit, e.g. Neptune's {@code neptune_query_timeout}); the client enforces the
 *                         limit in every case
 * @param truststore       a PKCS#12 trust store for TLS, or null for the JVM's own trust
 * @param truststorePassword its password, or null (secret)
 * @param logRetentionDays how long the store keeps its own query and update logs: owner decision 6 (the store's logs may hold plaintext
 *                         after a shred), so it must be stated and low
 * @param allowPlainHttp   the endpoints may be plain {@code http} on another machine (a private network the operator vouches for; stated in
 *                         LIMITS). Never with credentials. Without it, only {@code https}, or {@code http} to this machine
 */
public record SparqlSettings(URI queryEndpoint, URI updateEndpoint, String username, String password, String bearerToken,
        Duration connectTimeout, Duration queryTimeoutCap, Duration writeTimeout, int maxScopeGraphs, int maxRequestBytes, long maxResponseBytes,
        String timeoutHint, String truststore, String truststorePassword, int logRetentionDays, boolean allowPlainHttp) {

    /** The longest log retention the plugin accepts on the store (days): a shredded Edition may live that long in the store's logs. */
    public static final int MAX_LOG_RETENTION_DAYS = 30;

    static final String GROUP = "graph.options (sparql)";

    /** The options, as {@link com.ash.suci.graph.spi.GraphProvider#settings()} lists them. */
    public static final List<SettingSpec> SPECS = List.of(
            spec("query-endpoint", "uri", true, null, "The SPARQL 1.1 query endpoint, e.g. https://store:3030/ds/query.", false),
            spec("update-endpoint", "uri", true, null, "The SPARQL 1.1 update endpoint, e.g. https://store:3030/ds/update.", false),
            spec("username", "string", false, null, "HTTP basic user name.", false),
            spec("password", "string", false, null, "HTTP basic password.", true),
            spec("bearer-token", "string", false, null, "A bearer token, instead of basic credentials.", true),
            spec("connect-timeout-ms", "int", false, "5000", "How long to wait for a connection to the store.", false),
            spec("query-timeout-ms", "int", false, "30000", "The longest a query may run on the store, whatever the caller asks.", false),
            spec("write-timeout-ms", "int", false, "60000", "The longest one batch of changes may take to apply.", false),
            spec("max-scope-graphs", "int", false, "2000", "The most named graphs one query may be restricted to.", false),
            spec("max-request-bytes", "int", false, "1048576", "The largest query text sent to the store.", false),
            spec("max-response-bytes", "long", false, "67108864", "The largest answer read from the store.", false),
            spec("timeout-hint", "string", false, "fuseki", "How the store is told the time limit: fuseki or none.", false),
            spec("truststore", "path", false, null, "A PKCS#12 trust store for the store's TLS certificate.", false),
            spec("truststore-password", "string", false, null, "The trust store's password.", true),
            spec("log-retention-days", "int", true, null, "How long the store keeps its own logs (at most " + MAX_LOG_RETENTION_DAYS
                    + "): they may hold a shredded Edition's text until then.", false),
            spec("allow-plain-http", "boolean", false, "false", "Lets the endpoints be plain http on another machine, without credentials "
                    + "(queries, answers and the Editions' statements then cross the network in clear text).", false));

    private static final Set<String> NAMES = new TreeSet<>(SPECS.stream().map(SettingSpec::name).toList());

    /** Reads and checks the options; unknown options are refused by name. */
    public static SparqlSettings of(Map<String, String> options) {
        Map<String, String> o = options == null ? Map.of() : options;
        for (String k : o.keySet()) {
            if (!NAMES.contains(k)) {
                throw invalid("The sparql graph provider has no option '" + k + "'; it has " + NAMES + ".");
            }
        }
        URI query = endpoint(o, "query-endpoint");
        URI update = endpoint(o, "update-endpoint");
        String user = blankToNull(o.get("username"));
        String password = blankToNull(o.get("password"));
        String bearer = blankToNull(o.get("bearer-token"));
        if ((user == null) != (password == null)) {
            throw invalid("The sparql graph provider needs both username and password, or neither.");
        }
        if (user != null && bearer != null) {
            throw invalid("The sparql graph provider takes basic credentials or a bearer token, not both.");
        }
        if (user != null && user.indexOf(':') >= 0) {
            throw invalid("The sparql graph provider's username may not contain a colon.");
        }
        boolean credentials = user != null || bearer != null;
        String plain = o.getOrDefault("allow-plain-http", "false").trim().toLowerCase(Locale.ROOT);
        if (!Set.of("true", "false").contains(plain)) {
            throw invalid("The sparql graph provider's allow-plain-http is true or false.");
        }
        boolean allowPlain = "true".equals(plain);
        for (URI u : List.of(query, update)) {
            if (!"http".equals(u.getScheme()) || loopback(u.getHost())) {
                continue;
            }
            // a credential sent in clear text is a credential given away, except to this machine
            if (credentials) {
                throw invalid("The sparql graph provider sends credentials only over https, or to this machine.");
            }
            // the Editions' statements and every answer cross the network: in clear text only when the operator says so
            if (!allowPlain) {
                throw invalid("The sparql graph provider reaches another machine only over https, unless allow-plain-http is true.");
            }
        }
        String hint = o.getOrDefault("timeout-hint", "fuseki").trim().toLowerCase(Locale.ROOT);
        if (!Set.of("fuseki", "none").contains(hint)) {
            throw invalid("The sparql graph provider's timeout-hint is fuseki or none.");
        }
        String trust = blankToNull(o.get("truststore"));
        String trustPassword = blankToNull(o.get("truststore-password"));
        if (trust == null && trustPassword != null) {
            throw invalid("The sparql graph provider has a truststore-password but no truststore.");
        }
        String retention = blankToNull(o.get("log-retention-days"));
        if (retention == null) {
            throw invalid("The sparql graph provider needs log-retention-days: how long the store keeps its own logs, at most "
                    + MAX_LOG_RETENTION_DAYS + ".");
        }
        int days = (int) number(o, "log-retention-days", 0, MAX_LOG_RETENTION_DAYS, 0);
        return new SparqlSettings(query, update, user, password, bearer,
                Duration.ofMillis(number(o, "connect-timeout-ms", 100, 600_000, 5_000)),
                Duration.ofMillis(number(o, "query-timeout-ms", 100, 3_600_000, 30_000)),
                Duration.ofMillis(number(o, "write-timeout-ms", 100, 3_600_000, 60_000)),
                (int) number(o, "max-scope-graphs", 1, 1_000_000, 2_000),
                (int) number(o, "max-request-bytes", 1_024, 256L << 20, 1L << 20),
                number(o, "max-response-bytes", 1_024, 1L << 34, 64L << 20),
                hint, trust, trustPassword, days, allowPlain);
    }

    /** Never shows a credential. */
    @Override
    public String toString() {
        return "SparqlSettings[query=" + queryEndpoint + ", update=" + updateEndpoint + ", auth=" + (bearerToken != null ? "bearer"
                : username != null ? "basic" : "none") + ", maxScopeGraphs=" + maxScopeGraphs + ", timeoutHint=" + timeoutHint + "]";
    }

    private static SettingSpec spec(String name, String type, boolean required, String def, String description, boolean secret) {
        return new SettingSpec(name, type, required, def, description, secret, GROUP);
    }

    private static URI endpoint(Map<String, String> o, String name) {
        String v = blankToNull(o.get(name));
        if (v == null) {
            throw invalid("The sparql graph provider needs " + name + ".");
        }
        URI u;
        try {
            u = URI.create(v.trim());
        } catch (IllegalArgumentException e) {
            throw invalid("The sparql graph provider's " + name + " is not a URL.");
        }
        if (!("http".equals(u.getScheme()) || "https".equals(u.getScheme())) || u.getHost() == null || u.getRawUserInfo() != null
                || u.getRawFragment() != null) {
            throw invalid("The sparql graph provider's " + name + " is an http or https URL without credentials in it.");
        }
        return u;
    }

    private static long number(Map<String, String> o, String name, long min, long max, long def) {
        String v = blankToNull(o.get(name));
        if (v == null) {
            return def;
        }
        try {
            long n = Long.parseLong(v.trim());
            if (n >= min && n <= max) {
                return n;
            }
        } catch (NumberFormatException e) {
            // the sentence below says what is wanted
        }
        throw invalid("The sparql graph provider's " + name + " is a whole number from " + min + " to " + max + ".");
    }

    /** This machine: {@code localhost}, an IPv4 literal in 127.0.0.0/8, or {@code ::1}; never a name that merely starts with "127.". */
    static boolean loopback(String host) {
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        if (h.equals("localhost") || h.equals("[::1]") || h.equals("::1")) {
            return true;
        }
        String[] parts = h.split("\\.", -1);
        if (parts.length != 4 || !parts[0].equals("127")) {
            return false;
        }
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3 || !p.chars().allMatch(c -> c >= '0' && c <= '9') || Integer.parseInt(p) > 255) {
                return false;
            }
        }
        return true;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static GraphException invalid(String message) {
        return new GraphException(GraphException.Kind.INVALID, message);
    }
}
