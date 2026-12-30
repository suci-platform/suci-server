// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * {@code suci-admin}: administration from a terminal, through the server's REST API and nothing else (so it obeys the same roles, four
 * eyes and audit as the console). It signs in with an access key: {@code SUCI_KEY}, or {@code key=} in {@code ~/.suci/admin.properties};
 * the server is {@code SUCI_SERVER} or {@code server=} there (default {@code http://localhost:19490}). Every write carries an
 * Idempotency-Key and is retried on a dropped connection, so it takes effect once.
 */
public final class SuciAdmin {

    static final String USAGE = """
            suci-admin: Sūci administration from a terminal

              whoami                                          who the key stands for, with roles and powers
              people [QUERY] [--kind USER|GROUP|AGENT]        find people, groups and agents
              person ID                                       one principal: groups, roles, keys
              add-person ID --kind USER|GROUP|AGENT --name NAME [--library DN]
              deactivate ID | activate ID                     deactivating ends sessions and stops keys
              add-member GROUP MEMBER | remove-member GROUP MEMBER
              issue-key ID [--label TEXT] [--days N]          an agent's Library Card, or your own key (shown once)
              revoke-key ID KEY_ID
              roles [--at DN]                                 holders, roles and pending changes
              grant PRINCIPAL ROLE [--scope DN] [--reason TEXT]   platform roles may need a second approver
              end-role ASSIGNMENT_ID | approve CHANGE_ID
              stacks [DN]                                     what is under a node (the Libraries, without one)
              mkdir PARENT_DN RDN --type WING|STACK|VOLUME [--name NAME]
              mv NODE_DN NEW_PARENT_DN [--rdn RDN] | rename NODE_DN NAME
              protection DN | protect DN --mode OBJECT_LOCK|AUDIT_TRAIL|INHERIT [--days N]
              lake-audit LIBRARY_DN [--no-files]              check the lake against its signed chain
              audit [--days N] [--privileged]                 the audit log, newest first
              graph load FILE.nq [--rebuild]                  bulk-load N-Quads into the PostgreSQL graph (needs the database, below)
                  [--workers N] [--index-workers N] [--default-graph IRI]
                  --rebuild: the store is empty; its indexes are dropped for the load and built again in parallel
              graph plugin-sha256 PLUGIN                      the digest of a graph plugin (a jar or a folder of jars), for graph.plugin-sha256
              tier3 reextract [--under DN]                    queue Tier 3 again for Editions with no run under the model and prompt now in use
                                                              (without --under: every Library you manage); run in the background, newest first
              search model list [--coverage]                  the embedding models, the one in use, and how much of what policy lets go to each has its vector
              search model use ID [--reason TEXT]             propose searching with another model (refused under 99% coverage; a second approver)
              search model drop-vectors ID                    delete a model not in use's old vectors (the model stays; a re-embed makes them again)
              search reindex --model ID [--under DN]          embed with a model beside the one in use (its canary is checked first; readers see no change)
                                                              (without --under: every Library you manage); run in the background

            """ + ScimCommands.USAGE + CertificateCommands.USAGE + """

            Options:  --server URL  --key KEY  --json (raw JSON out)
            Environment:  SUCI_SERVER, SUCI_KEY; or server= and key= in ~/.suci/admin.properties
            graph load goes to the database directly (a load of millions of statements does not fit through the REST API):
              --db-url jdbc:postgresql://host/db  --db-user U  --db-password P   or SUCI_DB_URL, SUCI_DB_USER, SUCI_DB_PASSWORD, or db.url, db.user, db.password in the file above
            """;

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final String server;
    private final String key;
    private final boolean raw;
    final PrintStream out;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private String dbUrl;
    private String dbUser;
    private String dbPassword;

    SuciAdmin(String server, String key, boolean raw, PrintStream out) {
        this.server = server.replaceAll("/+$", "");
        this.key = key;
        this.raw = raw;
        this.out = out;
    }

    public static void main(String[] argv) {
        System.exit(run(argv, System.getenv(), Path.of(System.getProperty("user.home"), ".suci", "admin.properties"), System.out, System.err));
    }

    /** Runs one command; the exit code: 0 done, 1 refused or failed, 2 misused. */
    public static int run(String[] argv, Map<String, String> env, Path settings, PrintStream out, PrintStream err) {
        Args a;
        try {
            a = new Args(argv);
        } catch (Misuse e) {
            err.println("suci-admin: " + e.getMessage());
            return 2;
        }
        Properties file = new Properties();
        if (Files.isReadable(settings)) {
            try (var in = Files.newBufferedReader(settings)) {
                file.load(in);
            } catch (IOException e) {
                err.println("suci-admin: cannot read " + settings + ": " + e.getMessage());
                return 2;
            }
        }
        String server = first(a.option("server"), env.get("SUCI_SERVER"), file.getProperty("server"), "http://localhost:19490");
        String key = first(a.option("key"), env.get("SUCI_KEY"), file.getProperty("key"), null);
        boolean raw = a.flag("json");
        if (a.positional.isEmpty() || a.flag("help") || a.positional.peek().equals("help")) {
            out.print(USAGE);
            return a.positional.isEmpty() && !a.flag("help") ? 2 : 0;
        }
        try {
            SuciAdmin admin = new SuciAdmin(server, key, raw, out);
            admin.dbUrl = first(a.option("db-url"), env.get("SUCI_DB_URL"), file.getProperty("db.url"), null);
            admin.dbUser = first(a.option("db-user"), env.get("SUCI_DB_USER"), file.getProperty("db.user"), "postgres");
            admin.dbPassword = first(a.option("db-password"), env.get("SUCI_DB_PASSWORD"), file.getProperty("db.password"), "");
            return admin.command(a.positional.pop(), a);
        } catch (Misuse e) {
            err.println("suci-admin: " + e.getMessage());
            err.println("(suci-admin help: the commands)");
            return 2;
        } catch (Refused e) {
            err.println("suci-admin: " + e.getMessage());
            return 1;
        } catch (IOException e) {
            err.println("suci-admin: cannot reach " + server + ": " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        }
    }

    int command(String name, Args a) throws IOException, InterruptedException {
        switch (name) {
            case "whoami" -> {
                JsonNode me = call("GET", "/api/v1/me", null);
                show(me, () -> {
                    out.println(me.path("username").asText() + " (" + me.path("kind").asText() + "): " + me.path("displayName").asText());
                    out.println("  roles:  " + join(me.path("roles")));
                    out.println("  powers: " + join(me.path("powers")));
                });
            }
            case "people" -> {
                JsonNode list = call("GET", "/api/v1/admin/people" + query("q", a.optionalPositional(), "kind", a.option("kind")), null);
                show(list, () -> {
                    for (JsonNode p : list) {
                        out.printf("%-28s %-6s %-9s %-24s %s%n", p.path("id").asText(), p.path("kind").asText(), p.path("active").asBoolean() ? "active" : "INACTIVE",
                                p.path("library").isNull() ? "-" : p.path("library").asText(), p.path("name").asText());
                    }
                    if (list.isEmpty()) {
                        out.println("(nobody)");
                    }
                });
            }
            case "person" -> {
                JsonNode p = call("GET", "/api/v1/admin/people/" + seg(a.required("ID")), null);
                show(p, () -> {
                    out.println(p.path("id").asText() + " (" + p.path("kind").asText() + (p.path("active").asBoolean() ? "" : ", INACTIVE") + "): " + p.path("name").asText());
                    if (!p.path("library").isNull()) {
                        out.println("  library:  " + p.path("library").asText());
                    }
                    out.println("  groups:   " + join(p.path("groups")));
                    if (p.has("members")) {
                        out.println("  members:  " + join(p.path("members")));
                    }
                    for (JsonNode r : p.path("roles")) {
                        out.println("  role      " + r.path("role").asText() + " @ " + (r.path("scope").isNull() ? "(installation)" : r.path("scope").asText())
                                + "  [" + r.path("assignmentId").asText() + "]");
                    }
                    for (JsonNode k : p.path("keys")) {
                        out.println("  key       " + k.path("keyId").asText() + "  " + k.path("label").asText() + "  expires " + k.path("expiresAt").asText()
                                + (k.path("usable").asBoolean() ? "" : "  (not usable)"));
                    }
                });
            }
            case "add-person" -> {
                ObjectNode body = JSON.createObjectNode().put("id", a.required("ID")).put("kind", a.requiredOption("kind")).put("name", a.requiredOption("name"));
                body.put("library", a.option("library"));
                done(call("POST", "/api/v1/admin/people", body), "added");
            }
            case "deactivate", "activate" -> done(call("POST", "/api/v1/admin/people/" + seg(a.required("ID")) + "/" + name, JSON.createObjectNode()), name + "d");
            case "add-member" -> {
                String group = a.required("GROUP");
                done(call("POST", "/api/v1/admin/people/" + seg(group) + "/members", JSON.createObjectNode().put("member", a.required("MEMBER"))), "added");
            }
            case "remove-member" -> {
                String group = a.required("GROUP");
                done(call("DELETE", "/api/v1/admin/people/" + seg(group) + "/members/" + seg(a.required("MEMBER")), null), "removed");
            }
            case "issue-key" -> {
                ObjectNode body = JSON.createObjectNode().put("label", a.option("label"));
                if (a.option("days") != null) {
                    body.put("days", a.number("days"));
                }
                JsonNode k = call("POST", "/api/v1/admin/people/" + seg(a.required("ID")) + "/keys", body);
                show(k, () -> {
                    out.println("key " + k.path("keyId").asText() + " for " + k.path("principal").asText() + ", until " + k.path("expiresAt").asText());
                    out.println();
                    out.println("  " + k.path("token").asText());
                    out.println();
                    out.println(k.path("note").asText());
                });
            }
            case "revoke-key" -> {
                String id = a.required("ID");
                done(call("POST", "/api/v1/admin/people/" + seg(id) + "/keys/" + seg(a.required("KEY_ID")) + "/revoke", JSON.createObjectNode()), "revoked");
            }
            case "roles" -> {
                JsonNode r = call("GET", "/api/v1/admin/roles" + query("at", a.option("at")), null);
                show(r, () -> {
                    for (JsonNode h : r.path("holders")) {
                        out.println(h.toString());
                    }
                    if (!r.path("requests").isEmpty()) {
                        out.println("pending changes:");
                        for (JsonNode q : r.path("requests")) {
                            out.println("  " + q.toString());
                        }
                    }
                });
            }
            case "grant" -> {
                ObjectNode body = JSON.createObjectNode().put("principal", a.required("PRINCIPAL")).put("role", a.required("ROLE"));
                body.put("scope", a.option("scope"));
                body.put("reason", a.option("reason"));
                done(call("POST", "/api/v1/admin/roles/assignments", body), null);
            }
            case "end-role" -> done(call("POST", "/api/v1/admin/roles/assignments/" + seg(a.required("ASSIGNMENT_ID")) + "/end", JSON.createObjectNode()), null);
            case "approve" -> done(call("POST", "/api/v1/admin/changes/" + seg(a.required("CHANGE_ID")) + "/approve", JSON.createObjectNode()), null);
            case "stacks" -> {
                JsonNode s = call("GET", "/api/v1/stacks" + query("under", a.optionalPositional()), null);
                show(s, () -> {
                    for (JsonNode c : s.path("children")) {
                        out.printf("%-7s %s%n", c.path("type").asText(), c.path("callNumber").asText());
                    }
                    if (s.path("children").isEmpty()) {
                        out.println("(nothing you can see)");
                    }
                });
            }
            case "mkdir" -> {
                ObjectNode body = JSON.createObjectNode().put("parent", a.required("PARENT_DN")).put("rdn", a.required("RDN")).put("type", a.requiredOption("type"));
                body.put("name", a.option("name"));
                done(call("POST", "/api/v1/stacks", body), "created");
            }
            case "mv" -> {
                ObjectNode body = JSON.createObjectNode().put("node", a.required("NODE_DN")).put("newParent", a.required("NEW_PARENT_DN"));
                body.put("rdn", a.option("rdn"));
                done(call("POST", "/api/v1/stacks/move", body), "moved");
            }
            case "rename" -> {
                ObjectNode body = JSON.createObjectNode().put("node", a.required("NODE_DN")).put("name", a.required("NAME"));
                done(call("PATCH", "/api/v1/stacks", body), "renamed");
            }
            case "protection" -> done(call("GET", "/api/v1/lake/protection" + query("at", a.required("DN")), null), null);
            case "protect" -> {
                ObjectNode body = JSON.createObjectNode().put("at", a.required("DN")).put("mode", a.requiredOption("mode"));
                if (a.option("days") != null) {
                    body.put("retainDays", a.number("days"));
                }
                done(call("PUT", "/api/v1/lake/protection", body), null);
            }
            case "lake-audit" -> {
                JsonNode r = call("GET", "/api/v1/lake/audit" + query("library", a.required("LIBRARY_DN"), "files", a.flag("no-files") ? "false" : "true"), null);
                show(r, () -> {
                    out.println(r.path("verdict").asText() + ": " + r.path("library").asText());
                    r.fields().forEachRemaining(f -> {
                        if (!f.getKey().equals("verdict") && !f.getKey().equals("library") && !f.getKey().equals("problems")) {
                            out.println("  " + f.getKey() + ": " + f.getValue());
                        }
                    });
                    for (JsonNode p : r.path("problems")) {
                        out.println("  ! " + p);
                    }
                });
                if (!"INTACT".equals(r.path("verdict").asText())) {
                    return 1;
                }
            }
            case "audit" -> {
                JsonNode r = call("GET", "/api/v1/admin/audit" + query("days", a.option("days"), "privileged", a.flag("privileged") ? "true" : null), null);
                show(r, () -> {
                    for (JsonNode l : r.path("lines")) {
                        out.printf("%s  %-8s %-22s %-24s %s%n", l.path("at").asText(), l.path("outcome").asText(), l.path("principal").asText(),
                                l.path("action").asText(), l.path("detail").asText());
                    }
                });
            }
            case "scim" -> new ScimCommands(this).run(a);
            case "certificate" -> new CertificateCommands(this).run(a);
            case "graph" -> graph(a);
            case "tier3" -> {
                String sub = a.required("a tier3 command (reextract)");
                if (!sub.equals("reextract")) {
                    throw new Misuse("there is no tier3 command '" + sub + "'; tier3 reextract [--under DN]");
                }
                ObjectNode body = JSON.createObjectNode();
                if (a.option("under") != null) {
                    body.put("under", a.option("under"));
                }
                JsonNode r = call("POST", "/api/v1/llm/reextract", body);
                show(r, () -> out.println("queued " + r.path("queued").asInt() + " Editions for Tier 3 again under " + join(r.path("under"))));
            }
            case "search" -> search(a);
            default -> throw new Misuse("there is no command '" + name + "'");
        }
        if (!a.positional.isEmpty()) {
            throw new Misuse("too many arguments: " + String.join(" ", a.positional));
        }
        return 0;
    }

    /** {@code search model list|use|drop-vectors} and {@code search reindex} (S15 §3). */
    private void search(Args a) throws IOException, InterruptedException {
        String sub = a.required("a search command (model, reindex)");
        switch (sub) {
            case "reindex" -> {
                String model = a.requiredOption("model");
                ObjectNode body = JSON.createObjectNode();
                if (a.option("under") != null) {
                    body.put("under", a.option("under"));
                }
                JsonNode r = call("POST", "/api/v1/search/models/" + seg(model) + "/reindex", body);
                show(r, () -> out.println((r.has("queued") ? "queued " + r.path("queued").asInt() + " Editions" : "queued the Editions") + " to be embedded with "
                        + r.path("model").asText() + " under " + join(r.path("under"))));
            }
            case "model" -> {
                String what = a.required("a search model command (list, use, drop-vectors)");
                switch (what) {
                    case "list" -> {
                        JsonNode r = call("GET", "/api/v1/search/models" + query("coverage", a.flag("coverage") ? "true" : null), null);
                        show(r, () -> {
                            for (JsonNode m : r.path("models")) {
                                String where = m.path("residency").isNull() ? "not reachable here"
                                        : m.path("residency").asText() + (m.path("host").isNull() ? "" : " at " + m.path("host").asText());
                                String covered = m.has("coveragePercent") ? String.format(java.util.Locale.ROOT, "  %s%% of %d passages, ~%d tokens to go",
                                        m.path("coveragePercent").asText(), m.path("passagesAllowed").asLong(), m.path("tokensEstimated").asLong()) : "";
                                out.printf("%s %-40s %-6s %5d  %s%s%n", m.path("inUse").asBoolean() ? "*" : " ", m.path("modelId").asText(), m.path("kind").asText(),
                                        m.path("dimensions").asInt(), where, covered);
                            }
                        });
                    }
                    case "use" -> {
                        String id = a.required("ID");
                        ObjectNode body = JSON.createObjectNode();
                        if (a.option("reason") != null) {
                            body.put("reason", a.option("reason"));
                        }
                        done(call("POST", "/api/v1/search/models/" + seg(id) + "/use", body), null);
                    }
                    case "drop-vectors" -> {
                        String id = a.required("ID");
                        long dropped = 0;
                        JsonNode r;
                        do {                                                       // each request deletes for up to 20 seconds
                            r = call("POST", "/api/v1/search/models/" + seg(id) + "/drop-vectors", JSON.createObjectNode());
                            dropped += r.path("dropped").asLong();
                        } while (r.path("more").asBoolean());
                        long total = dropped;
                        JsonNode last = r;
                        show(last, () -> out.println("dropped " + total + " vectors of " + id));
                    }
                    default -> throw new Misuse("there is no search model command '" + what + "'; search model list|use|drop-vectors");
                }
            }
            default -> throw new Misuse("there is no search command '" + sub + "'; search model ... or search reindex --model ID");
        }
    }

    /** One API call. Writes carry an Idempotency-Key and are sent again (same key) when the connection drops. */
    JsonNode call(String method, String path, JsonNode body) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(server + path)).timeout(Duration.ofSeconds(60)).header("Accept", "application/json");
        if (key != null && !key.isBlank()) {
            b.header("Authorization", "Bearer " + key.strip());
        }
        boolean write = !method.equals("GET");
        if (write) {
            b.header("Idempotency-Key", "suci-admin-" + UUID.randomUUID());
        }
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.toString()));
        if (body != null) {
            b.header("Content-Type", "application/json");
        }
        HttpRequest req = b.build();
        HttpResponse<String> res = null;
        for (int attempt = 1; res == null; attempt++) {
            try {
                res = http.send(req, HttpResponse.BodyHandlers.ofString());
                if (write && res.statusCode() == 409 && res.headers().firstValue("Retry-After").isPresent() && attempt < 5) {
                    Thread.sleep(1000L * attempt);                                     // our own first try is still running
                    res = null;
                }
            } catch (ConnectException e) {
                throw e;                                                               // nothing reached the server: say so
            } catch (IOException e) {
                if (!write || attempt >= 3) {
                    throw e;
                }
                Thread.sleep(500L * attempt);                                          // the answer was lost: ask again, same key
            }
        }
        JsonNode json = res.body().isBlank() ? JSON.createObjectNode() : parse(res.body());
        if (res.statusCode() >= 400) {
            String detail = json.path("detail").asText(json.path("message").asText(res.body()));
            throw new Refused(switch (res.statusCode()) {
                case 401 -> "not signed in: " + detail + " (give a key: --key, SUCI_KEY or ~/.suci/admin.properties)";
                case 403 -> "refused: " + detail;
                default -> res.statusCode() + ": " + detail;
            });
        }
        return json;
    }

    void done(JsonNode r, String verb) {
        show(r, () -> {
            if (r.has("state") && r.has("changeId") && "PROPOSED".equals(r.path("state").asText())) {
                out.println("proposed: change " + r.path("changeId").asText() + " waits for a second approver (suci-admin approve " + r.path("changeId").asText() + ")");
                return;
            }
            if (verb != null) {
                out.println(verb + ".");
            }
            out.println(pretty(r));
        });
    }

    void show(JsonNode r, Runnable text) {
        if (raw) {
            out.println(pretty(r));
        } else {
            text.run();
        }
    }

    private static String pretty(JsonNode n) {
        try {
            return JSON.writeValueAsString(n);
        } catch (IOException e) {
            return n.toString();
        }
    }

    private static JsonNode parse(String s) {
        try {
            return JSON.readTree(s);
        } catch (IOException e) {
            return JSON.createObjectNode().put("detail", s);
        }
    }

    private static String join(JsonNode arr) {
        if (arr == null || arr.isMissingNode() || arr.isEmpty()) {
            return "-";
        }
        StringBuilder b = new StringBuilder();
        arr.forEach(n -> b.append(b.isEmpty() ? "" : ", ").append(n.asText()));
        return b.toString();
    }

    static String seg(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static String query(String... pairs) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < pairs.length; i += 2) {
            if (pairs[i + 1] != null) {
                b.append(b.isEmpty() ? "?" : "&").append(pairs[i]).append('=').append(URLEncoder.encode(pairs[i + 1], StandardCharsets.UTF_8));
            }
        }
        return b.toString();
    }

    private static String first(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    /** {@code graph load}: straight to the database, because the REST API is no way to move a hundred million statements. */
    private void graph(Args a) {
        String sub = a.required("a graph command (load, plugin-sha256)");
        if (sub.equals("plugin-sha256")) {
            // no server and no database: the digest an operator writes into graph.plugin-sha256
            out.println(com.ash.suci.graph.spi.GraphProviders.pluginSha256(Path.of(a.required("PLUGIN (a jar or a folder of jars)"))));
            return;
        }
        if (!sub.equals("load")) {
            throw new Misuse("there is no graph command '" + sub + "'; graph load FILE.nq [--rebuild], or graph plugin-sha256 PLUGIN");
        }
        Path file = Path.of(a.required("FILE.nq"));
        if (dbUrl == null) {
            throw new Misuse("graph load needs the database: --db-url, or SUCI_DB_URL, or db.url in the settings file");
        }
        org.postgresql.ds.PGSimpleDataSource ds = new org.postgresql.ds.PGSimpleDataSource();
        ds.setUrl(dbUrl);
        ds.setUser(dbUser);
        ds.setPassword(dbPassword);
        ds.setCurrentSchema("suci");
        com.ash.suci.graph.pg.bulk.LoadOptions o = com.ash.suci.graph.pg.bulk.LoadOptions.defaults().rebuild(a.flag("rebuild"));
        if (a.option("workers") != null) {
            o = o.workers(a.number("workers"));
        }
        if (a.option("index-workers") != null) {
            o = o.indexWorkers(a.number("index-workers"));
        }
        if (a.option("default-graph") != null) {
            o = o.defaultGraph(a.option("default-graph"));
        }
        try {
            com.ash.suci.graph.pg.bulk.LoadReport r = new com.ash.suci.graph.pg.bulk.BulkLoader(ds, o).load(file);
            if (raw) {
                ObjectNode n = JSON.createObjectNode();
                n.put("rebuild", r.rebuild()).put("quadsRead", r.quadsRead()).put("quadsAdded", r.quadsAdded()).put("termsAdded", r.termsAdded())
                        .put("graphs", r.graphs()).put("collisionsRemapped", r.collisionsRemapped()).put("seconds", r.total().toMillis() / 1000.0)
                        .put("quadsPerSecond", Math.round(r.quadsPerSecond()));
                out.println(JSON.valueToTree(n).toPrettyString());
            } else {
                out.println(r);
            }
        } catch (IllegalStateException | IllegalArgumentException | IOException e) {
            throw new Refused(e.getMessage());
        } catch (java.sql.SQLException e) {
            throw new Refused("the database refused: " + e.getMessage());
        }
    }

    static final class Misuse extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Misuse(String m) {
            super(m);
        }
    }

    static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Refused(String m) {
            super(m);
        }
    }

    /** Positionals and {@code --name value} / {@code --flag} options. */
    static final class Args {
        final Deque<String> positional = new ArrayDeque<>();
        final Map<String, String> options = new LinkedHashMap<>();
        private static final List<String> FLAGS = List.of("json", "help", "privileged", "no-files", "rebuild", "coverage");

        Args(String[] argv) {
            for (int i = 0; i < argv.length; i++) {
                String s = argv[i];
                if (s.startsWith("--") && s.length() > 2) {
                    String n = s.substring(2);
                    int eq = n.indexOf('=');
                    if (eq > 0) {
                        options.put(n.substring(0, eq), n.substring(eq + 1));
                    } else if (FLAGS.contains(n)) {
                        options.put(n, "true");
                    } else if (i + 1 < argv.length) {
                        options.put(n, argv[++i]);
                    } else {
                        throw new Misuse("--" + n + " needs a value");
                    }
                } else {
                    positional.add(s);
                }
            }
        }

        String option(String n) {
            return options.get(n);
        }

        boolean flag(String n) {
            return "true".equals(options.get(n));
        }

        String requiredOption(String n) {
            String v = options.get(n);
            if (v == null) {
                throw new Misuse("--" + n + " is needed");
            }
            return v;
        }

        int number(String n) {
            try {
                return Integer.parseInt(options.get(n));
            } catch (NumberFormatException e) {
                throw new Misuse("--" + n + " is a whole number");
            }
        }

        String required(String what) {
            if (positional.isEmpty()) {
                throw new Misuse(what + " is needed");
            }
            return positional.pop();
        }

        String optionalPositional() {
            return positional.isEmpty() ? null : positional.pop();
        }
    }
}
