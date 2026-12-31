// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphCapabilities;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.LensRouter;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import com.ash.suci.graph.pg.query.ScopeSql;
import com.ash.suci.graph.pg.query.SqlCompiler;
import com.ash.suci.persistence.PgStacks;
import com.ash.suci.query.SparqlParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.apache.jena.query.QueryParseException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The one door to the graph (Sprint 9): REST, MCP and the explorer all read through here, so the scope ({@link GraphScopes}), the limits,
 * the error rules and the audit are the same whichever way a question comes in.
 *
 * <ul>
 * <li><b>Scope.</b> The reader's Library Card, narrowed (never widened) by {@code under}, {@code graphs}, {@code kg} and {@code shelf}. A
 * hidden node and one that does not exist give the same 404; an empty scope answers with no rows. As of a time (S14 §5, the Time Machine)
 * the card is also met with the reader's card then ({@link AsOfScope}), and an Edition withdrawn since is hidden at every instant: the SPARQL
 * door and the explorer's three doors alike.</li>
 * <li><b>Limits.</b> Plans of at most 48 patterns and 1000 VALUES rows; rows and time capped per query; at most two queries per principal
 * at once (429), and a node-wide cap shared by everyone.</li>
 * <li><b>Errors.</b> A parse error gives its position only; an unsupported operator is named; anything else is one fixed sentence and a
 * {@code queryId}, the detail going to the server log only. No error names a graph, gives a count or shows SQL.</li>
 * <li><b>Audit.</b> {@code graph.query}, target {@code sha256:} of the query (never its text), with when it was asked as of, the rows
 * and whether it was cut; ALLOWED, DENIED or FAILED; privileged when content was reached through system-admin; an agent's human in
 * {@code on_behalf_of}.</li>
 * </ul>
 * No answer carries the time a query took.
 */
@Component
public class GraphQueries {

    public static final int MAX_BODY_BYTES = 64 * 1024;
    public static final int MAX_QUERY_BYTES = 32 * 1024;
    public static final int MAX_PATTERNS = 48;
    public static final int MAX_VALUES_ROWS = 1000;
    public static final int DEFAULT_LIMIT = 1000, MAX_LIMIT = 10_000;
    public static final int DEFAULT_TIMEOUT_MS = 10_000, MAX_TIMEOUT_MS = 30_000;
    public static final int NODE_DEFAULT_LIMIT = 50, NODE_MAX_LIMIT = 100;
    public static final int MAX_KGS = 50;
    /** Queries one principal may have running at once. */
    public static final int PER_PRINCIPAL = 2;
    public static final String FAILED = "The graph query failed; quote its queryId to an administrator.";

    static final String RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
    static final List<String> LABELS = List.of("http://www.w3.org/2000/01/rdf-schema#label", "http://www.w3.org/2004/02/skos/core#prefLabel");
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    private static final Pattern CURSOR = Pattern.compile("(out|in):(0|[1-9][0-9]{0,8})");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final System.Logger LOG = System.getLogger(GraphQueries.class.getName());

    /** Which tiers a query reads. */
    public enum Graphs {
        EDITIONS, DOMAIN, ALL;

        /** Null when not given: then a query naming KGs reads the Domain tier, and any other reads all. */
        public static Graphs parse(String s) {
            if (s == null) {
                return null;
            }
            return switch (s) {
                case "editions" -> EDITIONS;
                case "domain" -> DOMAIN;
                case "all" -> ALL;
                default -> throw bad("graphs is editions, domain, all or a shelf as urn:focus:<shelfId>.");
            };
        }
    }

    /**
     * One SPARQL query, its bounds already checked by whoever read it. {@code via}: rest or mcp. {@code maxChars}: the most characters the
     * answer may take as JSON (rows are dropped from the end to fit, before the audit counts them); 0 for no cap.
     */
    public record Request(String query, Instant validAt, Instant knownAt, CallNumber under, Graphs graphs, List<String> kgs, int limit,
            int timeoutMs, String via, int maxChars, UUID shelf) {

        /** A query that names no Shelf in a field (its FROM may still name one). */
        public Request(String query, Instant validAt, Instant knownAt, CallNumber under, Graphs graphs, List<String> kgs, int limit, int timeoutMs,
                String via, int maxChars) {
            this(query, validAt, knownAt, under, graphs, kgs, limit, timeoutMs, via, maxChars, null);
        }
    }

    private final GraphStores stores;
    private final GraphScopes scopes;
    private final PgStacks stacks;
    private final Authority authority;
    private final DataSource ds;
    private final String nodeId;
    private final Semaphore nodePermits;
    /** The Graph Lens (Sprint 10, §4), or SQL only (the default). */
    private final LensRouter lens;
    private final ConcurrentHashMap<String, AtomicInteger> running = new ConcurrentHashMap<>();
    private final ShelfScopes shelves;
    private final AsOfScope asOf;

    public GraphQueries(GraphStores stores, GraphScopes scopes, PgStacks stacks, Authority authority, DataSource ds, SuciConfig config,
            @Value("${suci.graph.query.node-concurrency:16}") int nodeConcurrency, LensRouter lens, ShelfScopes shelves, AsOfScope asOf) {
        this.shelves = shelves;
        this.asOf = asOf;
        this.lens = lens;
        this.stores = stores;
        this.scopes = scopes;
        this.stacks = stacks;
        this.authority = authority;
        this.ds = ds;
        this.nodeId = config.node().id();
        this.nodePermits = new Semaphore(Math.max(1, nodeConcurrency), true);
    }

    // ------------------------------------------------------------------------------------------------------------------------- SPARQL

