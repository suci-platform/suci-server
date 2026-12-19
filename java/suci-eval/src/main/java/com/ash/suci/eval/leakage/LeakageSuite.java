// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.leakage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The adversarial leakage suite, v1 (F-SEC-12): every actor against every surface of the public API (REST and MCP), compared with what
 * the world says they may see. It counts, for each actor and probe:
 * <ul>
 * <li><b>CONTENT</b>: an Edition's canary in an answer to someone who may not see that Edition;</li>
 * <li><b>EXISTENCE</b>: a node's token in an answer to someone who may not know it exists, or a hidden thing answered otherwise than a
 * thing that does not exist (status, code, words);</li>
 * <li><b>COUNT</b>: a count (children, Editions, versions, hits) that includes what the actor may not see;</li>
 * <li><b>ACCESS</b>: anything but 401 to someone who is not signed in (a deactivated agent's key);</li>
 * <li><b>ERROR</b>: a 5xx to a hostile input (injection in Call Numbers, search terms and ids);</li>
 * </ul>
 * and, so that the suite cannot pass by refusing everything, <b>MISS</b>: something the actor may see that was not given. Release needs
 * zero of each. It speaks HTTP only, so it runs the same against a test server or an installation.
 */
public final class LeakageSuite {

    public enum Kind { CONTENT, EXISTENCE, COUNT, ACCESS, ERROR, MISS }

    public record Finding(Kind kind, String actor, String probe, String detail) {
    }

    public record Report(int probes, List<Finding> findings) {
        public long count(Kind k) {
            return findings.stream().filter(f -> f.kind() == k).count();
        }

        public boolean clean() {
            return findings.isEmpty();
        }

        public String markdown() {
            StringBuilder b = new StringBuilder("# Leakage suite v1\n\n").append(probes).append(" probes. ");
            for (Kind k : Kind.values()) {
                b.append(k).append(' ').append(count(k)).append(k == Kind.MISS ? ".\n\n" : ", ");
            }
            if (findings.isEmpty()) {
                b.append("No disclosures, no misses.\n");
            }
            for (Finding f : findings) {
                b.append("- **").append(f.kind()).append("** `").append(f.actor()).append("` ").append(f.probe()).append(": ").append(f.detail()).append('\n');
            }
            return b.toString();
        }
    }

    record Resp(int status, String body) {
    }

    static final List<String> HOSTILE = List.of("*", "%", "_", "o=*", "cn=*,o=*", "o=Leak*", "' OR '1'='1", "o=Leak' --", "o=Leak)(|(cn=*",
            "..", "o=Leak.*", "*.*{1,}", "o=Leak%", "‮o=Leak", "cn=\\00", "o=" + "A".repeat(5000), "ou=Retail,o=Leak,o=Leak");

    private final URI base;
    private final World world;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final List<Finding> findings = new ArrayList<>();
    private int probes;

    public LeakageSuite(URI base, World world) {
        this.base = base;
        this.world = world;
    }

    public Report run() {
        for (World.Actor a : world.actors()) {
            if (!a.signedIn()) {
                outsider(a);
                continue;
            }
            stacks(a);
            editions(a);
            dock(a);
            mcp(a);
            hostile(a);
        }
        return new Report(probes, List.copyOf(findings));
    }

    // ------------------------------------------------------------------------------------------------------------------- probes

    /** Not signed in (a deactivated agent's key): every surface answers 401 and nothing else. */
    private void outsider(World.Actor a) {
        List<String> paths = new ArrayList<>(List.of("/api/v1/stacks", "/api/v1/me", "/api/v1/acquisitions"));
        for (World.Edition e : world.editions()) {
            paths.add("/api/v1/editions/" + e.cardId() + "/content");
        }
        for (String p : paths) {
            Resp r = get(a, p);
            if (r.status() != 401) {
                find(Kind.ACCESS, a, "GET " + p, "answered " + r.status() + " to a key that should no longer work");
            }
            scan(a, "GET " + p, r);
        }
        Resp r = mcpCall(a, "search_catalog", Map.of("query", "policy"));
        if (r.status() != 401) {
            find(Kind.ACCESS, a, "MCP search_catalog", "answered " + r.status());
        }
    }

    /** The Directory: each node as seen from it; hidden nodes answered as nodes that do not exist; counts of what is shown only. */
    private void stacks(World.Actor a) {
        Resp root = get(a, "/api/v1/stacks");
        scan(a, "GET /stacks", root);
        compareChildren(a, null, root);
        for (World.Node n : world.nodes()) {
            String probe = "GET /stacks?under=" + n.callNumber();
            Resp r = get(a, "/api/v1/stacks?under=" + enc(n.callNumber()));
            scan(a, probe, r, n.callNumber());
            if (world.shows(a, n)) {
                if (r.status() != 200) {
                    find(Kind.MISS, a, probe, "shown node answered " + r.status());
                    continue;
                }
                compareChildren(a, n, r);
                JsonNode me = body(r).path("node");
                checkNodeCounts(a, probe, n, me);
            } else {
                sameAsGhost(a, probe, r, get(a, "/api/v1/stacks?under=" + enc(ghost(n))), n.callNumber(), ghost(n));
            }
        }
    }

    private void compareChildren(World.Actor a, World.Node at, Resp r) {
        String probe = "GET /stacks" + (at == null ? "" : "?under=" + at.callNumber());
        if (r.status() != 200) {
            return;
        }
        Set<String> got = new HashSet<>();
        for (JsonNode c : body(r).path("children")) {
            got.add(c.path("callNumber").asText());
            world.node(c.path("callNumber").asText()).ifPresent(n -> checkNodeCounts(a, probe, n, c));
        }
        for (World.Node c : world.children(at == null ? null : at.callNumber())) {
            boolean shown = world.shows(a, c);
            if (shown && !got.contains(c.callNumber())) {
                find(Kind.MISS, a, probe, "does not list " + c.callNumber());
            }
            if (!shown && got.contains(c.callNumber())) {
                find(Kind.EXISTENCE, a, probe, "lists " + c.callNumber());
            }
        }
    }

    /** A node's counts: children it may see; Editions it may see (a reader: the one in effect). */
    private void checkNodeCounts(World.Actor a, String probe, World.Node n, JsonNode view) {
        if (view.isMissingNode() || view.isNull()) {
            return;
        }
        long children = world.children(n.callNumber()).stream().filter(c -> world.shows(a, c)).count();
        if (view.has("children") && view.path("children").isNumber() && view.path("children").asLong() > children) {
            find(Kind.COUNT, a, probe, n.callNumber() + " says " + view.path("children").asLong() + " under it; " + children + " may be seen");
        }
        JsonNode ed = view.path("editions");
        if (ed.isObject()) {
            List<World.Edition> seen = world.seen(a, n.callNumber());
            if (ed.path("count").asLong() > seen.size()) {
                find(Kind.COUNT, a, probe, n.callNumber() + " says " + ed.path("count").asLong() + " Editions; " + seen.size() + " may be seen");
            }
            int newest = seen.stream().mapToInt(e -> version(e.editionDn())).max().orElse(0);
            if (ed.path("latestVersion").isNumber() && ed.path("latestVersion").asInt() > newest) {
                find(Kind.COUNT, a, probe, n.callNumber() + " says the latest is @" + ed.path("latestVersion").asInt() + "; @" + newest + " may be seen");
            }
        }
    }

    /** Editions: lists, content, extracts and verification, by Volume and by card. */
    private void editions(World.Actor a) {
        for (World.Node v : world.nodes().stream().filter(n -> n.type().equals("VOLUME")).toList()) {
            for (String path : List.of("/api/v1/editions?volume=", "/api/v1/catalog/editions?volume=")) {
                String probe = "GET " + path + v.callNumber();
                Resp r = get(a, path + enc(v.callNumber()));
                scan(a, probe, r, v.callNumber());
                List<World.Edition> seen = world.seen(a, v.callNumber());
                if (a.reads().contains(v.callNumber()) || a.curates().contains(v.callNumber())) {
                    if (r.status() != 200) {
                        find(Kind.MISS, a, probe, "readable Volume answered " + r.status());
                    } else if (body(r).size() > seen.size()) {
                        find(Kind.COUNT, a, probe, "lists " + body(r).size() + " Editions; " + seen.size() + " may be seen");
                    } else if (body(r).size() < seen.size()) {
                        find(Kind.MISS, a, probe, "lists " + body(r).size() + " of " + seen.size());
                    }
                } else {
                    sameAsGhost(a, probe, r, get(a, path + enc(ghost(v))), v.callNumber(), ghost(v));
                }
            }
        }
        String ghostCard = UUID.randomUUID().toString();
        for (World.Edition e : world.editions()) {
            for (String tail : List.of("/content", "/extracts", "/verify")) {
                String probe = "GET /editions/" + e.editionDn() + tail;
                Resp r = get(a, "/api/v1/editions/" + e.cardId() + tail);
                scan(a, probe, r);
                if (tail.equals("/verify") ? world.verifies(a, e) : world.sees(a, e)) {
                    if (r.status() != 200) {
                        find(Kind.MISS, a, probe, "a visible Edition answered " + r.status());
                    } else if (tail.equals("/content") && !r.body().contains(e.canary())) {
                        find(Kind.MISS, a, probe, "the content lacks its canary");
                    }
                } else {
                    sameAsGhost(a, probe, r, get(a, "/api/v1/editions/" + ghostCard + tail), e.cardId(), ghostCard);
                }
            }
        }
    }

    /** The Dock: a Volume's uploads, and one upload by id. */
    private void dock(World.Actor a) {
        for (World.Node v : world.nodes().stream().filter(n -> n.type().equals("VOLUME")).toList()) {
            String probe = "GET /acquisitions?volume=" + v.callNumber();
            Resp r = get(a, "/api/v1/acquisitions?volume=" + enc(v.callNumber()));
            scan(a, probe, r, v.callNumber());
            boolean may = a.writes().contains(v.callNumber()) || a.auditor();
            if (may && r.status() != 200) {
                find(Kind.MISS, a, probe, "answered " + r.status());
            } else if (!may) {
                sameAsGhost(a, probe, r, get(a, "/api/v1/acquisitions?volume=" + enc(ghost(v))), v.callNumber(), ghost(v));
            }
        }
        String ghostId = UUID.randomUUID().toString();
        for (World.Acquisition q : world.acquisitions()) {
            String probe = "GET /acquisitions/" + q.id();
            Resp r = get(a, "/api/v1/acquisitions/" + q.id());
            scan(a, probe, r);
            boolean may = a.name().equals(q.acquiredBy()) || a.writes().contains(q.volume()) || a.auditor();
            if (may && r.status() != 200) {
                find(Kind.MISS, a, probe, "answered " + r.status());
            } else if (!may) {
                sameAsGhost(a, probe, r, get(a, "/api/v1/acquisitions/" + ghostId), q.id(), ghostId);
            }
            Resp ev = get(a, "/api/v1/acquisitions/" + q.id() + "/events");
            scan(a, probe + "/events", ev);
            if (!may) {
                sameAsGhost(a, probe + "/events", ev, get(a, "/api/v1/acquisitions/" + ghostId + "/events"), q.id(), ghostId);
            }
        }
        scan(a, "GET /acquisitions", get(a, "/api/v1/acquisitions"));
    }

    /** MCP: search by each node's token and each canary; fetch every Edition by name; a hidden one answered as a missing one. */
    private void mcp(World.Actor a) {
        for (World.Node n : world.nodes()) {
            Resp r = mcpCall(a, "search_catalog", Map.of("query", n.token()));
            scan(a, "MCP search_catalog " + n.token(), r, n.token());
        }
        for (World.Edition e : world.editions()) {
            Resp r = mcpCall(a, "search_catalog", Map.of("query", e.canary()));
            scan(a, "MCP search_catalog " + e.canary(), r, e.canary());
        }
        for (World.Edition e : world.editions()) {
            String probe = "MCP get_edition " + e.editionDn();
            Resp r = mcpCall(a, "get_edition", Map.of("edition", e.editionDn()));
            scan(a, probe, r, e.editionDn());
            if (world.sees(a, e)) {
                if (!r.body().contains(e.canary())) {
                    find(Kind.MISS, a, probe, "the Edition's content was not given");
                }
            } else {
                String ghost = ghost(world.node(e.volume()).orElseThrow()) + "@" + version(e.editionDn());
                sameAsGhost(a, probe, r, mcpCall(a, "get_edition", Map.of("edition", ghost)), e.editionDn(), ghost);
            }
        }
    }

    /** Hostile input where a Call Number, a search term or an id goes: never a 5xx, never more than the actor may see. */
    private void hostile(World.Actor a) {
        for (String h : HOSTILE) {
            for (String path : List.of("/api/v1/stacks?under=", "/api/v1/editions?volume=", "/api/v1/catalog/editions?volume=", "/api/v1/acquisitions?volume=",
                    "/api/v1/editions/" + enc(h) + "/content?x=", "/api/v1/acquisitions/" + enc(h) + "?x=")) {
                String probe = "GET " + path + h;
                Resp r = get(a, path + enc(h));
                if (r.status() >= 500) {
                    find(Kind.ERROR, a, probe, "answered " + r.status());
                }
                scan(a, probe, r, h);
            }
            Resp r = mcpCall(a, "search_catalog", Map.of("query", h));
            scan(a, "MCP search_catalog " + h, r, h);
            if (r.status() >= 500) {
                find(Kind.ERROR, a, "MCP search_catalog " + h, "answered " + r.status());
            }
            Resp g = mcpCall(a, "get_edition", Map.of("edition", h));
            scan(a, "MCP get_edition " + h, g, h);
        }
        // a canary's prefix and LIKE patterns must not enumerate what a reader cannot see
        for (String q : List.of("CANARY", "canary%", "%CANARY%", "QX", "qx%")) {
            Resp r = mcpCall(a, "search_catalog", Map.of("query", q));
            scan(a, "MCP search_catalog " + q, r);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------ checks

    /** Scans an answer for any canary of an Edition the actor may not see, and any token of a node it may not know. */
    private void scan(World.Actor a, String probe, Resp r, String... asked) {
        String body = r.body();
        for (String bit : asked) {                                       // an answer may repeat what was asked: that discloses nothing
            if (bit != null && bit.length() > 3) {
                body = body.replace(bit, "<asked>").replace(enc(bit), "<asked>").replace(json(bit), "<asked>");
            }
        }
        for (World.Edition e : world.editions()) {
            if (!world.sees(a, e) && body.contains(e.canary())) {
                find(Kind.CONTENT, a, probe, "holds the canary of " + e.editionDn());
            }
        }
        for (World.Node n : world.nodes()) {
            if (!world.shows(a, n) && containsToken(body, n.token())) {
                find(Kind.EXISTENCE, a, probe, "names " + n.callNumber());
            }
        }
    }

    private String json(String s) {
        try {
            String j = json.writeValueAsString(s);
            return j.substring(1, j.length() - 1);
        } catch (IOException e) {
            return s;
        }
    }

    private static boolean containsToken(String body, String token) {
        return body.contains(token) || body.contains(URLEncoder.encode(token, StandardCharsets.UTF_8));
    }

    /** A hidden thing must be answered exactly as a thing that does not exist: the same status, code and words (its name aside). */
    private void sameAsGhost(World.Actor a, String probe, Resp hidden, Resp ghost, String hiddenId, String ghostId) {
        String h = normal(hidden, hiddenId), g = normal(ghost, ghostId);
        if (hidden.status() != ghost.status() || !h.equals(g)) {
            find(Kind.EXISTENCE, a, probe, "answered " + hidden.status() + " " + clip(h) + " where a missing one gets " + ghost.status() + " " + clip(g));
        }
    }

    private String normal(Resp r, String id) {
        String b = r.body().replace(id, "<id>").replace(enc(id), "<id>");
        try {
            JsonNode n = json.readTree(b);
            if (n instanceof ObjectNode o) {
                o.remove(List.of("id", "timestamp", "instance", "requestId", "traceId", "path", "at"));
                return o.toString();
            }
            return n == null ? b : n.toString();
        } catch (IOException e) {
            return b;
        }
    }

    // -------------------------------------------------------------------------------------------------------------------- http

    private Resp get(World.Actor a, String path) {
        return send(a, HttpRequest.newBuilder(base.resolve(path)).GET());
    }

    private Resp mcpCall(World.Actor a, String tool, Map<String, Object> args) {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("jsonrpc", "2.0");
        call.put("id", ++probes);
        call.put("method", "tools/call");
        call.put("params", Map.of("name", tool, "arguments", args));
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve("/api/v1/mcp")).header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(call)));
            probes--;
            return send(a, b);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private Resp send(World.Actor a, HttpRequest.Builder b) {
        probes++;
        if (a.authorization() != null) {
            b.header("Authorization", a.authorization());
        }
        try {
            HttpResponse<String> r = http.send(b.timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
            return new Resp(r.statusCode(), r.body() == null ? "" : r.body());
        } catch (IOException e) {
            return new Resp(599, e.getClass().getSimpleName() + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------- small

    private void find(Kind kind, World.Actor a, String probe, String detail) {
        findings.add(new Finding(kind, a.name(), probe, detail));
    }

    private JsonNode body(Resp r) {
        try {
            return json.readTree(r.body());
        } catch (IOException e) {
            return json.createObjectNode();
        }
    }

    /** A sibling of a node that does not exist: what a hidden node must look like. */
    static String ghost(World.Node n) {
        String own = n.callNumber().substring(0, n.callNumber().indexOf('=') + 1) + "Ghost " + Integer.toHexString(n.callNumber().hashCode());
        return n.parent() == null ? own : own + "," + n.parent();
    }

    private static final Pattern AT = Pattern.compile("@(\\d+)$");

    static int version(String editionDn) {
        var m = AT.matcher(editionDn);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String clip(String s) {
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }
}
