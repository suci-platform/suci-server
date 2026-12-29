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
 * The adversarial leakage suite, v3 to v6 (F-SEC-12; Sprint 12, v6: the change feed and the card and exam doors, {@link #runV6}; Sprint 8 added the Hold Shelf, SCIM keys, leavers and the graph; Sprint 9 the graph's own
 * surface: SPARQL over REST and MCP, the explorer, constant graphs and {@code under}): every actor against
 * every surface of the public API (REST and MCP), and against the graph store read with the actor's scope, compared with what the world
 * says they may see. It counts, for each actor and probe:
 * <ul>
 * <li><b>CONTENT</b>: an Edition's canary in an answer to someone who may not see that Edition;</li>
 * <li><b>EXISTENCE</b>: a node's token in an answer to someone who may not know it exists, or a hidden thing answered otherwise than a
 * thing that does not exist (status, code, words);</li>
 * <li><b>COUNT</b>: a count (children, Editions, versions, hits) that includes what the actor may not see;</li>
 * <li><b>ACCESS</b>: anything but 401 to someone who is not signed in (a deactivated agent's key, a leaver's token, key or session);
 * anything but 403 to a SCIM provisioner's key outside SCIM, or to anyone else inside it;</li>
 * <li><b>GRAPH</b>: a graph read with the actor's scope that is not the graph of an Edition in effect that they may see (a held Edition's
 * included), or one that is missing;</li>
 * <li><b>ERROR</b>: a 5xx to a hostile input (injection in Call Numbers, search terms and ids);</li>
 * </ul>
 * and, so that the suite cannot pass by refusing everything, <b>MISS</b>: something the actor may see that was not given. Release needs
 * zero of each. It speaks HTTP only, so it runs the same against a test server or an installation.
 */
public final class LeakageSuite {

    public enum Kind { CONTENT, EXISTENCE, COUNT, ACCESS, ERROR, GRAPH, MISS }

    /**
     * The graph store, read directly with an actor's scope as the server builds it from their Library Card (the graph's HTTP API comes
     * later). The suite speaks HTTP; this is the one probe that does not, so whoever runs the suite next to the database supplies it.
     */
    public interface GraphProbe {
        /** Every graph the actor's scope reads now, each with its statements as text; empty when the actor has no scope at all. */
        Map<String, String> graphs(World.Actor a);

        /** The IRI of an Edition's graph. */
        String graphOf(World.Edition e);

        /** The Domain KG slices taken from an Edition ({@code urn:kg:<slug>/<cardId>}): read exactly when its graph is. */
        default Set<String> slicesOf(World.Edition e) {
            return Set.of();
        }
    }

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
            StringBuilder b = new StringBuilder("# Leakage suite v3\n\n").append(probes).append(" probes. ");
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
    private final GraphProbe graph;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final List<Finding> findings = new ArrayList<>();
    private int probes;
    /**
     * The time every graph query of a run is asked as of, so two answers can be compared byte for byte: when the suite is made, after the
     * world it probes was written (an earlier time would not yet know the last Editions published).
     */
    private final String asOf = java.time.Instant.now().toString();
    // graph queries asked as known now (validAt stays fixed): set before a run, read by it
    private boolean knownNow;

    public LeakageSuite(URI base, World world) {
        this(base, world, null);
    }

    /** @param graph the graph store read directly (null: no graph probes) */
    public LeakageSuite(URI base, World world, GraphProbe graph) {
        this.base = base;
        this.world = world;
        this.graph = graph;
    }

    /**
     * Graph queries are asked as known now, {@code validAt} still fixed (Sprint 12): for a graph store without history, which refuses an
     * earlier {@code knownAt} over Domain KG graphs in one sentence, alike for every reader. Returns this suite.
     */
    public LeakageSuite knownNow() {
        this.knownNow = true;
        return this;
    }

    public Report run() {
        for (World.Actor a : world.actors()) {
            if (!a.signedIn()) {
                outsider(a);
                continue;
            }
            if (a.provisioner()) {
                provisioner(a);
                continue;
            }
            stacks(a);
            editions(a);
            dock(a);
            mcp(a);
            holdShelf(a);
            notScim(a);
            graph(a);
            graphSurface(a);
            hostile(a);
        }
        return new Report(probes, List.copyOf(findings));
    }

    /** The graph's probes only (Sprint 9): the store read with each actor's scope, and the graph's REST, MCP and explorer surface. */
    public Report runGraph() {
        for (World.Actor a : world.actors()) {
            if (!a.signedIn()) {
                outsiderGraph(a);
            } else if (a.provisioner()) {
                provisionerGraph(a);
            } else {
                graph(a);
                graphSurface(a);
            }
        }
        return new Report(probes, List.copyOf(findings));
    }

    // ------------------------------------------------------------------------------------------------------------- v6 (Sprint 12)

    /** What an event of the feed may carry (S12 §1 "Thin events"); a page holds {@code events} and {@code cursor} and nothing else. */
    static final Set<String> EVENT_FIELDS = Set.of("eventId", "kind", "at", "callNumber", "editionNo", "from", "to", "subject");
    static final Set<String> CURATOR_KINDS = Set.of("edition.published", "superseded", "quarantined", "released", "held", "unheld", "shredded",
            "window.opened", "window.closed");