    /** Runs a SELECT or ASK: W3C SPARQL JSON results plus {@code truncated}, {@code truncatedBy}, {@code validAt}, {@code knownAt}, {@code queryId}. */
    public Map<String, Object> query(String who, Request req) {
        String queryId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        // the Time Machine's pair (S14 §5). This door takes one of the reader's as-of places, unless it is called from inside a search or a
        // Librarian question, which already hold one for the whole of their request
        AsOfScope.Pair at = AsOfScope.Pair.of(req.validAt(), req.knownAt(), now);
        Instant validAt = at.validAt();
        Instant knownAt = at.knownAt();
        Audit audit = new Audit(who, req.via(), queryId, "sha256:" + sha256(req.query()), validAt, knownAt);
        GraphScopes.Reader reader = null;
        AsOfScope.Permit place = null;
        try {
            reader = scopes.forReader(who, at);      // first, so even a refusal is audited with the agent's human
            notLater(audit, "validAt", validAt, now);
            notLater(audit, "knownAt", knownAt, now);
            place = HOLD_THEIR_OWN.contains(req.via()) ? null : asOf.permit(who, at);
            SparqlParser.Parsed parsed = parse(req.query());
            caps(parsed.plan());
            Optional<GraphScope.Rule.Subtrees> rule = narrow(who, reader, req.under(), req.graphs(), req.kgs(), validAt, knownAt);
            UUID shelf = ShelfScopes.one(req.shelf(), parsed.focus() == null ? null : ShelfScopes.parse("FROM", parsed.focus()));
            if (shelf != null) {
                // resolved whatever the reader's scope holds, so a reader who sees nothing gets the same 404 for a hidden Shelf as anyone
                GraphScope.Rule.Shelf selector = shelves.selector(who, reader, shelf, validAt, knownAt);
                rule = rule.map(r -> r.narrowShelf(selector));
                audit.shelf = shelf;
            }
            notAsOfDomain(req.graphs(), knownAt, now, AS_OF_DOMAIN);
            Map<String, Object> out = new LinkedHashMap<>();
            try (Permit p = permit(who, req.timeoutMs())) {
                QueryLimits limits = new QueryLimits(req.limit(), Duration.ofMillis(req.timeoutMs()));
                if (parsed.form() == SparqlParser.Form.ASK) {
                    boolean yes = false;
                    String by = null;
                    try {
                        if (rule.isPresent()) {
                            var asked = stores.reader().askBounded(parsed.plan(), scope(rule.get(), who), limits);
                            yes = asked.yes();
                            // a no reached with a repeated path stopped at its depth cap may be wrong: it says so, as a cut SELECT does
                            by = asked.truncatedBy() == null ? null : asked.truncatedBy().name();
                        }
                    } catch (GraphException e) {
                        if (!outOfTime(e)) {
                            throw e;
                        }
                        // no is all a cut ASK can say; it says so, as a cut SELECT does
                        LOG.log(System.Logger.Level.INFO, "Graph query " + queryId + " ran out of time");
                        by = "TIME";
                    }
                    boolean cut = by != null;
                    out.put("head", Map.of());
                    out.put("boolean", yes);
                    out.put("truncated", cut);
                    out.put("truncatedBy", by);
                    audit.rows = yes ? 1 : 0;
                    audit.truncated = cut;
                } else {
                    List<String> vars = projected(parsed.plan());
                    List<Map<String, Object>> bindings = new ArrayList<>();
                    boolean truncated = false;
                    Solutions.Truncation reason = null;
                    if (rule.isPresent()) {
                        try (Solutions s = stores.reader().select(parsed.plan(), scope(rule.get(), who), limits)) {
                            while (s.hasNext()) {
                                bindings.add(binding(vars, s.next()));
                            }
                            truncated = s.truncated();
                            reason = s.truncatedBy();
                        }
                    }
                    // the store names why it stopped (rows, time, or a repeated path's depth cap, computed from rows in scope only); a store that
                    // does not say is judged by the count: fewer rows than the limit means it was the time
                    String by = !truncated ? null : reason == Solutions.Truncation.DEPTH || reason == Solutions.Truncation.TIME ? reason.name()
                            : bindings.size() >= req.limit() ? "ROWS" : "TIME";
                    if (req.maxChars() > 0) {
                        int fits = fitting(vars, bindings, by, validAt, knownAt, queryId, req.maxChars());
                        if (fits < bindings.size()) {
                            bindings = new ArrayList<>(bindings.subList(0, fits));
                            truncated = true;
                            by = "ROWS";
                        }
                    }
                    out.put("head", Map.of("vars", vars));
                    out.put("results", Map.of("bindings", bindings));
                    out.put("truncated", truncated);
                    out.put("truncatedBy", by);
                    audit.rows = bindings.size();
                    audit.truncated = truncated;
                }
            }
            out.put("validAt", validAt.toString());
            out.put("knownAt", knownAt.toString());
            out.put("queryId", queryId);
            audit.write("ALLOWED", reader.privileged(), reader.onBehalfOf());
            return out;
        } catch (RuntimeException e) {
            throw refused(e, audit, reader);
        } finally {
            if (place != null) {
                place.close();
            }
        }
    }

    /** The callers of {@link #query} that hold the reader's as-of place for their whole request (S14 §5): a search and a Librarian question. */
    static final Set<String> HOLD_THEIR_OWN = Set.of("search", "librarian");

    // ----------------------------------------------------------------------------------------------------------------------- explorer

    /** {@link #node(String, String, String, Instant, Instant, CallNumber, UUID, int, String)} known now, on no Shelf (before S14). */
    public Map<String, Object> node(String who, String iriText, String dir, Instant validAtGiven, CallNumber under, int limit, String cursor) {
        return node(who, iriText, dir, validAtGiven, null, under, null, limit, cursor);
    }

