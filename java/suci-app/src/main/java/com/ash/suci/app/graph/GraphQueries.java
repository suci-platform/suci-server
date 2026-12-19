// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Authority;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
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
 * <li><b>Scope.</b> The reader's Library Card, narrowed (never widened) by {@code under}, {@code graphs} and {@code kg}. A hidden node
 * and one that does not exist give the same 404; an empty scope answers with no rows.</li>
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

        public static Graphs parse(String s) {
            if (s == null) {
                return ALL;
            }
            return switch (s) {
                case "editions" -> EDITIONS;
                case "domain" -> DOMAIN;
                case "all" -> ALL;
                default -> throw bad("graphs is editions, domain or all.");
            };
        }
    }

    /** One SPARQL query, its bounds already checked by whoever read it. {@code via}: rest or mcp. */
    public record Request(String query, Instant validAt, Instant knownAt, CallNumber under, Graphs graphs, List<String> kgs, int limit,
            int timeoutMs, String via) {
    }

    private final GraphStores stores;
    private final GraphScopes scopes;
    private final PgStacks stacks;
    private final Authority authority;
    private final DataSource ds;
    private final String nodeId;
    private final Semaphore nodePermits;
    private final ConcurrentHashMap<String, AtomicInteger> running = new ConcurrentHashMap<>();

    public GraphQueries(GraphStores stores, GraphScopes scopes, PgStacks stacks, Authority authority, DataSource ds, SuciConfig config,
            @Value("${suci.graph.query.node-concurrency:16}") int nodeConcurrency) {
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
        Instant validAt = notLater("validAt", req.validAt(), now);
        Instant knownAt = notLater("knownAt", req.knownAt(), now);
        Audit audit = new Audit(who, req.via(), queryId, "sha256:" + sha256(req.query()), validAt, knownAt);
        GraphScopes.Reader reader = null;
        try {
            reader = scopes.forReader(who, validAt, knownAt);      // first, so even a refusal is audited with the agent's human
            SparqlParser.Parsed parsed = parse(req.query());
            caps(parsed.plan());
            Optional<GraphScope.Rule.Subtrees> rule = narrow(who, reader, req.under(), req.graphs(), req.kgs(), validAt, knownAt);
            Map<String, Object> out = new LinkedHashMap<>();
            try (Permit p = permit(who, req.timeoutMs())) {
                QueryLimits limits = new QueryLimits(req.limit(), Duration.ofMillis(req.timeoutMs()));
                if (parsed.form() == SparqlParser.Form.ASK) {
                    boolean yes = rule.isPresent() && stores.reader().ask(parsed.plan(), scope(rule.get(), who), limits);
                    out.put("head", Map.of());
                    out.put("boolean", yes);
                    out.put("truncated", false);
                    out.put("truncatedBy", null);
                    audit.rows = yes ? 1 : 0;
                } else {
                    List<String> vars = projected(parsed.plan());
                    List<Map<String, Object>> bindings = new ArrayList<>();
                    boolean truncated = false;
                    if (rule.isPresent()) {
                        try (Solutions s = stores.reader().select(parsed.plan(), scope(rule.get(), who), limits)) {
                            while (s.hasNext()) {
                                bindings.add(binding(vars, s.next()));
                            }
                            truncated = s.truncated();
                        }
                    }
                    out.put("head", Map.of("vars", vars));
                    out.put("results", Map.of("bindings", bindings));
                    out.put("truncated", truncated);
                    // the reader stops at the row limit or at the time limit; fewer rows than the limit means it was the time
                    out.put("truncatedBy", truncated ? (bindings.size() >= req.limit() ? "ROWS" : "TIME") : null);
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
        }
    }

    // ----------------------------------------------------------------------------------------------------------------------- explorer

    /**
     * A node of the graph and its edges, a page at a time: out-edges first, then in-edges ({@code dir=both}). A node with no statement the
     * reader may see answers 404, as one that does not exist.
     */
    public Map<String, Object> node(String who, String iriText, String dir, Instant validAtGiven, CallNumber under, int limit, String cursor) {
        String queryId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        Instant validAt = notLater("validAt", validAtGiven, now);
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
        Audit audit = new Audit(who, "explorer", queryId, "sha256:" + sha256("node\n" + dir + "\n" + iri.value() + "\n" + cursor), validAt, now);
        GraphScopes.Reader reader = null;
        try {
            reader = scopes.forReader(who, validAt, now);
            Optional<GraphScope.Rule.Subtrees> rule = narrow(who, reader, under, Graphs.ALL, List.of(), validAt, now);
            try (Permit p = permit(who, DEFAULT_TIMEOUT_MS)) {
                QueryLimits limits = new QueryLimits(NODE_MAX_LIMIT + 1, Duration.ofMillis(DEFAULT_TIMEOUT_MS));
                GraphScope scope = rule.map(r -> scope(r, who)).orElse(null);
                Expr.Const self = new Expr.Const(iri);
                Expr.Var g = new Expr.Var("g"), p1 = new Expr.Var("p"), x = new Expr.Var("x");
                if (scope == null || !stores.reader().ask(new QueryPlan.Union(new QueryPlan.Pattern(g, self, p1, x),
                        new QueryPlan.Pattern(g, x, p1, self)), scope, limits)) {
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
                out.put("validAt", validAt.toString());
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

    /** The Domain KGs with at least one slice the reader may read now; a KG with none is not listed (nor counted). */
    public Map<String, Object> kgs(String who) {
        String queryId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        Audit audit = new Audit(who, "explorer", queryId, "sha256:" + sha256("kgs"), now, now);
        GraphScopes.Reader reader = null;
        try {
            reader = scopes.forReader(who, now, now);
            Optional<GraphScope.Rule.Subtrees> rule = reader.rule().map(r -> r.narrowTiers(Set.of(GraphTier.DOMAIN)));
            List<Map<String, Object>> out = new ArrayList<>();
            if (rule.isPresent()) {
                Set<String> graphs = new LinkedHashSet<>();
                try (Permit p = permit(who, DEFAULT_TIMEOUT_MS)) {
                    Expr.Var g = new Expr.Var("g");
                    QueryPlan plan = new QueryPlan.Distinct(new QueryPlan.Project(new QueryPlan.Pattern(g, new Expr.Var("s"), new Expr.Var("p"),
                            new Expr.Var("o")), List.of("g")));
                    try (Solutions s = stores.reader().select(plan, scope(rule.get(), who), new QueryLimits(100_000,
                            Duration.ofMillis(DEFAULT_TIMEOUT_MS)))) {
                        while (s.hasNext()) {
                            if (s.next().get("g") instanceof Term.Iri i) {
                                graphs.add(i.value());
                            }
                        }
                    }
                }
                for (Map<String, Object> kg : catalogKgs()) {
                    String iri = (String) kg.get("iri");
                    if (graphs.stream().anyMatch(x -> x.equals(iri) || x.startsWith(iri + "/"))) {
                        out.add(kg);
                    }
                }
            }
            audit.rows = out.size();
            audit.write("ALLOWED", reader.privileged(), reader.onBehalfOf());
            return Map.of("kgs", out);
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

    private List<Map<String, Object>> catalogKgs() {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT k.slug, k.iri, k.display_name, n.call_number, "
                + "ARRAY(SELECT r.ontology_iri FROM domain_routes r WHERE r.kg_id = k.kg_id AND r.tx_to IS NULL ORDER BY r.ontology_iri) "
                + "FROM domain_kgs k JOIN library_nodes n ON n.node_id = k.node_id WHERE k.tx_to IS NULL ORDER BY k.slug");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> kg = new LinkedHashMap<>();
                kg.put("slug", rs.getString(1));
                kg.put("iri", rs.getString(2));
                kg.put("displayName", rs.getString(3));
                kg.put("node", rs.getString(4));
                kg.put("routes", List.of((String[]) rs.getArray(5).getArray()));
                out.add(kg);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the Domain KGs could not be read: " + e.getMessage(), e);
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------------------- scope

    /**
     * The reader's rule narrowed by {@code under} (a node they may see; otherwise 404, as a node that does not exist), {@code graphs} and
     * {@code kgs}. Narrowing never adds: each is one more condition beside the card.
     */
    private Optional<GraphScope.Rule.Subtrees> narrow(String who, GraphScopes.Reader reader, CallNumber under, Graphs graphs, List<String> kgs,
            Instant validAt, Instant knownAt) {
        // an agent sees a node only where the people behind it do too, as it reads only what they may
        if (under != null && (!visible(who, under) || reader.behind().stream().anyMatch(b -> !visible(b, under)))) {
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no node " + under);
        }
        Optional<GraphScope.Rule.Subtrees> rule = reader.rule();
        if (rule.isEmpty()) {
            return rule;
        }
        GraphScope.Rule.Subtrees s = rule.get();
        if (under != null) {
            GraphScopes.Scope narrowed = GraphScopes.under(new GraphScopes.Scope(s.allowed(), s.denied()), under);
            if (narrowed.allowed().isEmpty()) {
                return Optional.empty();
            }
            s = new GraphScope.Rule.Subtrees(narrowed.allowed(), narrowed.denied(), validAt, knownAt, s.tiers(), s.kgs());
        }
        s = switch (graphs) {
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

    private boolean visible(String who, CallNumber node) {
        if (stacks.node(node).isEmpty()) {
            return false;
        }
        return authority.standIn(who) || stacks.reachable(who, List.of(node)).contains(node);
    }

    private static GraphScope scope(GraphScope.Rule.Subtrees rule, String who) {
        return new GraphScope(rule, rule.validAt(), who, null);
    }

    // ------------------------------------------------------------------------------------------------------------------------ checking

    /** Parses SPARQL; a parse error says where, never echoing the text. */
    static SparqlParser.Parsed parse(String query) {
        try {
            return SparqlParser.parse(query);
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
            throw new GraphQueryException(429, "SUC-1029", "You already have " + PER_PRINCIPAL + " graph queries running; wait for one to finish.", null);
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
        if (e instanceof GraphQueryException g) {
            audit.write(g.status() == 429 ? "DENIED" : "FAILED", false, onBehalfOf);
            return g;
        }
        if (e instanceof SuciException s) {
            audit.write(s.errorCode() == ErrorCode.NOT_FOUND || s.errorCode() == ErrorCode.FORBIDDEN ? "DENIED" : "FAILED", false, onBehalfOf);
            return s;
        }
        if (e instanceof GraphException g && (g.kind() == GraphException.Kind.UNSUPPORTED || g.kind() == GraphException.Kind.INVALID)) {
            // what the plan asks for and the store cannot do: the same for every reader and every state of the data
            audit.write("FAILED", false, onBehalfOf);
            return bad(g.getMessage());
        }
        LOG.log(System.Logger.Level.ERROR, "Graph query " + audit.queryId + " failed", e);
        audit.write("FAILED", false, onBehalfOf);
        return new GraphQueryException(500, "SUC-5000", FAILED, audit.queryId);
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

    private static Instant notLater(String name, Instant given, Instant now) {
        if (given == null) {
            return now;
        }
        if (given.isAfter(now)) {
            // a reader sees the Editions already in effect; asking as of a later time would show those that are not yet
            throw bad(name + " may not be later than now.");
        }
        return given;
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
            try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, on_behalf_of, "
                    + "action, target, outcome, detail, privileged, node_id) VALUES (?, ?, 'graph.query', ?, ?, ?::jsonb, ?, ?)")) {
                ps.setString(1, who);
                ps.setString(2, onBehalfOf);
                ps.setString(3, target);
                ps.setString(4, outcome);
                ps.setString(5, JSON.writeValueAsString(detail));
                ps.setBoolean(6, privileged);
                ps.setString(7, nodeId);
                ps.executeUpdate();
            } catch (SQLException | com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("the audit log refused a line: " + e.getMessage(), e);
            }
        }
    }
}