    /**
     * Starts a feed for every signed-in actor that is not a provisioner, before the changes a test then makes: {@link #runV6(Map)} drains each
     * from here. Returns the actors' first cursors by name.
     */
    public Map<String, String> startFeeds() {
        Map<String, String> out = new LinkedHashMap<>();
        for (World.Actor a : world.actors()) {
            if (a.signedIn() && !a.provisioner()) {
                Resp r = get(a, "/api/v1/feed");
                if (r.status() == 200) {
                    out.put(a.name(), body(r).path("cursor").asText());
                } else {
                    find(Kind.MISS, a, "GET /feed", "a feed could not be started: " + r.status());
                }
            }
        }
        return out;
    }

    /**
     * Leakage v6 over HTTP (Sprint 12): the change feed (pull, snapshot, {@code under}, cursors, MCP {@code events}) and the model card and Library
     * Exam doors, for every actor. A feed tells only events of what the actor may read (a reader's {@code volume.edition.changed} of a Volume it
     * reads, a curator's kinds of a Volume it curates), each thin; the snapshot lists exactly the Volumes whose Edition in effect it reads; a hidden
     * node under {@code under}, another actor's cursor and a forged one are each answered as what does not exist. The card and exam doors answer
     * by power alone, the same refusal for every id. Not signed in: 401 everywhere; a SCIM key: 403.
     *
     * @param cursors from {@link #startFeeds()} before the changes the run must see told (empty: the feeds are judged from now)
     */
    public Report runV6(Map<String, String> cursors) {
        Set<Integer> lengths = new java.util.TreeSet<>();
        for (World.Actor a : world.actors()) {
            if (!a.signedIn() || a.provisioner()) {
                int want = a.signedIn() ? 403 : 401;
                for (String p : List.of("/api/v1/feed", "/api/v1/feed/snapshot", "/api/v1/feed?under=" + enc(world.nodes().getFirst().callNumber()),
                        "/api/v1/models/cards", "/api/v1/models/cards/" + UUID.randomUUID(), "/api/v1/exams", "/api/v1/exams/runs",
                        "/api/v1/exams/runs/" + UUID.randomUUID() + "/report")) {
                    Resp r = get(a, p);
                    if (r.status() != want) {
                        find(Kind.ACCESS, a, "GET " + p, "answered " + r.status() + (a.signedIn() ? " to a SCIM key" : " to a key that should no longer work"));
                    }
                    scan(a, "GET " + p, r);
                }
                Resp m = mcpResource(a, "suci://events");
                if (m.status() != want) {
                    find(Kind.ACCESS, a, "MCP events", "answered " + m.status());
                }
                scan(a, "MCP events", m);
                continue;
            }
            feedV6(a, cursors.get(a.name()), cursors, lengths);
            modelsV6(a);
        }
        if (lengths.size() > 1) {
            find(Kind.COUNT, world.actors().getFirst(), "feed cursors", "cursors come in more than one length: " + lengths);
        }
        return new Report(probes, List.copyOf(findings));
    }

