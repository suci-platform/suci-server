// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.graph.GraphScopes;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgStacks;
import com.ash.suci.persistence.PgVectors;
import com.ash.suci.query.Fuser;
import com.ash.suci.query.lexical.Analyzer;
import com.ash.suci.query.lexical.Bm25;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * Search in what one person or agent may read (Sprint 11), the same for the API and MCP. The answer never says what else exists: no totals and no
 * scores, and {@code truncated} says only that more of what the caller may read matched. Searching as of a time gives what the caller, with
 * today's Library Card, would have found then. The audit log has the query's SHA-256 only.
 * Words, meaning and concepts are ranked apart and fused ({@link Fuser}); without the embedding worker, the other two answer.
 */
@Component
public class LibrarySearch {

    static final int MAX_QUERY = 1000, MAX_TERMS = 32, DEFAULT_LIMIT = 10, DEFAULT_PER_EDITION = 3, MAX_PER_EDITION = 5;
    public static final int MAX_LIMIT = 50;
    static final String WORDS = "lexical", MEANING = "vector", CONCEPTS = "graph";
    /** In the order their lists are fused. */
    static final List<String> MODES = List.of(WORDS, MEANING, CONCEPTS);
    static final int SNIPPET = 320, AT_ONCE = 4;
    private static final Set<String> FIELDS = Set.of("query", "under", "validAt", "knownAt", "limit", "perEdition", "modes");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(LibrarySearch.class);

    private final Map<String, Integer> running = new ConcurrentHashMap<>();
    private final GraphScopes scopes;
    private final PgStacks stacks;
    private final Authority authority;
    private final EditionKeys keys;
    private final QueryVectors vectors;
    private final QueryConcepts concepts;
    private final DataSource ds;
    private final String nodeId;
    /** How long the graph may take ({@code suci.search.concept-wait-millis}); a reader is waiting. */
    private final int conceptWait;

    public LibrarySearch(GraphScopes scopes, PgStacks stacks, Authority authority, EditionKeys keys, QueryVectors vectors, QueryConcepts concepts, DataSource ds,
            SuciConfig config, @org.springframework.beans.factory.annotation.Value("${suci.search.concept-wait-millis:150}") int conceptWait) {
        if (conceptWait < 10 || conceptWait > 5_000) {
            throw new IllegalArgumentException("suci.search.concept-wait-millis must be between 10 and 5000: " + conceptWait);
        }
        this.conceptWait = conceptWait;
        this.scopes = scopes;
        this.stacks = stacks;
        this.authority = authority;
        this.keys = keys;
        this.vectors = vectors;
        this.concepts = concepts;
        this.ds = ds;
        this.nodeId = config.node().id();
    }

    /** @param via how it was asked, for the audit log ({@code API}, {@code MCP}) */
    public Map<String, Object> search(String who, JsonNode body, String via) {
        check(body);
        String query = text(body, "query");
        if (query == null || query.isBlank() || query.length() > MAX_QUERY) {
            throw bad("query is a text of up to " + MAX_QUERY + " characters.");
        }
        Map<String, Set<String>> terms = new HashMap<>();
        terms.put(Analyzer.OTHER, new TreeSet<>(Analyzer.of(Analyzer.OTHER).terms(query)));
        Analyzer.LANGUAGES.forEach(l -> terms.put(l, new TreeSet<>(Analyzer.of(l).terms(query))));
        int words = terms.get(Analyzer.OTHER).size();
        if (words == 0 || words > MAX_TERMS) {
            throw bad("A query has from 1 to " + MAX_TERMS + " different words.");
        }
        Instant now = Instant.now();
        Instant validAt = instant(body, "validAt"), knownAt = instant(body, "knownAt");
        boolean asOf = validAt != null || knownAt != null;
        Instant valid = validAt == null ? now : validAt, known = knownAt == null ? now : knownAt;
        if (valid.isAfter(now) || known.isAfter(now)) {
            throw bad((valid.isAfter(now) ? "validAt" : "knownAt") + " may not be later than now.");
        }
        int limit = integer(body, "limit", DEFAULT_LIMIT, MAX_LIMIT), perEdition = integer(body, "perEdition", DEFAULT_PER_EDITION, MAX_PER_EDITION);
        Set<String> modes = modes(body);
        String underText = text(body, "under");
        CallNumber under = null;
        if (underText != null) {
            try {
                under = CallNumber.parse(underText.strip());
            } catch (RuntimeException e) {
                throw bad("under is a Call Number, such as ou=Risk,o=Bank.");
            }
        }
        if (running.merge(who, 1, Integer::sum) > AT_ONCE) {
            done(who);
            throw new SuciException(ErrorCode.TOO_MANY, "You have " + AT_ONCE + " searches running already.");
        }
        try {
            return answer(who, via, query, terms, modes, under, asOf, valid, known, limit, perEdition);
        } finally {
            done(who);
        }
    }