    /**
     * A node of the graph and its edges, a page at a time: out-edges first, then in-edges ({@code dir=both}). A node with no statement the
     * reader may see answers 404, as one that does not exist. {@code shelf}, {@code validAt} and {@code knownAt} (S14 §4, §5) narrow the read
     * to the Shelf's members the reader sees at that pair, by the S13 selector.
     */
    public Map<String, Object> node(String who, String iriText, String dir, Instant validAtGiven, Instant knownAtGiven, CallNumber under, UUID shelf,
            int limit, String cursor) {
        String queryId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        AsOfScope.Pair at = AsOfScope.Pair.of(validAtGiven, knownAtGiven, now);
        Instant validAt = at.validAt(), knownAt = at.knownAt();
        Term.Iri iri;
        try {
            iri = new Term.Iri(iriText == null ? "" : iriText);
        } catch (IllegalArgumentException e) {
            throw bad("iri is an absolute IRI.");
        }
        if (!List.of("out", "in", "both").contains(dir)) {
            throw bad("dir is out, in or both.");
        }
        if (limit < 1 || limit > NODE_MAX_LIMIT) {
            throw bad("limit is between 1 and " + NODE_MAX_LIMIT + ".");
        }
        String phase = dir.equals("in") ? "in" : "out";
        long offset = 0;
        if (cursor != null && !cursor.isEmpty()) {
            var m = CURSOR.matcher(cursor);
            if (!m.matches() || (m.group(1).equals("out") && dir.equals("in")) || (m.group(1).equals("in") && dir.equals("out"))) {
                throw bad("cursor is not one this server gave.");
            }
            phase = m.group(1);
            offset = Long.parseLong(m.group(2));
        }
        Audit audit = new Audit(who, "explorer", queryId, "sha256:" + sha256("node\n" + dir + "\n" + iri.value() + "\n" + cursor), validAt, knownAt);
        GraphScopes.Reader reader = null;
        try {
            reader = scopes.forReader(who, at);
            notLater(audit, "validAt", validAt, now);
            notLater(audit, "knownAt", knownAt, now);
            Optional<GraphScope.Rule.Subtrees> rule = explorerRule(who, reader, under, shelf, at, now, audit);
            try (AsOfScope.Permit a = asOf.permit(who, at); Permit p = permit(who, DEFAULT_TIMEOUT_MS)) {
                QueryLimits limits = new QueryLimits(NODE_MAX_LIMIT + 1, Duration.ofMillis(DEFAULT_TIMEOUT_MS));
                GraphScope scope = rule.map(r -> scope(r, who)).orElse(null);
                Expr.Const self = new Expr.Const(iri);
                boolean there;
                try {
                    there = scope != null && stores.reader().ask(nodeProbe(iri), scope, limits);
                } catch (GraphException e) {
                    if (!outOfTime(e)) {
                        throw e;
                    }
                    // whether it is there is not known in time: the same cut answer for a hidden node and a missing one
                    LOG.log(System.Logger.Level.INFO, "Graph query " + queryId + " ran out of time");
                    audit.truncated = true;
                    audit.write("ALLOWED", reader.privileged(), reader.onBehalfOf());
                    return cutNode(iri, validAt, at.asOf() ? knownAt : null, queryId);
                }
                if (!there) {
                    throw new SuciException(ErrorCode.NOT_FOUND, "there is no node " + iri.value());
                }
                boolean truncated = false;
                List<Map<String, Object>> edges = new ArrayList<>();
                String next = null;
                if (phase.equals("out")) {
                    Page out = edges(scope, limits, self, true, offset, limit);
                    edges.addAll(out.edges());
                    truncated |= out.truncated();
                    if (out.more()) {
                        next = "out:" + (offset + limit);
                    } else if (dir.equals("both")) {
                        int room = limit - edges.size();
                        Page in = edges(scope, limits, self, false, 0, Math.max(room, 1));
                        truncated |= in.truncated();
                        if (room > 0) {
                            edges.addAll(in.edges());
                            next = in.more() ? "in:" + room : null;
                        } else {
                            next = in.edges().isEmpty() ? null : "in:0";
                        }
                    }
                } else {
                    Page in = edges(scope, limits, self, false, offset, limit);
                    edges.addAll(in.edges());
                    truncated |= in.truncated();
                    next = in.more() ? "in:" + (offset + limit) : null;
                }
                List<String> labels = new ArrayList<>();
                for (Map<String, Term> row : rows(scope, limits, values(self, LABELS, "l"), 20)) {
                    if (row.get("l") instanceof Term.Literal l) {
                        labels.add(l.lexical());
                    }
                }
                List<String> types = new ArrayList<>();
                for (Map<String, Term> row : rows(scope, limits, values(self, List.of(RDF_TYPE), "l"), 20)) {
                    if (row.get("l") instanceof Term.Iri t) {
                        types.add(t.value());
                    }
                }
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("iri", iri.value());
                node.put("labels", labels);
                node.put("types", types);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("node", node);
                out.put("edges", edges);
                out.put("next", next);
                out.put("truncated", truncated);
                out.put("truncatedBy", truncated ? "TIME" : null);
                out.put("validAt", validAt.toString());
                if (at.asOf()) {
                    out.put("knownAt", knownAt.toString());      // as of a time, the answer names its pair (S14 §5); now, as before S14
                }
                out.put("queryId", queryId);
                audit.rows = edges.size();
                audit.truncated = truncated;
                audit.write("ALLOWED", reader.privileged(), reader.onBehalfOf());
                return out;
            }
        } catch (RuntimeException e) {
            throw refused(e, audit, reader);
        }
    }

    // ------------------------------------------------------------------------------------------------------------- explorer (WebGL)

    private static final Pattern LEAVES_CURSOR = Pattern.compile("o:(0|[1-9][0-9]{0,6})");
    /** All the reads of one explorer answer together may take this long; past it the answer is what was read, marked cut by TIME. */
    private static final Duration EXPLORER_BUDGET = Duration.ofSeconds(20);

    /**
     * A node and what lies within {@code hops} of it, for the WebGL explorer. Every node, edge, label, type, degree and group count is read
     * with the caller's scope, so a hidden node or neighbour is never met: not in the answer, not in a count, not in {@code truncated}. A
     * node the caller cannot see answers as one that does not exist, after the same work.
     */
    public Map<String, Object> neighbourhood(String who, String iriText, String hopsText, String limitText, CallNumber under) {
        return neighbourhood(who, iriText, hopsText, limitText, under, null, null, null);
    }

    /**
     * {@link #neighbourhood(String, String, String, String, CallNumber)} on a Shelf and at a pair of instants (S14 §4, §5): every read is
     * narrowed to the Shelf's members the reader sees at that pair, so expanding can never walk off the Shelf or out of the instant. The
     * explorer's caps are unchanged.
     */
    public Map<String, Object> neighbourhood(String who, String iriText, String hopsText, String limitText, CallNumber under, UUID shelf,
            Instant validAtGiven, Instant knownAtGiven) {
        String queryId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        AsOfScope.Pair at = AsOfScope.Pair.of(validAtGiven, knownAtGiven, now);
        Term.Iri iri = explorerIri(iriText);
        int hops = explorerInt("hops", hopsText, 1, 1, Explorer.MAX_HOPS);
        int limit = explorerInt("limit", limitText, Explorer.DEFAULT_LIMIT, 1, Explorer.MAX_LIMIT);
        Audit audit = new Audit(who, "explorer", queryId, "sha256:" + sha256("neighbourhood\n" + hops + "\n" + limit + "\n" + iri.value()),
                at.validAt(), at.knownAt());
        GraphScopes.Reader reader = null;
        try {
            reader = scopes.forReader(who, at);
            notLater(audit, "validAt", at.validAt(), now);
            notLater(audit, "knownAt", at.knownAt(), now);
            Optional<GraphScope.Rule.Subtrees> rule = explorerRule(who, reader, under, shelf, at, now, audit);
            try (AsOfScope.Permit a = asOf.permit(who, at); Permit p = permit(who, DEFAULT_TIMEOUT_MS)) {
                GraphScope scope = rule.map(r -> scope(r, who)).orElse(null);
                if (!explorerNodeThere(scope, iri, queryId, audit, reader)) {
                    return cutExplorer(iri, at, queryId, "neighbourhood");
                }
                Explorer.Neighbourhood n = neighbourhood(scope, iri, hops, limit, !at.asOf() && shelf == null);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("root", iri.value());
                out.put("nodes", nodesJson(n.nodes()));
                out.put("edges", edgesJson(n.edges()));
                List<Map<String, Object>> groups = new ArrayList<>();
                for (Explorer.Group g : n.groups()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("groupId", g.groupId());
                    m.put("parent", g.parent());
                    m.put("type", g.type());
                    m.put("count", g.count());
                    groups.add(m);
                }
                out.put("groups", groups);
                out.put("truncated", n.truncated());
                out.put("truncatedBy", n.truncatedBy());
                // a cut answer is continued by asking again with a larger limit or under a narrower node, or by expanding a node of it; no
                // cursor is given, because one would have to say how much lies beyond what was read
                out.put("next", null);
                pair(out, at);
                out.put("queryId", queryId);
                audit.rows = n.nodes().size();
                audit.truncated = n.truncated();
                audit.write("ALLOWED", reader.privileged(), reader.onBehalfOf());
                return out;
            }
        } catch (RuntimeException e) {
            throw refused(e, audit, reader);
        }
    }

    /** {@link #neighbourhood(GraphScope, Term.Iri, int, int, boolean)} of a read of now on no Shelf. */
    Explorer.Neighbourhood neighbourhood(GraphScope scope, Term.Iri iri, int hops, int limit) {
        return neighbourhood(scope, iri, hops, limit, true);
    }