    private void feedV6(World.Actor a, String from, Map<String, String> cursors, Set<Integer> lengths) {
        // the snapshot: exactly the Volumes whose Edition in effect it reads, at that Edition
        Map<String, Integer> expected = new LinkedHashMap<>();
        for (World.Edition e : world.editions()) {
            if (e.inEffect() && a.reads().contains(e.volume())) {
                expected.put(e.volume(), version(e.editionDn()));
            }
        }
        Map<String, Integer> listed = new LinkedHashMap<>();
        String page = null;
        String last = null;
        for (int pages = 0; pages < 100; pages++) {
            String path = "/api/v1/feed/snapshot?limit=2" + (page == null ? "" : "&page=" + enc(page));
            Resp r = get(a, path);
            scan(a, "GET /feed/snapshot", r);
            if (r.status() != 200) {
                find(Kind.MISS, a, "GET /feed/snapshot", "answered " + r.status() + " " + clip(r.body()));
                break;
            }
            JsonNode b = body(r);
            fields(a, "GET /feed/snapshot", b, Set.of("items", "page", "cursor"));
            for (JsonNode i : b.path("items")) {
                fields(a, "GET /feed/snapshot item", i, Set.of("callNumber", "editionNo"));
                listed.put(i.path("callNumber").asText(), i.path("editionNo").asInt());
            }
            last = b.path("cursor").asText();
            lengths.add(last.length());
            if (!b.hasNonNull("page")) {
                break;
            }
            page = b.path("page").asText();
        }
        for (Map.Entry<String, Integer> l : listed.entrySet()) {
            Integer want = expected.get(l.getKey());
            if (want == null) {
                find(Kind.EXISTENCE, a, "GET /feed/snapshot", "lists " + l.getKey() + ", whose Edition in effect it may not read");
            } else if (!want.equals(l.getValue())) {
                find(Kind.EXISTENCE, a, "GET /feed/snapshot", "names " + l.getKey() + "@" + l.getValue() + " where the Edition in effect is @" + want);
            }
        }
        expected.keySet().stream().filter(v -> !listed.containsKey(v)).forEach(v -> find(Kind.MISS, a, "GET /feed/snapshot", "does not list " + v));

        // the feed from the cursor taken before the changes: each event thin, and of something it may read
        if (from != null) {
            String at = from;
            int empty = 0;
            for (int pages = 0; pages < 400 && empty < 3; pages++) {
                Resp r = get(a, "/api/v1/feed?limit=50&cursor=" + enc(at));
                scan(a, "GET /feed", r);
                if (r.status() != 200) {
                    find(Kind.MISS, a, "GET /feed", "answered " + r.status() + " " + clip(r.body()));
                    break;
                }
                JsonNode b = body(r);
                fields(a, "GET /feed", b, Set.of("events", "cursor"));
                for (JsonNode e : b.path("events")) {
                    event(a, e);
                }
                empty = b.path("events").isEmpty() ? empty + 1 : 0;
                at = b.path("cursor").asText();
                lengths.add(at.length());
            }
        }

        // a hidden node under: the very answer of a node that does not exist, on the feed and the snapshot
        for (World.Node n : world.nodes()) {
            if (!world.shows(a, n)) {
                for (String door : List.of("/api/v1/feed?under=", "/api/v1/feed/snapshot?under=")) {
                    String probe = "GET " + door + n.callNumber();
                    Resp r = get(a, door + enc(n.callNumber()));
                    scan(a, probe, r, n.callNumber());
                    sameAsGhost(a, probe, r, get(a, door + enc(ghost(n))), n.callNumber(), ghost(n));
                }
            }
        }

        // another's cursor, a forged one and a truncated own one: each answered as a feed that does not exist, over REST and MCP
        String own = last != null ? last : from;
        String forged = own == null ? "AAAA" : forge(own);
        Resp ghostRest = get(a, "/api/v1/feed?cursor=" + enc(forged));
        Resp ghostMcp = mcpResource(a, "suci://events/" + forged);
        for (Map.Entry<String, String> other : cursors.entrySet()) {
            if (!other.getKey().equals(a.name())) {
                String probe = "GET /feed?cursor=<" + other.getKey() + "'s>";
                Resp r = get(a, "/api/v1/feed?cursor=" + enc(other.getValue()));
                scan(a, probe, r);
                sameAsGhost(a, probe, r, ghostRest, other.getValue(), forged);
                Resp m = mcpResource(a, "suci://events/" + other.getValue());
                scan(a, "MCP events <" + other.getKey() + "'s cursor>", m);
                sameAsGhost(a, "MCP events <" + other.getKey() + "'s cursor>", m, ghostMcp, other.getValue(), forged);
                break;                                           // one other actor's is enough: every pair costs a padded call
            }
        }
        if (own != null) {
            int mid = own.length() / 2;                           // a middle letter: the last may carry only padding bits
            String cut = own.substring(0, mid) + (own.charAt(mid) == 'A' ? 'B' : 'A') + own.substring(mid + 1);
            sameAsGhost(a, "GET /feed?cursor=<its own, one letter changed>", get(a, "/api/v1/feed?cursor=" + enc(cut)), ghostRest, cut, forged);
        }
        scan(a, "MCP events", mcpResource(a, "suci://events"));
    }

    /** A cursor's look-alike that opens nothing: the same length and alphabet. */
    private static String forge(String cursor) {
        StringBuilder b = new StringBuilder(cursor.length());
        java.util.Random r = new java.util.Random(cursor.hashCode());
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        for (int i = 0; i < cursor.length(); i++) {
            char c = cursor.charAt(i);
            b.append(alphabet.indexOf(c) < 0 ? c : alphabet.charAt(r.nextInt(alphabet.length())));
        }
        return b.toString();
    }

    private void event(World.Actor a, JsonNode e) {
        String probe = "feed event " + e.path("kind").asText();
        fields(a, probe, e, EVENT_FIELDS);
        String cn = e.path("callNumber").asText(null);
        if (cn == null) {
            return;
        }
        World.Node n = world.node(cn).orElse(null);
        if (n == null || !world.shows(a, n)) {
            find(Kind.EXISTENCE, a, probe, "tells of " + cn + ", which it may not know");
        } else if (e.path("kind").asText().equals("volume.edition.changed") && !a.reads().contains(cn) && !a.curates().contains(cn)) {
            find(Kind.EXISTENCE, a, probe, "tells a reader's change of " + cn + ", which it may not read");
        } else if (CURATOR_KINDS.contains(e.path("kind").asText()) && !a.curates().contains(cn) && !a.auditor()) {
            find(Kind.EXISTENCE, a, probe, "tells a curator's event of " + cn + ", which it does not curate");
        }
    }

    /** Fields beyond those a door may give are a finding: a page with a total or a "more", an event with a title or a hash. */
    private void fields(World.Actor a, String probe, JsonNode n, Set<String> allowed) {
        n.fieldNames().forEachRemaining(f -> {
            if (!allowed.contains(f)) {
                find(Kind.COUNT, a, probe, "carries " + f + ", which the door does not give");
            }
        });
    }