    private void done(String who) {
        running.computeIfPresent(who, (k, n) -> n == 1 ? null : n - 1);
    }

    private Map<String, Object> answer(String who, String via, String query, Map<String, Set<String>> terms, Set<String> modes, CallNumber under,
            boolean asOf, Instant validAt, Instant knownAt, int limit, int perEdition) {
        GraphScopes.Reader reader = scopes.forReader(who, validAt, knownAt);
        String target = "sha256:" + sha256(query);
        Map<String, Object> detail = new TreeMap<>();
        detail.put("via", via);
        detail.put("validAt", validAt.toString());
        detail.put("knownAt", knownAt.toString());
        if (under != null && !visible(who, reader, under)) {
            write(who, reader, target, "DENIED", detail);
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no node " + under);
        }
        Optional<SubtreeScope> nodes = reader.blocked() ? Optional.empty()
                : reader.rule().map(r -> new SubtreeScope(r.allowed(), r.denied())).map(s -> under == null ? s : s.under(under));
        Map<String, Bm25.Statistics> stats = Jdbc.tx(ds, c -> LexStats.of(c, terms));
        List<Map<String, Object>> hits = new ArrayList<>();
        boolean truncated = false;
        String model = null;
        if (nodes.isPresent() && !nodes.get().allowed().isEmpty()) {
            KeywordSearch.Scope scope = new KeywordSearch.Scope(nodes.get(), asOf ? validAt : null, asOf ? knownAt : null);
            if (asOf && Jdbc.tx(ds, c -> KeywordSearch.tooWideAsOf(c, scope))) {
                throw bad("A search as of another time covers at most " + KeywordSearch.MOST_VOLUMES_AS_OF + " documents: narrow it with under.");
            }
            Set<String> named = modes.contains(CONCEPTS) ? concepts.in(query) : Set.of();
            // the graph is asked while the words are ranked, and waited for only as long as a reader should wait
            FutureTask<Set<String>> graph = new FutureTask<>(() -> named.isEmpty() ? Set.<String>of() : concepts.near(who, named, validAt, knownAt, conceptWait));
            Thread.ofVirtual().name("suci-search-concepts").start(graph);
            KeywordSearch.Ranked words = modes.contains(WORDS) ? read(c -> KeywordSearch.rank(c, scope, terms, stats::get))
                    : new KeywordSearch.Ranked(List.of(), false);
            List<Long> near = List.of();
            if (modes.contains(MEANING) && vectors.on()) {
                PgVectors.Model m = Jdbc.tx(ds, PgVectors::model);
                Optional<String> vector = vectors.of(query, m);
                if (vector.isPresent()) {
                    near = read(c -> KeywordSearch.nearest(c, scope, vector.get(), m.id()));
                    model = m.id();
                }
            }
            List<Long> about = List.of();
            if (!named.isEmpty()) {
                Set<String> beside;
                try {
                    beside = graph.get(conceptWait, TimeUnit.MILLISECONDS);
                } catch (TimeoutException | ExecutionException e) {
                    graph.cancel(true);
                    beside = Set.of();
                    detail.put("conceptsCut", true);
                    LOG.info("Search: the concepts' neighbours were not ready in time, so the asked concepts alone were used");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted", e);
                }
                Set<String> near2 = beside;
                about = read(c -> KeywordSearch.about(c, scope, named, near2));
            }
            // a concept counts half: it says what a passage is about, not that it answers
            List<Fuser.Fused> ranked = Fuser.fuse(List.of(new Fuser.Ranking(2, words.hits().stream().map(Bm25.Hit::id).toList()), new Fuser.Ranking(2, near),
                    new Fuser.Ranking(1, about)));
            truncated = collect(ranked, scope, terms, limit, perEdition, hits) || words.cut();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hits", hits);
        out.put("truncated", truncated);
        out.put("validAt", validAt.toString());
        out.put("knownAt", knownAt.toString());
        out.put("statsVersion", stats.values().iterator().next().version());
        out.put("embedModel", model);                                 // null: searched by words alone
        detail.put("hits", hits.size());
        detail.put("truncated", truncated);
        write(who, reader, target, "ALLOWED", detail);
        return out;
    }

    /** Confirms the ranked passages in order until {@code limit} are shown; returns whether another one could have been. */
    private boolean collect(List<Fuser.Fused> ranked, KeywordSearch.Scope scope, Map<String, Set<String>> terms, int limit, int perEdition, List<Map<String, Object>> hits) {
        Map<UUID, Integer> of = new HashMap<>();
        for (int from = 0; from < ranked.size(); from += 200) {
            List<Fuser.Fused> some = ranked.subList(from, Math.min(ranked.size(), from + 200));
            List<Long> ids = some.stream().map(Fuser.Fused::id).toList();
            Map<Long, KeywordSearch.Passage> seen = read(c -> KeywordSearch.confirm(c, scope, ids));
            for (Fuser.Fused f : some) {
                KeywordSearch.Passage k = seen.get(f.id());
                if (k == null || of.getOrDefault(k.cardId(), 0) >= perEdition) {
                    continue;
                }
                String text = open(k);
                if (text == null) {
                    continue;
                }
                if (hits.size() == limit) {
                    return true;
                }
                of.merge(k.cardId(), 1, Integer::sum);
                Map<String, Object> hit = view(k, text, terms.get(Analyzer.group(k.lang())));
                hit.put("ranks", ranks(f));
                hits.add(hit);
            }
        }
        return false;
    }

    /** The passage's place in each list it is in: among what the reader may read, so it says nothing about the rest. */
    private static Map<String, Integer> ranks(Fuser.Fused f) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (int i = 0; i < f.ranks().length; i++) {
            if (f.ranks()[i] > 0) {
                m.put(MODES.get(i), f.ranks()[i]);
            }
        }
        return m;
    }

