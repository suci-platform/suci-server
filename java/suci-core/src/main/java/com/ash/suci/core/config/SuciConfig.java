// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.config;

import com.ash.suci.tools.settings.Placeholders;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * One node's configuration (F-OPS-01): the {@code suci.*} properties, managed as Drishti's server manages {@code drishti.*}: defaults in
 * the server's {@code application.yaml} with {@code ${SUCI_...:default}} placeholders, then the site's {@code application.local.yaml}, then the
 * settings files ({@code -Dsuci.settings.file=/abs/base.ini,/abs/secrets.ini}, a later file wins), then environment and command line
 * (Spring's own order). The server binds them and calls {@link #fromProperties}; {@link #parse} reads the same keys from YAML (tools, tests).
 * Values may use placeholders (quote one that has a default, {@code "${key:default}"}: YAML reads the colon) ({@code ${SUCI_DB_PASSWORD}}, {@code ${key:default}}), resolved by Sūci Tools' one resolver
 * (system properties, then the environment), so secrets stay out of the file. An unknown key is an error, so a typo never passes silently.
 *
 * <pre>
 * node:
 *   id: suci-1                      # unique in the cluster
 *   address: https://suci-1:8443
 * database:
 *   url: jdbc:postgresql://db:5432/suci
 *   user: suci
 *   password: ${SUCI_DB_PASSWORD}
 *   pool-size: 20
 * lake:
 *   root: s3://bank-suci-lake/
 *   format: delta                   # delta | iceberg
 * cluster:
 *   heartbeat-seconds: 5
 *   lease-seconds: 15
 * graph:                           # optional; default: the graph in PostgreSQL
 *   provider: neo4j                 # postgres (built in) | neo4j | neptune | a SPARQL store | ... (plugins)
 *   plugins-dir: /opt/suci/plugins  # one folder per plugin: its jar and its libraries
 *   plugin-sha256: 3f9a...          # optional: only the plugin with this digest is loaded (Sprint 12)
 *   options:                        # the provider's own settings (checked by the provider)
 *     endpoint: https://...:8182
 * </pre>
 */
public record SuciConfig(Node node, Database database, Lake lake, Cluster cluster, Graph graph, Auth auth) {

    /** The prefix of every Sūci server property. */
    public static final String PREFIX = "suci";

    /** The sections, under {@link #PREFIX}. */
    public static final Set<String> SECTIONS = Set.of("node", "database", "lake", "cluster", "graph", "auth");

    /** The PostgreSQL schema every Sūci object lives in (ADR-019); never public, and not configurable. */
    public static final String SCHEMA = "suci";

    public record Node(String id, String address) {
        public Node {
            require(id != null && id.matches("[a-z0-9][a-z0-9-]{0,62}"), "node.id must be 1-63 lower-case letters, digits or '-': " + id);
        }
    }

    public record Database(String url, String user, String password, int poolSize) {
        public Database {
            require(url != null && url.startsWith("jdbc:postgresql:"), "database.url must be a jdbc:postgresql: URL");
            require(user != null && !user.isBlank(), "database.user is required");
            require(poolSize >= 1 && poolSize <= 500, "database.pool-size must be 1..500: " + poolSize);
        }

        /** Never shows the password. */
        @Override
        public String toString() {
            return "Database[url=" + url + ", user=" + user + ", password=••••, poolSize=" + poolSize + "]";
        }
    }

    public record Lake(String root, String format) {
        public Lake {
            require(root != null && !root.isBlank(), "lake.root is required");
            // the Aerospike client is left out of the server's build (its gnu-crypto is GPL-labelled): refused before the format rule, in one sentence
            require(!"aerospike".equalsIgnoreCase(format) && !root.strip().toLowerCase(java.util.Locale.ROOT).startsWith("aerospike:"),
                    "Sūci Server does not support aerospike lakes (the Aerospike client is left out of its build for licence reasons): use a delta or iceberg lake.");
            require("delta".equals(format) || "iceberg".equals(format), "lake.format must be delta or iceberg: " + format);
        }
    }

    public record Cluster(int heartbeatSeconds, int leaseSeconds) {
        public Cluster {
            require(heartbeatSeconds >= 1, "cluster.heartbeat-seconds must be at least 1");
            require(leaseSeconds >= 3 * heartbeatSeconds, "cluster.lease-seconds must be at least 3 heartbeats (a lease outlives two missed beats)");
        }
    }

    /** The graph store (ADR-020): a provider name and its own options, which the provider checks against its declared settings. */
    public record Graph(String provider, String pluginsDir, String pluginSha256, Map<String, String> options) {
        public static final String DEFAULT_PROVIDER = "postgres";

        /**
         * {@code pluginSha256} (Sprint 12, {@code graph.plugin-sha256}): the digest of the one plugin the server may load from
         * {@code plugins-dir} (GraphProviders.pluginSha256); null loads any plugin there.
         */
        public Graph {
            require(provider != null && provider.matches("[a-z][a-z0-9-]*"), "graph.provider must be a lower-case name: " + provider);
            require(pluginsDir == null || java.nio.file.Path.of(pluginsDir).isAbsolute(), "graph.plugins-dir must be an absolute path: " + pluginsDir);
            pluginSha256 = pluginSha256 == null || pluginSha256.isBlank() ? null : pluginSha256.trim().toLowerCase(java.util.Locale.ROOT);
            require(pluginSha256 == null || pluginSha256.matches("[0-9a-f]{64}"), "graph.plugin-sha256 must be 64 hexadecimal characters");
            require(pluginSha256 == null || pluginsDir != null, "graph.plugin-sha256 needs graph.plugins-dir");
            options = Map.copyOf(options);
        }

        /** The form before Sprint 12: no plugin pinned. */
        public Graph(String provider, String pluginsDir, Map<String, String> options) {
            this(provider, pluginsDir, null, options);
        }

        /** Never shows option values: they may hold credentials. */
        @Override
        public String toString() {
            return "Graph[provider=" + provider + ", pluginsDir=" + pluginsDir + ", pluginSha256=" + pluginSha256 + ", options="
                    + new TreeSet<>(options.keySet()) + "]";
        }
    }

    /**
     * Sign-in (as Drishti's server and console do it): the server keeps users and sessions; the console proves each call with a short-lived
     * HS256 token signed with {@code token-secret}, a secret the two share. {@code enabled: false} (development only) lets every call act as
     * the development user. {@code session-hours}: how long a sign-in lasts.
     */
    public record Auth(boolean enabled, String tokenSecret, int sessionHours) {
        public Auth {
            require(!enabled || (tokenSecret != null && tokenSecret.length() >= 32), "auth.token-secret must be at least 32 characters when auth is enabled");
            require(sessionHours >= 1 && sessionHours <= 24, "auth.session-hours must be 1..24: " + sessionHours);
        }

        /** Never shows the secret. */
        @Override
        public String toString() {
            return "Auth[enabled=" + enabled + ", tokenSecret=••••, sessionHours=" + sessionHours + "]";
        }
    }

    /**
     * From flat properties under {@code suci.}, without the prefix ({@code node.id}, {@code database.pool-size}, {@code graph.options.endpoint}),
     * as Spring binds them. Blank values count as unset (an unset {@code ${VAR:}} placeholder); keys outside the sections are not this record's.
     */
    public static SuciConfig fromProperties(Map<String, String> flat) {
        Map<String, Object> root = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : new java.util.TreeMap<>(flat).entrySet()) {
            String[] parts = e.getKey().split("\\.", 2);
            if (parts.length < 2 || !SECTIONS.contains(parts[0]) || e.getValue() == null || e.getValue().isBlank()) {
                continue;
            }
            if (parts[0].equals("auth") && parts[1].startsWith("oidc.")) {
                continue;                                    // sign-in with a provider: the server's OidcSettings reads and checks these
            }
            if (parts[0].equals("graph") && (parts[1].startsWith("lens.") || parts[1].startsWith("query."))) {
                continue;                                    // the Graph Lens and the query limits: their own components read these
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> section = (Map<String, Object>) root.computeIfAbsent(parts[0], k -> new LinkedHashMap<String, Object>());
            if (parts[0].equals("graph") && parts[1].startsWith("options.")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> options = (Map<String, Object>) section.computeIfAbsent("options", k -> new LinkedHashMap<String, Object>());
                options.put(parts[1].substring("options.".length()), e.getValue());
            } else {
                section.put(parts[1], e.getValue());
            }
        }
        return build(root, null);
    }

    /** Parses the text of a {@code suci.yaml}. */
    public static SuciConfig parse(String yaml, Function<String, String> view) {
        Object doc;
        try {
            doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        } catch (RuntimeException e) {
            throw new SuciConfigException("suci.yaml is not valid YAML: " + e.getMessage());
        }
        Map<String, Object> root = map(doc, "the document");
        return build(root, view);
    }

    private static SuciConfig build(Map<String, Object> root, Function<String, String> view) {
        allow(root, "", SECTIONS);
        Map<String, Object> n = section(root, "node", Set.of("id", "address"));
        // allow-unlimited-temp-files is read by the server's start checks (production refuses no temp_file_limit without it)
        Map<String, Object> d = section(root, "database", Set.of("url", "user", "password", "pool-size", "allow-unlimited-temp-files"));
        Map<String, Object> l = section(root, "lake", Set.of("root", "format", "s3", "s3.endpoint", "s3.region", "s3.path-style", "s3.access-key", "s3.secret-key"));
        Map<String, Object> c = root.containsKey("cluster") ? section(root, "cluster", Set.of("heartbeat-seconds", "lease-seconds")) : Map.of();
        Map<String, Object> a = root.containsKey("auth") ? section(root, "auth", Set.of("enabled", "token-secret", "session-hours")) : Map.of();
        return new SuciConfig(
                new Node(str(n, "node.id", null, view), str(n, "node.address", null, view)),
                new Database(str(d, "database.url", null, view), str(d, "database.user", null, view),
                        str(d, "database.password", "", view), num(d, "database.pool-size", 10, view)),
                new Lake(str(l, "lake.root", null, view), str(l, "lake.format", "delta", view)),
                new Cluster(num(c, "cluster.heartbeat-seconds", 5, view), num(c, "cluster.lease-seconds", 15, view)),
                graph(root, view),
                new Auth(bool(a, "auth.enabled", true, view), str(a, "auth.token-secret", "", view), num(a, "auth.session-hours", 10, view)));
    }

    private static Graph graph(Map<String, Object> root, Function<String, String> view) {
        if (!root.containsKey("graph")) {
            return new Graph(Graph.DEFAULT_PROVIDER, null, Map.of());
        }
        Map<String, Object> g = section(root, "graph", Set.of("provider", "plugins-dir", "plugin-sha256", "options"));
        Map<String, String> options = new LinkedHashMap<>();
        if (g.get("options") != null) {
            map(g.get("options"), "graph.options").forEach((k, v) -> options.put(k, str(Map.of("x", v), "graph.options." + k, null, view, "x")));
        }
        String dir = g.get("plugins-dir") == null ? null : str(g, "graph.plugins-dir", null, view);
        String sha = g.get("plugin-sha256") == null ? null : str(g, "graph.plugin-sha256", null, view);
        return new Graph(str(g, "graph.provider", Graph.DEFAULT_PROVIDER, view), dir, sha, options);
    }

    private static Map<String, Object> section(Map<String, Object> root, String name, Set<String> keys) {
        require(root.containsKey(name), "section '" + name + "' is required");
        Map<String, Object> m = map(root.get(name), name);
        allow(m, name + ".", keys);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o, String what) {
        require(o instanceof Map, what + " must be a mapping");
        Map<String, Object> out = new LinkedHashMap<>();
        ((Map<Object, Object>) o).forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static void allow(Map<String, Object> m, String prefix, Set<String> keys) {
        Set<String> unknown = new TreeSet<>(m.keySet());
        unknown.removeAll(keys);
        require(unknown.isEmpty(), "unknown key(s): " + unknown.stream().map(k -> prefix + k).toList() + "; allowed: " + new TreeSet<>(keys));
    }

    private static String str(Map<String, Object> m, String key, String dflt, Function<String, String> view) {
        return str(m, key, dflt, view, key.substring(key.indexOf('.') + 1));
    }

    private static String str(Map<String, Object> m, String key, String dflt, Function<String, String> view, String field) {
        Object v = m.get(field);
        if (v == null) {
            require(dflt != null, key + " is required");
            return dflt;
        }
        require(!(v instanceof Map) && !(v instanceof List), key + " must be a single value");
        try {
            return Placeholders.require(String.valueOf(v), view);
        } catch (RuntimeException e) {
            throw new SuciConfigException(key + ": " + e.getMessage());
        }
    }

    private static int num(Map<String, Object> m, String key, int dflt, Function<String, String> view) {
        String s = str(m, key, String.valueOf(dflt), view);
        try {
            return Integer.parseInt(s.strip());
        } catch (NumberFormatException e) {
            throw new SuciConfigException(key + " must be a whole number: " + s);
        }
    }

    private static boolean bool(Map<String, Object> m, String key, boolean dflt, Function<String, String> view) {
        String s = str(m, key, String.valueOf(dflt), view).strip().toLowerCase(java.util.Locale.ROOT);
        require(s.equals("true") || s.equals("false"), key + " must be true or false: " + s);
        return Boolean.parseBoolean(s);
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new SuciConfigException(message);
        }
    }
}
