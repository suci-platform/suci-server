// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.config;

import com.ash.suci.tools.settings.Placeholders;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * {@code suci.yaml}: one node's configuration (F-OPS-01). Its path is given explicitly ({@code -Dsuci.config=/abs/suci.yaml}); it is never
 * searched for. Values may use placeholders (quote one that has a default, {@code "${key:default}"}: YAML reads the colon) ({@code ${SUCI_DB_PASSWORD}}, {@code ${key:default}}), resolved by Sūci Tools' one resolver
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
 *   options:                        # the provider's own settings (checked by the provider)
 *     endpoint: https://...:8182
 * </pre>
 */
public record SuciConfig(Node node, Database database, Lake lake, Cluster cluster, Graph graph, Auth auth) {

    /** The system property that names the file. */
    public static final String PROPERTY = "suci.config";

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
    public record Graph(String provider, String pluginsDir, Map<String, String> options) {
        public static final String DEFAULT_PROVIDER = "postgres";

        public Graph {
            require(provider != null && provider.matches("[a-z][a-z0-9-]*"), "graph.provider must be a lower-case name: " + provider);
            require(pluginsDir == null || java.nio.file.Path.of(pluginsDir).isAbsolute(), "graph.plugins-dir must be an absolute path: " + pluginsDir);
            options = Map.copyOf(options);
        }

        /** Never shows option values: they may hold credentials. */
        @Override
        public String toString() {
            return "Graph[provider=" + provider + ", pluginsDir=" + pluginsDir + ", options=" + new TreeSet<>(options.keySet()) + "]";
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

    /** Reads the file named by {@code -Dsuci.config}. */
    public static SuciConfig load() {
        String path = System.getProperty(PROPERTY);
        require(path != null && !path.isBlank(), "set -D" + PROPERTY + "=/absolute/path/suci.yaml");
        Path p = Path.of(path);
        require(p.isAbsolute(), PROPERTY + " must be an absolute path: " + path);
        return load(p, null);
    }

    /** Reads a file; {@code view} resolves placeholders (null: system properties, then the environment). */
    public static SuciConfig load(Path file, Function<String, String> view) {
        try {
            return parse(Files.readString(file), view);
        } catch (IOException e) {
            throw new SuciConfigException("cannot read " + file + ": " + e.getMessage());
        }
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
        allow(root, "", Set.of("node", "database", "lake", "cluster", "graph", "auth"));
        Map<String, Object> n = section(root, "node", Set.of("id", "address"));
        Map<String, Object> d = section(root, "database", Set.of("url", "user", "password", "pool-size"));
        Map<String, Object> l = section(root, "lake", Set.of("root", "format"));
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
        Map<String, Object> g = section(root, "graph", Set.of("provider", "plugins-dir", "options"));
        Map<String, String> options = new LinkedHashMap<>();
        if (g.get("options") != null) {
            map(g.get("options"), "graph.options").forEach((k, v) -> options.put(k, str(Map.of("x", v), "graph.options." + k, null, view, "x")));
        }
        String dir = g.get("plugins-dir") == null ? null : str(g, "graph.plugins-dir", null, view);
        return new Graph(str(g, "graph.provider", Graph.DEFAULT_PROVIDER, view), dir, options);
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