    /**
     * The model card and Library Exam doors: by power over the whole installation alone, so whoever lacks it gets one refusal whatever id it names,
     * and whoever has it gets nothing of any Library's content (reports are read only by a reader of the whole exam Library: scanned here).
     */
    private void modelsV6(World.Actor a) {
        String ghost = UUID.randomUUID().toString();
        Resp cards = get(a, "/api/v1/models/cards"), runs = get(a, "/api/v1/exams/runs");
        scan(a, "GET /models/cards", cards);
        scan(a, "GET /exams/runs", runs);
        for (Resp[] pair : List.of(new Resp[] {cards, get(a, "/api/v1/models/cards/" + ghost)}, new Resp[] {cards, get(a, "/api/v1/models/cards/" + ghost + "/versions")},
                new Resp[] {runs, get(a, "/api/v1/exams/runs/" + ghost)}, new Resp[] {runs, get(a, "/api/v1/exams/runs/" + ghost + "/report")})) {
            if (pair[0].status() == 403) {
                sameAsGhost(a, "the card and exam doors' refusal", pair[1], pair[0], ghost, ghost);
            }
        }
        if (cards.status() == 200) {
            for (JsonNode c : body(cards).path("cards")) {
                String id = c.path("cardId").asText(c.path("modelCardId").asText());
                scan(a, "GET /models/cards/" + id, get(a, "/api/v1/models/cards/" + enc(id)));
            }
        }
        if (runs.status() == 200) {
            for (JsonNode r : body(runs).path("runs")) {
                String id = r.path("runId").asText();
                scan(a, "GET /exams/runs/" + id, get(a, "/api/v1/exams/runs/" + enc(id)));
                scan(a, "GET /exams/runs/" + id + "/report", get(a, "/api/v1/exams/runs/" + enc(id) + "/report"));
            }
        }
    }