    private static Set<String> modes(JsonNode body) {
        JsonNode n = body.path("modes");
        if (n.isMissingNode() || n.isNull()) {
            return Set.copyOf(MODES);
        }
        Set<String> out = new TreeSet<>();
        n.forEach(m -> out.add(m.asText()));
        if (!n.isArray() || out.isEmpty() || !MODES.containsAll(out)) {
            throw bad("modes is a list of one or more of " + String.join(", ", MODES) + ".");
        }
        return out;
    }

    /** The passage's text; null when it cannot be opened (shredded since it was read, or damaged): then it is no hit. */
    private String open(KeywordSearch.Passage k) {
        if (k.content() != null) {
            return k.content();
        }
        try {
            EditionKey key = keys.open(k.keyId());
            return new String(Envelope.open(key.dataKey(), k.sealed(), IndexStep.aad(k.cardId(), k.ordinal(), key.keyId())), StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            LOG.warn("Search: a passage of card {} could not be opened and was left out: {}", k.cardId(), e.getClass().getSimpleName());
            return null;
        }
    }

    private Map<String, Object> view(KeywordSearch.Passage k, String text, Set<String> terms) {
        List<Analyzer.Token> found = Analyzer.of(k.lang()).tokens(text).stream().filter(t -> terms.contains(t.term())).toList();
        int start = found.isEmpty() ? 0 : Math.max(0, found.getFirst().start() - 60);
        if (start > 0) {                                              // from the start of a word
            int space = text.indexOf(' ', start);
            start = space >= 0 && space < found.getFirst().start() ? space + 1 : found.getFirst().start();
        }
        int end = Math.min(text.length(), start + SNIPPET);
        if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) {
            end--;
        }
        int from = start, to = end;
        Map<String, Object> chunk = new LinkedHashMap<>();
        chunk.put("ordinal", k.ordinal());
        chunk.put("kind", k.kind());
        chunk.put("lang", k.lang());
        chunk.put("heading", k.heading());
        chunk.put("span", k.span());
        chunk.put("sha256", k.sha256());
        chunk.put("snippet", text.substring(from, to));
        chunk.put("highlights", found.stream().filter(t -> t.start() >= from && t.end() <= to).map(t -> List.of(t.start() - from, t.end() - from)).toList());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("edition", k.edition());
        m.put("cardId", k.cardId());
        m.put("volume", k.volume().toString());
        m.put("volumeName", k.volumeName());
        m.put("version", k.version());
        m.put("title", k.title());
        m.put("classification", k.classification());
        m.put("publishedAt", k.committedAt().toString());
        m.put("chunk", chunk);
        return m;
    }