    /**
     * The neighbourhood's nodes and edges. Routing (Sprint 10, §4) is decided by the request's shape alone: a neighbourhood of two or three
     * hops, "now" and on no Shelf ({@code lensMay}), may have its edges read by the Lens, which answers only while it is ready and current;
     * {@link LensReads} confirms the answer in one statement and anything else is computed here in SQL. A read as of a time, or on a Shelf
     * (S14), is always SQL: the Lens holds only now, and confirms no Shelf scope. A node the caller cannot see never gets here (it has had its
     * 404), so whether the Lens was asked tells nothing about hidden data.
     */
    Explorer.Neighbourhood neighbourhood(GraphScope scope, Term.Iri iri, int hops, int limit, boolean lensMay) {
        Explorer.Source sql = explorerSource(scope);
        // one budget for the whole answer: a fallback to SQL after a Lens attempt has what is left of it, not a fresh one
        Instant deadline = Instant.now().plus(EXPLORER_BUDGET);
        if (lensMay && hops >= 2 && lens != LensRouter.SQL_ONLY) {
            Optional<Explorer.Neighbourhood> viaLens = LensReads.run(lens, sql, ds, scope, deadline,
                    src -> new Explorer(src, deadline, Instant::now).neighbourhood(iri.value(), hops, limit));
            if (viaLens.isPresent()) {
                return viaLens.get();
            }
        }
        return new Explorer(sql, deadline, Instant::now).neighbourhood(iri.value(), hops, limit);
    }

    /** One group of a node's leaves (see {@link #neighbourhood}), a page at a time: {@code cursor} is the {@code next} of the page before. */
    public Map<String, Object> expand(String who, String iriText, String group, String cursor, String limitText, CallNumber under) {
        return expand(who, iriText, group, cursor, limitText, under, null, null, null);
    }

    /** {@link #expand(String, String, String, String, String, CallNumber)} on a Shelf and at a pair of instants (S14 §4, §5). */
    public Map<String, Object> expand(String who, String iriText, String group, String cursor, String limitText, CallNumber under, UUID shelf,
            Instant validAtGiven, Instant knownAtGiven) {
        String queryId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        AsOfScope.Pair at = AsOfScope.Pair.of(validAtGiven, knownAtGiven, now);
        Term.Iri iri = explorerIri(iriText);
        int limit = explorerInt("limit", limitText, Explorer.LEAVES_DEFAULT, 1, Explorer.LEAVES_MAX);
        if (!Explorer.wellFormed(group)) {
            throw bad("group is one the neighbourhood gave.");
        }
        int offset = 0;
        if (cursor != null && !cursor.isEmpty()) {
            var m = LEAVES_CURSOR.matcher(cursor);
            if (!m.matches()) {
                throw bad("cursor is not one this server gave.");
            }
            offset = Integer.parseInt(cursor.substring(2));
        }
        Audit audit = new Audit(who, "explorer", queryId, "sha256:" + sha256("expand\n" + group + "\n" + cursor + "\n" + limit + "\n" + iri.value()),
                at.validAt(), at.knownAt());
        GraphScopes.Reader reader = null;
        try {
            reader = scopes.forReader(who, at);
            notLater(audit, "validAt", at.validAt(), now);
            notLater(audit, "knownAt", at.knownAt(), now);
            Optional<GraphScope.Rule.Subtrees> rule = explorerRule(who, reader, under, shelf, at, now, audit);
            try (AsOfScope.Permit a = asOf.permit(who, at); Permit p = permit(who, DEFAULT_TIMEOUT_MS)) {
                GraphScope scope = rule.map(r -> scope(r, who)).orElse(null);
                if (!explorerNodeThere(scope, iri, queryId, audit, reader)) {
                    return cutExplorer(iri, at, queryId, "expand");
                }
                Explorer.Leaves l = new Explorer(explorerSource(scope), Instant.now().plus(EXPLORER_BUDGET), Instant::now).leaves(iri.value(), group, offset,
                        limit);
                if (l.count() == 0 && !l.truncated()) {
                    throw new SuciException(ErrorCode.NOT_FOUND, "there is no group " + group + " under " + iri.value());
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("root", iri.value());
                out.put("groupId", group);
                out.put("count", l.count());
                out.put("nodes", nodesJson(l.nodes()));
                out.put("edges", edgesJson(l.edges()));
                out.put("truncated", l.truncated());
                out.put("truncatedBy", l.truncatedBy());
                out.put("next", l.next());
                pair(out, at);
                out.put("queryId", queryId);
                audit.rows = l.nodes().size();
                audit.truncated = l.truncated();
                audit.write("ALLOWED", reader.privileged(), reader.onBehalfOf());
                return out;
            }
        } catch (RuntimeException e) {
            throw refused(e, audit, reader);
        }
    }

    /**
     * The explorer's rule for a read: the reader's, narrowed by {@code under} (a node they may see now, else 404) and then by the Shelf (S13's
     * selector at the read's pair; a hidden, missing or expired Shelf is the one 404, resolved whatever the reader's scope holds). A Domain KG
     * on a store with no history is refused as of an earlier known time, with one sentence.
     */
    private Optional<GraphScope.Rule.Subtrees> explorerRule(String who, GraphScopes.Reader reader, CallNumber under, UUID shelf, AsOfScope.Pair at,
            Instant now, Audit audit) {
        Optional<GraphScope.Rule.Subtrees> rule = narrow(who, reader, under, Graphs.ALL, List.of(), at.validAt(), at.knownAt());
        if (shelf != null) {
            GraphScope.Rule.Shelf selector = shelves.selector(who, reader, shelf, at.validAt(), at.knownAt());
            rule = rule.map(r -> r.narrowShelf(selector));
            audit.shelf = shelf;
        }
        notAsOfDomain(Graphs.ALL, at.knownAt(), now, EXPLORER_AS_OF_DOMAIN);
        return rule;
    }

    private static Term.Iri explorerIri(String iriText) {
        try {
            return new Term.Iri(iriText == null ? "" : iriText);
        } catch (IllegalArgumentException e) {
            throw bad("iri is an absolute IRI.");
        }
    }

    private static int explorerInt(String name, String text, int dflt, int min, int max) {
        if (text == null || text.isBlank()) {
            return dflt;
        }
        try {
            int n = Integer.parseInt(text.strip());
            if (n >= min && n <= max) {
                return n;
            }
        } catch (NumberFormatException e) {
            // falls to the same sentence
        }
        throw bad(name + " is between " + min + " and " + max + ".");
    }

    /**
     * Whether the caller may see a statement about the node; a node they may not is the same 404 as one that does not exist, and a read that
     * runs out of time is the same cut answer for both.
     */
    private boolean explorerNodeThere(GraphScope scope, Term.Iri iri, String queryId, Audit audit, GraphScopes.Reader reader) {
        QueryLimits limits = new QueryLimits(NODE_MAX_LIMIT + 1, Duration.ofMillis(DEFAULT_TIMEOUT_MS));
        boolean there;
        try {
            there = scope != null && stores.reader().ask(nodeProbe(iri), scope, limits);
        } catch (GraphException e) {
            if (!outOfTime(e)) {
                throw e;
            }
            LOG.log(System.Logger.Level.INFO, "Graph query " + queryId + " ran out of time");
            audit.truncated = true;
            audit.write("ALLOWED", reader.privileged(), reader.onBehalfOf());
            return false;
        }
        if (!there) {
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no node " + iri.value());
        }
        return true;
    }

    /**
     * Whether a node is there for the explorer's doors, as one ask. An Edition's IRI ({@code urn:dn:}, no fragment) names its graph: it is there when that
     * graph is read at this pair, never because another graph names it (a successor's {@code prov:wasRevisionOf}); a hidden Edition and a
     * missing one so run the same single-pattern ask (s14-batch graph door ruling). Any other IRI is there as subject or object of a quad in
     * scope.
     */
    private static QueryPlan nodeProbe(Term.Iri iri) {
        Expr.Const self = new Expr.Const(iri);
        Expr.Var g = new Expr.Var("g"), p1 = new Expr.Var("p"), x = new Expr.Var("x"), y = new Expr.Var("y");
        // an Edition's IRI names its graph: it is there when that graph is read at this pair, never because another graph names it
        // a node inside an Edition's graph (urn:dn:...@n#a) is no graph's name: it keeps the union
        return iri.value().startsWith("urn:dn:") && iri.value().indexOf('#') < 0
                ? new QueryPlan.Pattern(self, x, p1, y)
                : new QueryPlan.Union(new QueryPlan.Pattern(g, self, p1, x), new QueryPlan.Pattern(g, x, p1, self));
    }

    private Explorer.Source explorerSource(GraphScope scope) {
        return explorerSource(stores.reader(), scope);
    }

    /** The explorer's reads in SQL, with the caller's scope (the differential test of the Graph Lens compares with these). */
    static Explorer.Source explorerSource(com.ash.suci.graph.spi.GraphReader reader, GraphScope scope) {
        return (plan, max) -> {
            try (Solutions s = reader.select(plan, scope, new QueryLimits(max, Duration.ofMillis(DEFAULT_TIMEOUT_MS)))) {
                List<Map<String, Term>> rows = new ArrayList<>();
                while (s.hasNext()) {
                    rows.add(s.next());
                }
                return new Explorer.Rows(rows, s.truncated());
            }
        };
    }

    private static Map<String, Object> cutExplorer(Term.Iri iri, AsOfScope.Pair at, String queryId, String kind) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("root", iri.value());
        if (kind.equals("expand")) {
            out.put("count", 0);
        }
        out.put("nodes", List.of());
        out.put("edges", List.of());
        if (kind.equals("neighbourhood")) {
            out.put("groups", List.of());
        }
        out.put("truncated", true);
        out.put("truncatedBy", "TIME");
        out.put("next", null);
        pair(out, at);
        out.put("queryId", queryId);
        return out;
    }