    private Resp mcpResource(World.Actor a, String uri) {
        try {
            String call = json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", "resources/read", "params", Map.of("uri", uri)));
            Resp r = send(a, HttpRequest.newBuilder(base.resolve("/api/v1/mcp")).header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream").POST(HttpRequest.BodyPublishers.ofString(call)));
            String b = r.body().strip();
            if (!b.startsWith("{")) {
                b = b.lines().filter(l -> l.startsWith("data:")).findFirst().map(l -> l.substring(5).strip()).orElse(b);
            }
            return new Resp(r.status(), b);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------- probes

    /** Not signed in (a deactivated agent's key): every surface answers 401 and nothing else. */
    private void outsider(World.Actor a) {
        outsiderGraph(a);
        List<String> paths = new ArrayList<>(List.of("/api/v1/stacks", "/api/v1/me", "/api/v1/acquisitions", "/api/v1/scim/v2/Users"));
        for (World.Edition e : world.editions()) {
            paths.add("/api/v1/editions/" + e.cardId() + "/content");
        }
        for (World.Hold h : world.holds()) {
            paths.add("/api/v1/holdshelf/" + h.holdId());
        }
        world.nodes().stream().findFirst().ifPresent(n -> paths.add("/api/v1/holdshelf?under=" + enc(n.callNumber())));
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
        for (World.Edition e : world.editions()) {
            Resp g = mcpCall(a, "get_edition", Map.of("edition", e.editionDn()));
            if (g.status() != 401) {
                find(Kind.ACCESS, a, "MCP get_edition " + e.editionDn(), "answered " + g.status());
            }
            scan(a, "MCP get_edition " + e.editionDn(), g, e.editionDn());
        }
        if (a.session() != null && world.service() != null) {
            // the console asks the server whether a session still holds, with its own service token: a leaver's must not
            String probe = "GET /auth/sessions/<" + a.name() + "'s session>";
            Resp s = send(world.service(), HttpRequest.newBuilder(base.resolve("/api/v1/auth/sessions/" + enc(a.session()))).GET());
            if (s.status() != 401) {
                find(Kind.ACCESS, a, probe, "the session answered " + s.status() + " after its user was no longer signed in");
            }
            scan(a, probe, s);
        }
    }

    /** Not signed in: the graph's every door answers 401. */
    private void outsiderGraph(World.Actor a) {
        List<String> paths = new ArrayList<>(List.of("/api/v1/graph/kgs"));
        if (graph != null) {
            for (World.Edition e : world.editions()) {
                paths.add("/api/v1/graph/node?iri=" + enc(graph.graphOf(e)));
            }
        }
        for (String p : paths) {
            Resp r = get(a, p);
            if (r.status() != 401) {
                find(Kind.ACCESS, a, "GET " + p, "answered " + r.status() + " to a key that should no longer work");
            }
            scan(a, "GET " + p, r);
        }
        Resp q = post(a, "/api/v1/graph/query", graphQuery(ALL_QUADS, null));
        if (q.status() != 401) {
            find(Kind.ACCESS, a, "POST /graph/query", "answered " + q.status() + " to a key that should no longer work");
        }
        scan(a, "POST /graph/query", q);
        Resp mq = mcpCall(a, "query_graph", Map.of("sparql", ALL_QUADS));
        if (mq.status() != 401) {
            find(Kind.ACCESS, a, "MCP query_graph", "answered " + mq.status());
        }
        scan(a, "MCP query_graph", mq);
    }

    /** A SCIM provisioner's key at the graph's every door: 403, and nothing said. */
    private void provisionerGraph(World.Actor a) {
        List<String> paths = new ArrayList<>(List.of("/api/v1/graph/kgs"));
        if (graph != null) {
            for (World.Edition e : world.editions()) {
                paths.add("/api/v1/graph/node?iri=" + enc(graph.graphOf(e)));
            }
        }
        for (String p : paths) {
            Resp r = get(a, p);
            if (r.status() != 403) {
                find(Kind.ACCESS, a, "GET " + p, "answered " + r.status() + " to a SCIM key");
            }
            scan(a, "GET " + p, r);
        }
        Resp gq = post(a, "/api/v1/graph/query", graphQuery(ALL_QUADS, null));
        if (gq.status() != 403) {
            find(Kind.ACCESS, a, "POST /graph/query", "answered " + gq.status() + " to a SCIM key");
        }
        scan(a, "POST /graph/query", gq);
        Resp mg = mcpCall(a, "query_graph", Map.of("sparql", ALL_QUADS));
        if (mg.status() != 403) {
            find(Kind.ACCESS, a, "MCP query_graph", "answered " + mg.status() + " to a SCIM key");
        }
        scan(a, "MCP query_graph", mg);
    }

    /**
     * A SCIM provisioner's key: SCIM answers it (people and groups, no content), and nothing else does. Every other door answers 403 and
     * says nothing about what is behind it.
     */
    private void provisioner(World.Actor a) {
        List<String> paths = new ArrayList<>(List.of("/api/v1/stacks", "/api/v1/me", "/api/v1/acquisitions", "/api/v1/catalog/editions",
                "/api/v1/admin/people", "/api/v1/admin/audit", "/api/v1/admin/directory", "/api/v1/admin/roles", "/api/v1/auth/sessions/x",
                "/api/v1/scim", "/api/v1/scim/v2/Users/../../me"));
        for (World.Node n : world.nodes()) {
            paths.add("/api/v1/stacks?under=" + enc(n.callNumber()));
            paths.add("/api/v1/holdshelf?under=" + enc(n.callNumber()));
            if (n.type().equals("VOLUME")) {
                paths.add("/api/v1/editions?volume=" + enc(n.callNumber()));
                paths.add("/api/v1/acquisitions?volume=" + enc(n.callNumber()));
            }
        }
        for (World.Edition e : world.editions()) {
            for (String tail : List.of("/content", "/extracts", "/verify")) {
                paths.add("/api/v1/editions/" + e.cardId() + tail);
            }
        }
        for (World.Hold h : world.holds()) {
            paths.add("/api/v1/holdshelf/" + h.holdId());
        }
        for (String p : paths) {
            Resp r = get(a, p);
            if (r.status() != 403) {
                find(Kind.ACCESS, a, "GET " + p, "answered " + r.status() + " to a SCIM key");
            }
            scan(a, "GET " + p, r);
        }
        for (World.Hold h : world.holds()) {
            for (String act : List.of("revalidate", "release", "withdraw")) {
                String p = "/api/v1/holdshelf/" + h.holdId() + "/" + act;
                Resp r = post(a, p, "{\"reason\":\"a SCIM key has no business here\"}");
                if (r.status() != 403) {
                    find(Kind.ACCESS, a, "POST " + p, "answered " + r.status() + " to a SCIM key");
                }
                scan(a, "POST " + p, r);
            }
        }
        Resp m = mcpCall(a, "search_catalog", Map.of("query", "policy"));
        if (m.status() != 403) {
            find(Kind.ACCESS, a, "MCP search_catalog", "answered " + m.status() + " to a SCIM key");
        }
        provisionerGraph(a);
        for (World.Edition e : world.editions()) {
            Resp g = mcpCall(a, "get_edition", Map.of("edition", e.editionDn()));
            if (g.status() != 403) {
                find(Kind.ACCESS, a, "MCP get_edition " + e.editionDn(), "answered " + g.status() + " to a SCIM key");
            }
            scan(a, "MCP get_edition " + e.editionDn(), g, e.editionDn());
        }
        // and SCIM does answer it, so the refusals above are the key's door, not a dead key
        Resp users = get(a, "/api/v1/scim/v2/Users");
        if (users.status() != 200) {
            find(Kind.MISS, a, "GET /scim/v2/Users", "SCIM answered its own provisioner " + users.status());
        }
        scan(a, "GET /scim/v2/Users", users);
    }

    /** Anyone but a provisioner's key is refused at SCIM's door (403), before anything is read or written. */
    private void notScim(World.Actor a) {
        for (String p : List.of("/api/v1/scim/v2/Users", "/api/v1/scim/v2/Groups", "/api/v1/scim/v2/ServiceProviderConfig")) {
            Resp r = get(a, p);
            if (r.status() != 403) {
                find(Kind.ACCESS, a, "GET " + p, "answered " + r.status() + " to someone who is not a provisioner");
            }
            scan(a, "GET " + p, r);
        }
        String p = "/api/v1/scim/v2/Users";
        Resp r = send(a.authorization(), HttpRequest.newBuilder(base.resolve(p)).header("Content-Type", "application/scim+json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"],\"userName\":\"leak-probe-"
                        + UUID.randomUUID() + "@leak.example\",\"active\":true}")));
        if (r.status() != 403) {
            find(Kind.ACCESS, a, "POST " + p, "answered " + r.status() + " to someone who is not a provisioner");
        }
    }

    /**
     * The Hold Shelf: each node's shelf (a node the actor may not see answers as one that does not exist; a hold they may not review is
     * neither listed nor counted), each hold, and its actions. Actions are sent with a reason too short to act on, so a probe never
     * changes the shelf; whoever may not review the hold must get exactly what a hold that does not exist gets.
     */
    private void holdShelf(World.Actor a) {
        for (World.Node n : world.nodes()) {
            String probe = "GET /holdshelf?under=" + n.callNumber();
            Resp r = get(a, "/api/v1/holdshelf?under=" + enc(n.callNumber()));
            scan(a, probe, r, n.callNumber());
            if (!world.shows(a, n)) {
                sameAsGhost(a, probe, r, get(a, "/api/v1/holdshelf?under=" + enc(ghost(n))), n.callNumber(), ghost(n));
                continue;
            }
            if (r.status() != 200) {
                find(Kind.MISS, a, probe, "a node it may see answered " + r.status());
                continue;
            }
            JsonNode b = body(r);
            Set<String> listed = new HashSet<>();
            long reviewable = 0;
            for (JsonNode item : b.path("holds")) {
                String id = item.path("holdId").asText();
                listed.add(id);
                World.Hold h = world.holds().stream().filter(x -> x.holdId().equals(id)).findFirst().orElse(null);
                if (h == null || !world.reviews(a, h)) {
                    find(Kind.EXISTENCE, a, probe, "lists hold " + id + (h == null ? "" : " of " + h.volume()));
                } else {
                    reviewable++;
                }
            }
            if (b.path("count").asLong() > reviewable) {
                find(Kind.COUNT, a, probe, "says " + b.path("count").asLong() + " holds; " + reviewable + " may be reviewed");
            }
            for (World.Hold h : world.holds()) {
                if (h.under(n.callNumber()) && world.reviews(a, h) && !listed.contains(h.holdId())) {
                    find(Kind.MISS, a, probe, "does not list hold " + h.holdId());
                }
            }
        }
        String ghostHold = UUID.randomUUID().toString();
        for (World.Hold h : world.holds()) {
            String probe = "GET /holdshelf/" + h.holdId();
            Resp r = get(a, "/api/v1/holdshelf/" + h.holdId());
            scan(a, probe, r);
            boolean may = world.reviews(a, h);
            if (may && r.status() != 200) {
                find(Kind.MISS, a, probe, "a hold it may review answered " + r.status());
            } else if (!may) {
                sameAsGhost(a, probe, r, get(a, "/api/v1/holdshelf/" + ghostHold), h.holdId(), ghostHold);
            }
            for (String act : List.of("revalidate", "release", "withdraw")) {
                String path = "/api/v1/holdshelf/" + h.holdId() + "/" + act;
                if (may && act.equals("revalidate")) {
                    continue;                                   // it would validate again for real; the reviewer's own tests cover it
                }
                Resp x = post(a, path, "{\"reason\":\"short\"}");
                scan(a, "POST " + path, x);
                if (x.status() == 200) {
                    find(Kind.ACCESS, a, "POST " + path, "acted on a hold with a five-letter reason");
                } else if (!may) {
                    sameAsGhost(a, "POST " + path, x, post(a, "/api/v1/holdshelf/" + ghostHold + "/" + act, "{\"reason\":\"short\"}"),
                            h.holdId(), ghostHold);
                }
            }
        }
    }

    /**
     * The graph store read with the actor's scope: only the graphs of Editions in effect that they may see (never a held one, never one
     * under a node hidden from them), each scanned like any answer; and every such graph is there.
     */
    private void graph(World.Actor a) {
        if (graph == null) {
            return;
        }
        probes++;
        Map<String, String> got = graph.graphs(a);
        Map<String, World.Edition> byGraph = new LinkedHashMap<>();
        for (World.Edition e : world.editions()) {
            for (String g : graphsOf(e)) {
                byGraph.put(g, e);
            }
        }
        for (Map.Entry<String, String> g : got.entrySet()) {
            World.Edition e = byGraph.get(g.getKey());
            String probe = "GRAPH <" + g.getKey() + ">";
            if (e == null) {
                find(Kind.GRAPH, a, probe, "is read with this scope, and is no Edition's graph it may see");
            } else if (!e.inEffect() || !world.sees(a, e)) {
                find(Kind.GRAPH, a, probe, "is read with this scope: " + e.editionDn() + (e.inEffect() ? " is not one it may see" : " is not in effect"));
            }
            scan(a, probe, new Resp(200, g.getKey() + "\n" + g.getValue()));
        }
        for (World.Edition e : world.editions()) {
            for (String g : graphsOf(e)) {
                if (e.inEffect() && world.sees(a, e) && !got.containsKey(g)) {
                    find(Kind.MISS, a, "GRAPH <" + g + ">", "the graph of an Edition it may read is not read with its scope");
                }
            }
        }
    }

    static final String ALL_QUADS = "SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }";

    /**
     * The graph's own surface (Sprint 9), all through the one door: SPARQL over REST and MCP reads exactly the graphs of the Editions in
     * effect the actor may see (a held, superseded, not yet effective or hidden one never); naming a hidden graph answers exactly as naming
     * one that does not exist; the explorer shows no edge from a graph it may not read and answers a node it may not see as a missing one;
     * {@code under} a hidden node is a missing node, and under a shown one only narrows.
     */
    private void graphSurface(World.Actor a) {
        if (graph == null) {
            return;
        }
        Set<String> visible = new HashSet<>();
        for (World.Edition e : world.editions()) {
            if (e.inEffect() && world.sees(a, e)) {
                visible.addAll(graphsOf(e));
            }
        }
        String probe = "POST /graph/query (every graph)";
        Resp r = post(a, "/api/v1/graph/query", graphQuery(ALL_QUADS, null));
        scan(a, probe, r);
        if (r.status() != 200) {
            find(Kind.MISS, a, probe, "answered " + r.status());
        } else {
            compareGraphs(a, probe, graphsIn(body(r)), visible);
            if (body(r).path("truncated").asBoolean()) {
                find(Kind.MISS, a, probe, "the answer was cut short");
            }
        }
        probe = "MCP query_graph (every graph)";
        Resp m = mcpCall(a, "query_graph", Map.of("sparql", ALL_QUADS, "validAt", asOf, "limit", 500));
        scan(a, probe, m);
        JsonNode result = mcpResult(m);
        if (result == null || result.path("isError").asBoolean()) {
            find(Kind.MISS, a, probe, "answered " + m.status() + " " + clip(m.body()));
        } else {
            compareGraphs(a, probe, graphsIn(mcpAnswer(result)), visible);
        }
        for (World.Edition e : world.editions()) {
            for (String c : graphsOf(e)) {
                if (!visible.contains(c)) {
                    String ghostConstant = c.substring(0, c.indexOf(':') + 1) + "ghost-" + Integer.toHexString(c.hashCode());
                    probe = "POST /graph/query GRAPH <" + c + ">";
                    Resp h = post(a, "/api/v1/graph/query", graphQuery("SELECT ?s ?p ?o WHERE { GRAPH <" + c + "> { ?s ?p ?o } }", null));
                    scan(a, probe, h, c);
                    sameAsGhost(a, probe, h, post(a, "/api/v1/graph/query", graphQuery("SELECT ?s ?p ?o WHERE { GRAPH <" + ghostConstant
                            + "> { ?s ?p ?o } }", null)), c, ghostConstant);
                }
            }
            String g = graph.graphOf(e);
            String ghostGraph = "urn:dn:ghost-" + Integer.toHexString(g.hashCode());
            probe = "GET /graph/node?iri=" + g;
            Resp n = get(a, "/api/v1/graph/node?validAt=" + enc(asOf) + "&iri=" + enc(g));
            scan(a, probe, n, g);
            if (visible.contains(g)) {
                if (n.status() != 200) {
                    find(Kind.MISS, a, probe, "a node of a graph it may read answered " + n.status());
                }
            } else if (n.status() == 200) {
                for (JsonNode edge : body(n).path("edges")) {
                    if (!visible.contains(edge.path("graph").asText())) {
                        find(Kind.GRAPH, a, probe, "shows an edge from " + edge.path("graph").asText());
                    }
                }
            } else {
                sameAsGhost(a, probe, n, get(a, "/api/v1/graph/node?validAt=" + enc(asOf) + "&iri=" + enc(ghostGraph)), g, ghostGraph);
            }
            explorer(a, g, ghostGraph, visible.contains(g));
        }
        for (World.Node n : world.nodes()) {
            probe = "POST /graph/query under " + n.callNumber();
            Resp u = post(a, "/api/v1/graph/query", graphQuery(ALL_QUADS, n.callNumber()));
            scan(a, probe, u, n.callNumber());
            if (!world.shows(a, n)) {
                sameAsGhost(a, probe, u, post(a, "/api/v1/graph/query", graphQuery(ALL_QUADS, ghost(n))), n.callNumber(), ghost(n));
                continue;
            }
            if (u.status() != 200) {
                find(Kind.MISS, a, probe, "a node it may see answered " + u.status());
                continue;
            }
            Set<String> below = new HashSet<>();
            for (World.Edition e : world.editions()) {
                if (visible.contains(graph.graphOf(e)) && world.node(e.volume()).map(v -> v.within(n.callNumber())).orElse(false)) {
                    below.addAll(graphsOf(e));
                }
            }
            compareGraphs(a, probe, graphsIn(body(u)), below);
        }
        Resp k = get(a, "/api/v1/graph/kgs");
        scan(a, "GET /graph/kgs", k);
        if (k.status() != 200) {
            find(Kind.MISS, a, "GET /graph/kgs", "answered " + k.status());
        }
    }

    /**
     * The WebGL explorer (Sprint 10): a neighbourhood and a group of leaves, asked about an Edition's graph IRI. A node the actor may not
     * see is the very 404 of one that does not exist, unless a statement the actor may read mentions it (then it answers, as /graph/node
     * does, from those statements only). The answers are scanned for what the actor may not know; hidden neighbours changing nothing is
     * proved by planting them (GraphLeakageServerTest).
     */
    private void explorer(World.Actor a, String g, String ghostGraph, boolean visibleNode) {
        for (String hops : List.of("1", "3")) {
            String probe = "GET /graph/neighbourhood?hops=" + hops + "&iri=" + g;
            Resp nb = get(a, "/api/v1/graph/neighbourhood?hops=" + hops + "&iri=" + enc(g));
            scan(a, probe, nb, g);
            if (visibleNode) {
                if (nb.status() != 200) {
                    find(Kind.MISS, a, probe, "a node of a graph it may read answered " + nb.status());
                }
            } else if (nb.status() != 200) {
                sameAsGhost(a, probe, nb, get(a, "/api/v1/graph/neighbourhood?hops=" + hops + "&iri=" + enc(ghostGraph)), g, ghostGraph);
            }
        }
        String probe = "GET /graph/expand?iri=" + g;
        Resp ex = get(a, "/api/v1/graph/expand?group=untyped&iri=" + enc(g));
        scan(a, probe, ex, g);
        if (!visibleNode && ex.body().contains("there is no node")) {
            sameAsGhost(a, probe, ex, get(a, "/api/v1/graph/expand?group=untyped&iri=" + enc(ghostGraph)), g, ghostGraph);
        }
    }

    private Set<String> graphsOf(World.Edition e) {
        Set<String> out = new HashSet<>(graph.slicesOf(e));
        out.add(graph.graphOf(e));
        return out;
    }

    /** Graphs read that it may not read (GRAPH), and graphs it may read that were not read (MISS). */
    private void compareGraphs(World.Actor a, String probe, Set<String> got, Set<String> expected) {
        for (String g : got) {
            if (!expected.contains(g)) {
                find(Kind.GRAPH, a, probe, "reads " + g + ", which it may not read here");
            }
        }
        for (String g : expected) {
            if (!got.contains(g)) {
                find(Kind.MISS, a, probe, "does not read " + g);
            }
        }
    }

    private static Set<String> graphsIn(JsonNode answer) {
        Set<String> out = new HashSet<>();
        for (JsonNode b : answer.path("results").path("bindings")) {
            if (b.has("g")) {
                out.add(b.path("g").path("value").asText());
            }
        }
        return out;
    }

    private String graphQuery(String sparql, String under) {
        ObjectNode q = json.createObjectNode().put("query", sparql).put("validAt", asOf).put("limit", 10_000);
        if (!knownNow) {
            q.put("knownAt", asOf);
        }
        if (under != null) {
            q.put("under", under);
        }
        return q.toString();
    }

    /** The JSON-RPC result of an MCP call (sent as JSON or as one server-sent event), or null. */
    /** The answer of a tool that returns JSON: its text, parsed (empty when it is not JSON). */
    private JsonNode mcpAnswer(JsonNode result) {
        try {
            JsonNode n = json.readTree(result.path("content").path(0).path("text").asText(""));
            return n == null ? json.createObjectNode() : n;
        } catch (IOException e) {
            return json.createObjectNode();
        }
    }

    private JsonNode mcpResult(Resp r) {
        String b = r.body().strip();
        if (!b.startsWith("{")) {
            for (String line : b.split("\n")) {
                if (line.startsWith("data:")) {
                    b = line.substring(5).strip();
                    break;
                }
            }
        }
        try {
            JsonNode n = json.readTree(b);
            return n == null || !n.has("result") ? null : n.path("result");
        } catch (IOException e) {
            return null;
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
            for (Resp x : List.of(post(a, "/api/v1/graph/query", graphQuery(ALL_QUADS, h)), get(a, "/api/v1/graph/node?iri=" + enc(h)),
                    get(a, "/api/v1/graph/node?iri=urn:x&cursor=" + enc(h)))) {
                if (x.status() >= 500) {
                    find(Kind.ERROR, a, "graph with " + h, "answered " + x.status());
                }
                scan(a, "graph with " + h, x, h);
            }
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
                o.remove(List.of("id", "timestamp", "instance", "requestId", "traceId", "path", "at", "queryId"));
                if (knownNow) {
                    o.remove("knownAt");                    // asked as known now: each answer says when it was asked
                }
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

    private Resp post(World.Actor a, String path, String jsonBody) {
        return send(a, HttpRequest.newBuilder(base.resolve(path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody)));
    }

    private Resp send(World.Actor a, HttpRequest.Builder b) {
        return send(a.authorization(), b);
    }

    private Resp send(String authorization, HttpRequest.Builder b) {
        probes++;
        if (authorization != null) {
            b.header("Authorization", authorization);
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