    private <T> T read(Jdbc.Work<T> work) {
        return Jdbc.tx(ds, c -> {
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL statement_timeout = '10s'");
            }
            return work.run(c);
        });
    }

    /**
     * Whether the reader sees a node: it exists and their card reaches it (an agent's people's cards too). Every check runs whatever the
     * first says, so a hidden node and a missing one cost the same.
     */
    private boolean visible(String who, GraphScopes.Reader reader, CallNumber node) {
        boolean seen = seen(who, node);
        for (String b : reader.behind()) {
            seen &= seen(b, node);
        }
        return seen & !reader.blocked();
    }

    private boolean seen(String who, CallNumber node) {
        boolean exists = stacks.exists(node);
        boolean reached = stacks.reachable(who, List.of(node)).contains(node);
        return exists && (reached || authority.standIn(who));
    }

    private void write(String who, GraphScopes.Reader reader, String target, String outcome, Map<String, Object> detail) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, on_behalf_of, "
                + "action, target, outcome, detail, privileged, node_id) VALUES (?, ?, 'search.query', ?, ?, ?::jsonb, ?, ?)")) {
            ps.setString(1, who);
            ps.setString(2, reader.onBehalfOf());
            ps.setString(3, target);
            ps.setString(4, outcome);
            ps.setString(5, JSON.writeValueAsString(detail));
            ps.setBoolean(6, reader.privileged());
            ps.setString(7, nodeId);
            ps.executeUpdate();
        } catch (SQLException | com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("the audit log refused a line: " + e.getMessage(), e);
        }
    }

    private static void check(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw bad("A search is a JSON object.");
        }
        body.fieldNames().forEachRemaining(f -> {
            if (!FIELDS.contains(f)) {
                throw bad("A search has the fields " + String.join(", ", new TreeSet<>(FIELDS)) + ".");
            }
        });
    }

    private static String text(JsonNode body, String field) {
        JsonNode n = body.path(field);
        if (n.isMissingNode() || n.isNull()) {
            return null;
        }
        if (!n.isTextual()) {
            throw bad(field + " is a text.");
        }
        return n.asText();
    }

    private static int integer(JsonNode body, String field, int otherwise, int most) {
        JsonNode n = body.path(field);
        if (n.isMissingNode() || n.isNull()) {
            return otherwise;
        }
        if (!n.isInt() || n.asInt() < 1 || n.asInt() > most) {
            throw bad(field + " is between 1 and " + most + ".");
        }
        return n.asInt();
    }

    private static Instant instant(JsonNode body, String field) {
        String t = text(body, field);
        try {
            return t == null ? null : Instant.parse(t);
        } catch (java.time.format.DateTimeParseException e) {
            throw bad(field + " is a time, such as 2026-12-31T00:00:00Z.");
        }
    }

    private static SuciException bad(String message) {
        return new SuciException(ErrorCode.BAD_REQUEST, message);
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