    /** As of a time (S14 §5), an explorer answer names the pair it was read at; an answer of now is as it was before S14. */
    private static void pair(Map<String, Object> out, AsOfScope.Pair at) {
        if (at.asOf()) {
            out.put("validAt", at.validAt().toString());
            out.put("knownAt", at.knownAt().toString());
        }
    }

    private static List<Map<String, Object>> nodesJson(List<Explorer.Node> nodes) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Explorer.Node n : nodes) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("iri", n.iri());
            m.put("label", n.label());
            m.put("types", n.types());
            m.put("degreeInScope", n.degree());
            out.add(m);
        }
        return out;
    }

    private static List<Map<String, Object>> edgesJson(List<Explorer.Edge> edges) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Explorer.Edge e : edges) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("source", e.source());
            m.put("predicate", e.predicate());
            m.put("target", e.target());
            out.add(m);
        }
        return out;
    }

    /** The most Domain KGs listed; past it the list is cut and says so. */
    static final int MAX_KGS_LISTED = 1000;

    /**
     * The Domain KGs with at least one slice the reader may read now; a KG with none is not listed (nor counted). The scope's own graphs
     * are read, by their KG, not the statements in them.
     */
    public Map<String, Object> kgs(String who) {
        String queryId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        Audit audit = new Audit(who, "explorer", queryId, "sha256:" + sha256("kgs"), now, now);
        GraphScopes.Reader reader = null;
        try {
            reader = scopes.forReader(who, now, now);
            Optional<GraphScope.Rule.Subtrees> rule = reader.rule().map(r -> r.narrowTiers(Set.of(GraphTier.DOMAIN)));
            List<Map<String, Object>> out = new ArrayList<>();
            boolean truncated = false;
            if (rule.isPresent()) {
                try (Permit p = permit(who, DEFAULT_TIMEOUT_MS)) {
                    truncated = catalogKgs(scope(rule.get(), who), out, queryId);
                }
            }
            audit.rows = out.size();
            audit.truncated = truncated;
            audit.write("ALLOWED", reader.privileged(), reader.onBehalfOf());
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("kgs", out);
            answer.put("truncated", truncated);
            answer.put("truncatedBy", truncated ? (out.size() >= MAX_KGS_LISTED ? "ROWS" : "TIME") : null);
            return answer;
        } catch (RuntimeException e) {
            throw refused(e, audit, reader);
        }
    }

    private record Page(List<Map<String, Object>> edges, boolean more, boolean truncated) {
    }

    /** One page of a node's edges in one direction, in a fixed order (graph, predicate, other end), from {@code offset}. */
    private Page edges(GraphScope scope, QueryLimits limits, Expr.Const self, boolean out, long offset, int limit) {
        Expr.Var g = new Expr.Var("g"), p = new Expr.Var("p"), x = new Expr.Var("x");
        QueryPlan pattern = out ? new QueryPlan.Pattern(g, self, p, x) : new QueryPlan.Pattern(g, x, p, self);
        QueryPlan plan = new QueryPlan.Slice(new QueryPlan.Project(new QueryPlan.OrderBy(pattern, List.of(g, p, x), List.of(true, true, true)),
                List.of("g", "p", "x")), offset, limit + 1L);
        List<Map<String, Object>> edges = new ArrayList<>();
        boolean more = false, truncated;
        try (Solutions s = stores.reader().select(plan, scope, limits)) {
            while (s.hasNext()) {
                Map<String, Term> row = s.next();
                if (edges.size() == limit) {
                    more = true;
                    break;
                }
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("dir", out ? "out" : "in");
                e.put("predicate", ((Term.Iri) row.get("p")).value());
                e.put("other", GraphJson.term(row.get("x")));
                e.put("graph", ((Term.Iri) row.get("g")).value());
                edges.add(e);
            }
            truncated = s.truncated() && !more;
        }
        return new Page(edges, more, truncated);
    }

    /** The distinct objects of the node under any of {@code predicates}, in order. */
    private static QueryPlan values(Expr.Const self, List<String> predicates, String var) {
        Expr.Var g = new Expr.Var("g"), v = new Expr.Var(var);
        QueryPlan any = null;
        for (String p : predicates) {
            QueryPlan one = new QueryPlan.Pattern(g, self, new Expr.Const(new Term.Iri(p)), v);
            any = any == null ? one : new QueryPlan.Union(any, one);
        }
        return new QueryPlan.Distinct(new QueryPlan.Project(new QueryPlan.OrderBy(any, List.of(v), List.of(true)), List.of(var)));
    }

    private List<Map<String, Term>> rows(GraphScope scope, QueryLimits limits, QueryPlan plan, int max) {
        List<Map<String, Term>> out = new ArrayList<>();
        try (Solutions s = stores.reader().select(new QueryPlan.Slice(plan, 0, max), scope, limits)) {
            while (s.hasNext() && out.size() < max) {
                out.add(s.next());
            }
        }
        return out;
    }

    /** Fills {@code out} with the current KGs that own a graph of the scope; true when it was cut (by count or by time). */
    private boolean catalogKgs(GraphScope scope, List<Map<String, Object>> out, String queryId) {
        String sql = "WITH scope AS MATERIALIZED (" + ScopeSql.cte(scope, false) + "), mine AS (SELECT DISTINCT g.kg_id FROM rdf_graphs g "
                + "WHERE g.graph_id IN (SELECT graph_id FROM scope) AND g.kg_id IS NOT NULL) "
                + "SELECT k.slug, k.iri, k.display_name, n.call_number, ARRAY(SELECT r.ontology_iri FROM domain_routes r WHERE r.kg_id = k.kg_id "
                + "AND r.tx_to IS NULL AND " + boundInScope(scope) + " ORDER BY r.ontology_iri) FROM domain_kgs k JOIN mine m ON m.kg_id = k.kg_id "
                + "JOIN library_nodes n ON n.node_id = k.node_id WHERE k.tx_to IS NULL ORDER BY k.slug LIMIT " + (MAX_KGS_LISTED + 1);
        try (Connection c = ds.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET TRANSACTION READ ONLY");
                st.execute("SET LOCAL statement_timeout = " + DEFAULT_TIMEOUT_MS);
                try (ResultSet rs = st.executeQuery(sql)) {
                    while (rs.next()) {
                        if (out.size() == MAX_KGS_LISTED) {
                            return true;
                        }
                        Map<String, Object> kg = new LinkedHashMap<>();
                        kg.put("slug", rs.getString(1));
                        kg.put("iri", rs.getString(2));
                        kg.put("displayName", rs.getString(3));
                        kg.put("node", rs.getString(4));
                        kg.put("routes", List.of((String[]) rs.getArray(5).getArray()));
                        out.add(kg);
                    }
                }
                return false;
            } catch (SQLException e) {
                if (!outOfTime(e)) {
                    throw e;
                }
                LOG.log(System.Logger.Level.INFO, "Graph query " + queryId + " ran out of time");
                out.clear();                                      // a list cut by time is not a prefix of anything: none, and cut
                return true;
            } finally {
                c.rollback();
                c.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the Domain KGs could not be read", e);
        }
    }

    /**
     * Route {@code r} names an ontology bound now where the reader may read: at a node of an allowed subtree, or above one (bindings add
     * up down the tree), and not inside a denied one. A route to an ontology bound only elsewhere is not listed: its IRI would say what is
     * bound at nodes the reader cannot see.
     */
    private static String boundInScope(GraphScope scope) {
        if (!(scope.rule() instanceof GraphScope.Rule.Subtrees s) || s.allowed().isEmpty()) {
            return "false";
        }
        StringBuilder where = new StringBuilder("EXISTS (SELECT 1 FROM ontology_bindings ob JOIN library_nodes bn ON bn.node_id = ob.node_id "
                + "WHERE ob.ontology_iri = r.ontology_iri AND ob.tx_to IS NULL AND ob.valid_from <= now() AND (ob.valid_to IS NULL OR ob.valid_to > now()) AND (");
        List<String> allowed = new ArrayList<>();
        for (CallNumber a : s.allowed()) {
            String path = ScopeSql.quote(a.ltree()) + "::ltree";
            allowed.add("bn.ltree_path <@ " + path + " OR bn.ltree_path @> " + path);
        }
        where.append(String.join(" OR ", allowed)).append(")");
        for (CallNumber d : s.denied()) {
            where.append(" AND NOT bn.ltree_path <@ ").append(ScopeSql.quote(d.ltree())).append("::ltree");
        }
        return where.append(")").toString();
    }

    /** The answer for a node whose existence was not settled in time: nothing about it, cut by time. */
    private static Map<String, Object> cutNode(Term.Iri iri, Instant validAt, Instant knownAt, String queryId) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("iri", iri.value());
        node.put("labels", List.of());
        node.put("types", List.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("node", node);
        out.put("edges", List.of());
        out.put("next", null);
        out.put("truncated", true);
        out.put("truncatedBy", "TIME");
        out.put("validAt", validAt.toString());
        if (knownAt != null) {
            out.put("knownAt", knownAt.toString());
        }
        out.put("queryId", queryId);
        return out;
    }

    /** PostgreSQL stopped the statement at the reader's time limit (57014) or a resource limit (53400): a cut answer, not a failure. */
    static boolean outOfTime(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException q && ("57014".equals(q.getSQLState()) || "53400".equals(q.getSQLState()))) {
                return true;
            }
        }
        return false;
    }

    /** How many of the rows fit an answer of at most {@code maxChars} characters as JSON. */
    private static int fitting(List<String> vars, List<Map<String, Object>> bindings, String by, Instant validAt, Instant knownAt, String queryId,
            int maxChars) {
        java.util.function.IntPredicate fits = n -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("head", Map.of("vars", vars));
            out.put("results", Map.of("bindings", bindings.subList(0, n)));
            out.put("truncated", true);
            out.put("truncatedBy", n < bindings.size() ? "ROWS" : by);
            out.put("validAt", validAt.toString());
            out.put("knownAt", knownAt.toString());
            out.put("queryId", queryId);
            try {
                return JSON.writeValueAsString(out).length() <= maxChars;
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        };
        if (fits.test(bindings.size())) {
            return bindings.size();
        }
        int lo = 0, hi = bindings.size();
        while (lo < hi) {                                         // the most rows that fit
            int mid = (lo + hi + 1) >>> 1;
            if (fits.test(mid)) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return lo;
    }

    // ------------------------------------------------------------------------------------------------------------------------- scope

    /**
     * The reader's rule narrowed by {@code under} (a node they may see; otherwise 404, as a node that does not exist), {@code graphs} and
     * {@code kgs}. Narrowing never adds: each is one more condition beside the card.
     */
    private Optional<GraphScope.Rule.Subtrees> narrow(String who, GraphScopes.Reader reader, CallNumber under, Graphs graphs, List<String> kgs,
            Instant validAt, Instant knownAt) {
        if (under != null) {
            // an agent sees a node only where the people behind it do too, as it reads only what they may. Every check runs, whatever the
            // first one says, so a hidden node and a missing one cost the same
            boolean seen = visible(who, under);
            for (String b : reader.behind()) {
                seen &= visible(b, under);
            }
            seen &= !reader.blocked();
            if (!seen) {
                throw new SuciException(ErrorCode.NOT_FOUND, "there is no node " + under);
            }
        }
        Optional<GraphScope.Rule.Subtrees> rule = reader.rule();
        if (rule.isEmpty()) {
            return rule;
        }
        GraphScope.Rule.Subtrees s = rule.get();
        if (under != null) {
            SubtreeScope narrowed = new SubtreeScope(s.allowed(), s.denied()).under(under);
            if (narrowed.allowed().isEmpty()) {
                return Optional.empty();
            }
            s = new GraphScope.Rule.Subtrees(narrowed.allowed(), narrowed.denied(), validAt, knownAt, s.tiers(), s.kgs());
        }
        boolean naming = kgs != null && !kgs.isEmpty();
        s = switch (graphs == null ? (naming ? Graphs.DOMAIN : Graphs.ALL) : graphs) {
            case EDITIONS -> s.narrowTiers(EnumSet.of(GraphTier.EDITION));
            case DOMAIN -> s.narrowTiers(EnumSet.of(GraphTier.DOMAIN));
            case ALL -> s;
        };
        if (kgs != null && !kgs.isEmpty()) {
            Set<Term.Iri> named = new LinkedHashSet<>();
            for (String slug : kgs) {
                named.add(new Term.Iri("urn:kg:" + slug));
            }
            s = s.narrowKgs(named);
        }
        return Optional.of(s);
    }

    /**
     * A store outside the catalogue's transaction with no history of its own (Sprint 12, the SPARQL plugin) holds Domain KG graphs only as
     * they are now, so an as-of read of them is refused, never answered from today's statements. Edition graphs never change, so they are
     * read as of any time through the scope. The refusal is the same for every reader, whatever their scope admits, so it says nothing
     * about hidden graphs; it is asked after the scope and the Shelf selector, so a hidden node or Shelf still answers its 404 first.
     */
    private void notAsOfDomain(Graphs graphs, Instant knownAt, Instant now, String sentence) {
        if (graphs == Graphs.EDITIONS || !knownAt.isBefore(now)) {
            return;
        }
        GraphCapabilities caps = stores.capabilities();
        if (!caps.sameTransactionAsCatalog() && !caps.history()) {
            throw bad(sentence);
        }
    }

    static final String AS_OF_DOMAIN = "This graph store cannot read Domain KG graphs as they were known earlier; ask with graphs=editions, or without knownAt.";
    static final String EXPLORER_AS_OF_DOMAIN = "This graph store cannot read Domain KG graphs as they were known earlier; ask without knownAt.";

    private boolean visible(String who, CallNumber node) {
        boolean exists = stacks.exists(node);                   // an index probe: no counts, so a hidden node costs what a missing one does
        boolean reached = stacks.reachable(who, List.of(node)).contains(node);
        return exists && (reached || authority.standIn(who));
    }

    private static GraphScope scope(GraphScope.Rule.Subtrees rule, String who) {
        return new GraphScope(rule, rule.validAt(), who, null);
    }

    // ------------------------------------------------------------------------------------------------------------------------ checking

    /** Parses SPARQL; a parse error says where, never echoing the text. */
    static SparqlParser.Parsed parse(String query) {
        SparqlParser.Parsed parsed;
        try {
            parsed = SparqlParser.parse(query);
        } catch (GraphException e) {
            if (e.kind() == GraphException.Kind.INVALID) {
                if (e.getCause() instanceof QueryParseException q && q.getLine() > 0) {
                    throw bad("The query does not parse at line " + q.getLine() + ", column " + q.getColumn() + ".");
                }
                throw bad("The query does not parse.");
            }
            throw bad(e.getMessage());
        } catch (RuntimeException e) {
            throw bad("The query does not parse.");
        }
        try {
            // what the store refuses for the plan's shape alone, before anything runs: the same for every reader and state of the data
            SqlCompiler.check(parsed.plan());
        } catch (GraphException e) {
            throw bad(e.getMessage());
        }
        return parsed;
    }

    /** Refuses a plan of more than {@link #MAX_PATTERNS} patterns or {@link #MAX_VALUES_ROWS} VALUES rows before anything runs. */
    static void caps(QueryPlan plan) {
        int[] n = new int[2];
        count(plan, n);
        if (n[0] > MAX_PATTERNS) {
            throw bad("A query may have at most " + MAX_PATTERNS + " triple patterns.");
        }
        if (n[1] > MAX_VALUES_ROWS) {
            throw bad("A query may have at most " + MAX_VALUES_ROWS + " VALUES rows.");
        }
    }

    private static void count(QueryPlan p, int[] n) {
        switch (p) {
            case QueryPlan.Pattern x -> n[0]++;
            case QueryPlan.PathPattern x -> n[0]++;
            case QueryPlan.Join j -> {
                count(j.left(), n);
                count(j.right(), n);
            }
            case QueryPlan.LeftJoin l -> {
                count(l.left(), n);
                count(l.right(), n);
                count(l.filter(), n);
            }
            case QueryPlan.Union u -> {
                count(u.left(), n);
                count(u.right(), n);
            }
            case QueryPlan.Minus m -> {
                count(m.left(), n);
                count(m.right(), n);
            }
            case QueryPlan.Filter f -> {
                count(f.condition(), n);
                count(f.input(), n);
            }
            case QueryPlan.Extend e -> {
                count(e.expr(), n);
                count(e.input(), n);
            }
            case QueryPlan.Values v -> n[1] += v.rows().size();
            case QueryPlan.Group g -> {
                count(g.input(), n);
                g.aggregates().values().forEach(a -> count(a, n));
            }
            case QueryPlan.Project x -> count(x.input(), n);
            case QueryPlan.Distinct d -> count(d.input(), n);
            case QueryPlan.OrderBy o -> {
                o.keys().forEach(k -> count(k, n));
                count(o.input(), n);
            }
            case QueryPlan.Slice s -> count(s.input(), n);
        }
    }

    private static void count(Expr e, int[] n) {
        switch (e) {
            case null -> { }
            case Expr.Var v -> { }
            case Expr.Const c -> { }
            case Expr.Call c -> c.args().forEach(a -> count(a, n));
            case Expr.Exists x -> count(x.pattern(), n);
        }
    }

    /** The answer's variables, as the query projects them. */
    static List<String> projected(QueryPlan p) {
        return switch (p) {
            case QueryPlan.Project x -> x.vars();
            case QueryPlan.Distinct d -> projected(d.input());
            case QueryPlan.Slice s -> projected(s.input());
            case QueryPlan.OrderBy o -> projected(o.input());
            default -> List.of();
        };
    }

    private static Map<String, Object> binding(List<String> vars, Map<String, Term> row) {
        Map<String, Object> b = new LinkedHashMap<>();
        for (String v : vars) {
            Term t = row.get(v);
            if (t != null) {
                b.put(v, GraphJson.term(t));
            }
        }
        return b;
    }

    // ------------------------------------------------------------------------------------------------------------------- concurrency

    /** A query's place: one of the principal's two, and one of the node's; given back when closed. */
    private final class Permit implements AutoCloseable {
        private final String who;

        Permit(String who) {
            this.who = who;
        }

        @Override
        public void close() {
            nodePermits.release();
            running.computeIfPresent(who, (k, n) -> n.decrementAndGet() <= 0 ? null : n);
        }
    }

    private Permit permit(String who, int waitMs) {
        AtomicInteger[] mine = new AtomicInteger[1];
        running.compute(who, (k, n) -> {
            AtomicInteger c = n == null ? new AtomicInteger() : n;
            mine[0] = c.get() < PER_PRINCIPAL ? c : null;
            if (mine[0] != null) {
                c.incrementAndGet();
            }
            return c;
        });
        if (mine[0] == null) {
            running.computeIfPresent(who, (k, n) -> n.get() <= 0 ? null : n);
            throw new GraphQueryException(ErrorCode.TOO_MANY, "You already have " + PER_PRINCIPAL + " graph queries running; wait for one to finish.", null);
        }
        boolean got;
        try {
            got = nodePermits.tryAcquire(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            got = false;
        }
        if (!got) {
            running.computeIfPresent(who, (k, n) -> n.decrementAndGet() <= 0 ? null : n);
            throw new SuciException(ErrorCode.UNAVAILABLE, "The graph is answering as many queries as it can; try again shortly.");
        }
        return new Permit(who);
    }

    // -------------------------------------------------------------------------------------------------------------------------- errors

    /** The refusal to send, after auditing it: refusals of the caller's own making pass as they are; anything else becomes the fixed sentence. */
    private RuntimeException refused(RuntimeException e, Audit audit, GraphScopes.Reader reader) {
        String onBehalfOf = reader == null ? null : reader.onBehalfOf();
        boolean privileged = reader != null && reader.privileged();
        try {
            if (e instanceof GraphQueryException g) {
                audit.write(g.errorCode() == ErrorCode.TOO_MANY ? "DENIED" : "FAILED", privileged, onBehalfOf);
                return g;
            }
            if (e instanceof SuciException s) {
                boolean denied = audit.denied || s.errorCode() == ErrorCode.NOT_FOUND || s.errorCode() == ErrorCode.FORBIDDEN
                        || s.errorCode() == ErrorCode.TOO_MANY;
                audit.write(denied ? "DENIED" : "FAILED", privileged, onBehalfOf);
                return s;
            }
            if (e instanceof GraphException g && g.kind() == GraphException.Kind.UNSUPPORTED) {
                // what the compiler cannot do with the plan's shape: the same for every reader and every state of the data. Anything else
                // raised while running (a term the dictionary no longer has, say) is the fixed sentence below
                audit.write("FAILED", privileged, onBehalfOf);
                return bad(g.getMessage());
            }
            LOG.log(System.Logger.Level.ERROR, "Graph query " + audit.queryId + " failed", e);
            audit.write("FAILED", privileged, onBehalfOf);
        } catch (RuntimeException auditFailed) {
            LOG.log(System.Logger.Level.ERROR, "Graph query " + audit.queryId + " could not be audited", auditFailed);
        }
        return new GraphQueryException(ErrorCode.FAILED, FAILED, audit.queryId);
    }

    static SuciException bad(String sentence) {
        return new SuciException(ErrorCode.BAD_REQUEST, sentence);
    }

    // --------------------------------------------------------------------------------------------------------------------------- input

    /** A time given as ISO-8601 (an instant, a date-time with an offset, or a date: its start, UTC); null when not given. */
    public static Instant instant(String name, String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String t = text.strip();
        try {
            return Instant.parse(t);
        } catch (DateTimeParseException e1) {
            try {
                return OffsetDateTime.parse(t).toInstant();
            } catch (DateTimeParseException e2) {
                try {
                    return LocalDate.parse(t).atStartOfDay(ZoneOffset.UTC).toInstant();
                } catch (DateTimeParseException e3) {
                    throw bad(name + " is an ISO-8601 time, such as 2026-03-31T00:00:00Z.");
                }
            }
        }
    }

    /** A Call Number, or null when not given. */
    public static CallNumber callNumber(String name, String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return CallNumber.parse(text.strip());
        } catch (IllegalArgumentException e) {
            throw bad(name + " is a Call Number, such as ou=Risk,o=Bank.");
        }
    }

    /** Domain KG slugs, checked for their form only: naming a KG that does not exist narrows to nothing, as a hidden one does. */
    public static List<String> slugs(List<String> given) {
        if (given == null || given.isEmpty()) {
            return List.of();
        }
        if (given.size() > MAX_KGS) {
            throw bad("kg names at most " + MAX_KGS + " Domain KGs.");
        }
        for (String s : given) {
            if (s == null || !SLUG.matcher(s).matches()) {
                throw bad("kg names Domain KGs by their slugs, such as risk.");
            }
        }
        return List.copyOf(new LinkedHashSet<>(given));
    }

    private static void notLater(Audit audit, String name, Instant given, Instant now) {
        if (given.isAfter(now)) {
            // a reader sees the Editions already in effect; asking as of a later time would show those that are not yet
            audit.denied = true;
            throw bad(name + " may not be later than now.");
        }
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // --------------------------------------------------------------------------------------------------------------------------- audit

    /** One audit line in the making: never the query's text, only its hash. */
    private final class Audit {
        final String who, via, queryId, target;
        final Instant validAt, knownAt;
        long rows;
        boolean truncated;
        /** The Shelf the query read, once resolved (S13 Tier C). */
        UUID shelf;
        /** A refusal of what the reader may not ask (a time to come), audited DENIED although it answers 400. */
        boolean denied;

        Audit(String who, String via, String queryId, String target, Instant validAt, Instant knownAt) {
            this.who = who;
            this.via = via;
            this.queryId = queryId;
            this.target = target;
            this.validAt = validAt;
            this.knownAt = knownAt;
        }

        void write(String outcome, boolean privileged, String onBehalfOf) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("via", via);
            detail.put("queryId", queryId);
            detail.put("validAt", validAt.toString());
            detail.put("knownAt", knownAt.toString());
            detail.put("rows", rows);
            detail.put("truncated", truncated);
            if (shelf != null) {
                detail.put("shelf", shelf.toString());
            }
            try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, on_behalf_of, "
                    + "action, target, outcome, detail, privileged, node_id) VALUES (?, ?, 'graph.query', ?, ?, ?::jsonb, ?, ?)")) {
                ps.setString(1, who);
                ps.setString(2, onBehalfOf);
                ps.setString(3, target);
                ps.setString(4, outcome);
                ps.setString(5, JSON.writeValueAsString(com.ash.suci.persistence.PgAudit.marked(c, who, outcome, detail)));
                ps.setBoolean(6, privileged);
                ps.setString(7, nodeId);
                ps.executeUpdate();
            } catch (SQLException | com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("the audit log refused a line: " + e.getMessage(), e);
            }
        }
    }
}
