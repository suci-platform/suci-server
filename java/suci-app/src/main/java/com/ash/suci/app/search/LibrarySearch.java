// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.app.graph.GraphScopes;
import com.ash.suci.app.graph.ShelfScopes;
import com.ash.suci.app.profile.ProductionProfile;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.graph.spi.GraphScope;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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
    static final int SNIPPET = 320, AT_ONCE = 4, PAGE = 200;
    /**
     * A carved scope (anything short of every Library whole) is searched by the routes that read only what is in it, whose time grows with it:
     * up to {@link #SMALL_CARVED} passages a lane has the usual budget, above it {@link #LARGE_LANE_BUDGET_MILLIS}; above
     * {@link #MOST_WORDS} the words lane is skipped (decided by the scope's own passages, never by the clock) and the answer says so; above
     * {@link #MOST_CARVED} the search is refused (S11 search speed, R2 routes; LIMITS).
     */
    static final long SMALL_CARVED = 20_000, MOST_WORDS = 400_000, MOST_CARVED = 2_000_000;
    /** A Card too fine for keys (more than 20,000): refused, as the old join that tested each row's place took longer for what it denied. */
    static final String TOO_FINE = "This search's scope is carved too finely to search: narrow it with under.";
    static final String WORDS_SKIPPED = "Words were not searched because the scope has more than 400,000 passages: narrow it with under to search by words.";
    static final int LARGE_LANE_BUDGET_MILLIS = 3_000;
    /** A scope's passages are counted up to the refusal bound. */
    static final long MOST_COUNTED = MOST_CARVED;
    private static final Set<String> FIELDS = Set.of("query", "under", "validAt", "knownAt", "limit", "perEdition", "modes", "shelf");
    /** A Shelf with more documents the reader may read than a cover holds keys (S13 §4): refused, as any Card too fine for keys is. */
    static final String SHELF_TOO_MANY = "This shelf holds more than 20,000 documents you may read, too many to search by key: narrow it with under.";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(LibrarySearch.class);

    private final Map<String, Integer> running = new ConcurrentHashMap<>();
    private final ShelfScopes shelves;
    /** The Time Machine's helper (S14 §5): the reader's scope as of a time, and the cap of two as-of requests per reader. */
    private final AsOfScope asOfScope;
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
    /**
     * How long a lane's statements may take in a search of now ({@code suci.search.lane-budget-millis}), from its first statement: a safety net
     * (S11 speed §7), not the way to be fast. A lane past it is left out of the answer and named in {@code late}.
     */
    private final int laneBudget;
    /**
     * Whether a carved scope of now takes the GIN-first words route ({@code suci.search.words-gin-first}, S12 contract §4a item 1). Off by
     * default: in the bench's smoke run its time followed 10,000 hidden matching passages (paired shift 3.7 ms against a 0.5 ms gate), so it
     * does not ship until a leakage run passes (R3); the answers are the same either way. The production profile refuses to start with it on.
     */
    private final boolean ginFirst;
    /** {@code hnsw.ef_search} for the reader of every Library ({@code suci.search.ef-search}), set from the bench's recall on real embeddings. */
    private final int efSearch;
    /** The most documents a search as of a time may cover ({@code suci.search.as-of-most-documents}), set from the bench (p95 under 3 s). */
    private final int asOfMost;
    /** Whether a model switch is still being swept into readers' copy (S15 §3.4): one fact for the installation. */
    private final ChunkIndexSweeper sweeper;

    /** Why the production profile refuses {@code suci.search.words-gin-first=true}, or null when it does not (development, or off). */
    static String ginFirstRefusal(String profile, boolean ginFirst) {
        return ginFirst && "production".equalsIgnoreCase(profile == null ? "" : profile.strip())
                ? "suci.search.words-gin-first is on, and GIN-first words has not passed its leakage gate (it is planned for R3)." : null;
    }

    public LibrarySearch(GraphScopes scopes, PgStacks stacks, Authority authority, EditionKeys keys, QueryVectors vectors, QueryConcepts concepts, DataSource ds,
            SuciConfig config, @org.springframework.beans.factory.annotation.Value("${suci.search.concept-wait-millis:150}") int conceptWait,
            @org.springframework.beans.factory.annotation.Value("${suci.search.lane-budget-millis:500}") int laneBudget,
            @org.springframework.beans.factory.annotation.Value("${suci.search.words-gin-first:false}") boolean ginFirst,
            @org.springframework.beans.factory.annotation.Value("${suci.search.ef-search:" + MeaningLane.EF_SEARCH + "}") int efSearch,
            @org.springframework.beans.factory.annotation.Value("${suci.search.as-of-most-documents:" + KeywordSearch.MOST_VOLUMES_AS_OF + "}") int asOfMost,
            @org.springframework.beans.factory.annotation.Value("${" + ProductionProfile.PROPERTY + ":}") String profile, ShelfScopes shelves,
            AsOfScope asOfScope, ChunkIndexSweeper sweeper) {
        this.sweeper = sweeper;
        this.shelves = shelves;
        this.asOfScope = asOfScope;
        String refusal = ginFirstRefusal(profile, ginFirst);
        if (refusal != null) {
            throw new IllegalStateException(ProductionProfile.message(List.of(refusal)));
        }
        if (efSearch < 40 || efSearch > 1_000) {
            throw new IllegalArgumentException("suci.search.ef-search must be between 40 and 1000: " + efSearch);
        }
        if (asOfMost < 1 || asOfMost > 100_000) {
            throw new IllegalArgumentException("suci.search.as-of-most-documents must be between 1 and 100000: " + asOfMost);
        }
        if (conceptWait < 10 || conceptWait > 5_000) {
            throw new IllegalArgumentException("suci.search.concept-wait-millis must be between 10 and 5000: " + conceptWait);
        }
        if (laneBudget < 50 || laneBudget > 10_000) {
            throw new IllegalArgumentException("suci.search.lane-budget-millis must be between 50 and 10000: " + laneBudget);
        }
        this.conceptWait = conceptWait;
        this.laneBudget = laneBudget;
        this.ginFirst = ginFirst;
        this.efSearch = efSearch;
        this.asOfMost = asOfMost;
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
        if (LIBRARIAN.equals(via)) {
            throw new IllegalArgumentException("The Librarian searches through retrieve.");
        }
        return run(who, body, via, null, null);
    }

    /** The {@code via} of the Librarian's searches (S14). */
    public static final String LIBRARIAN = "librarian";

    /** A search for the Librarian: the answer as any search gives it, and each hit's whole passage text, in hit order. */
    public record Retrieved(Map<String, Object> answer, List<String> texts) {
        public Retrieved {
            texts = List.copyOf(texts);
        }

        /** Never prints a passage. */
        @Override
        public String toString() {
            return "Retrieved[" + texts.size() + " passages]";
        }
    }

    /**
     * The Librarian's one retrieval (S14 §1 step 3): the same search, audited as {@code search.query} with {@code via=librarian}, and the whole
     * text of each hit beside it (the evidence; never put in the answer map, which holds snippets as always). It takes no as-of place of its
     * own: the Librarian's question already holds one (review L11), as the SPARQL door's inner calls do.
     */
    public Retrieved retrieve(String who, JsonNode body, String questionMac) {
        if (questionMac == null || !questionMac.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("The Librarian's search names its question by its MAC.");
        }
        List<String> texts = new ArrayList<>();
        Map<String, Object> out = run(who, body, LIBRARIAN, texts, "mac:" + questionMac);
        return new Retrieved(out, texts);
    }

    private Map<String, Object> run(String who, JsonNode body, String via, List<String> texts, String auditTarget) {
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
        UUID shelf = ShelfScopes.parse("shelf", text(body, "shelf"));
        if (running.merge(who, 1, Integer::sum) > AT_ONCE) {
            done(who);
            throw new SuciException(ErrorCode.TOO_MANY, "You have " + AT_ONCE + " searches running already.");
        }
        AsOfScope.Pair at = AsOfScope.Pair.of(validAt, knownAt, now);
        // the Librarian holds the reader's as-of place for its whole question; its search takes none of its own (review L11)
        try (AsOfScope.Permit p = LIBRARIAN.equals(via) ? asOfScope.permit(who, AsOfScope.Pair.now(now)) : asOfScope.permit(who, at)) {
            return answer(who, via, query, terms, modes, under, shelf, at, limit, perEdition, texts, auditTarget);
        } finally {
            done(who);
        }
    }

    private void done(String who) {
        running.computeIfPresent(who, (k, n) -> n == 1 ? null : n - 1);
    }

    private Map<String, Object> answer(String who, String via, String query, Map<String, Set<String>> terms, Set<String> modes, CallNumber under,
            UUID shelf, AsOfScope.Pair at, int limit, int perEdition, List<String> texts, String auditTarget) {
        boolean asOf = at.asOf();
        Instant validAt = at.validAt(), knownAt = at.knownAt();
        // as of a time (S14 §5): the reader's card now met with their card then, and the Editions of the as-of rule (still readable now)
        GraphScopes.Reader reader = scopes.forReader(who, at);
        // the Librarian's question is named by its keyed MAC, never a plain hash a short question could be confirmed from (Fable B1)
        String target = auditTarget != null ? auditTarget : "sha256:" + sha256(query);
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
        if (shelf != null) {
            // S13 §4: the Shelf narrows the reader's scope to the member documents they see, as document keys, so the search is always
            // carved (never an index route). Resolved whatever the scope holds: a hidden Shelf and a missing one give the same 404
            detail.put("shelf", shelf.toString());
            ShelfScopes.Resolved selector;
            try {
                selector = shelves.resolve(who, reader, shelf, validAt, knownAt);
            } catch (SuciException e) {
                write(who, reader, target, "DENIED", detail);
                throw e;
            }
            if (nodes.isPresent() && !nodes.get().allowed().isEmpty()) {
                List<CallNumber> members = shelves.volumes(selector, nodes.get(), ScopeDocs.mostKeys);
                if (members.size() > ScopeDocs.mostKeys) {
                    write(who, reader, target, "FAILED", detail);
                    throw bad(SHELF_TOO_MANY);
                }
                nodes = Optional.of(new SubtreeScope(members, List.of()));
            }
        }
        boolean gin = ginFirst && shelf == null;
        Map<String, Bm25.Statistics> stats = Jdbc.tx(ds, c -> LexStats.of(c, terms));
        List<Map<String, Object>> hits = new ArrayList<>();
        boolean truncated = false;
        String model = null;
        boolean meaningOff = false;
        List<String> late = new ArrayList<>();
        String wordsSkipped = null;
        if (nodes.isPresent() && !nodes.get().allowed().isEmpty()) {
            KeywordSearch.Scope asked = new KeywordSearch.Scope(nodes.get(), asOf ? validAt : null, asOf ? knownAt : null);
            // as of a time, the scope's documents are mapped to their Editions once, and every lane reads those Editions' passages; now, the
            // scope is planned once (its cover and its passages) and every lane takes its route from that, so no lane counts the scope again.
            // A scope with no cover (a Card too fine for keys) is refused, now and as of.
            KeywordSearch.Scope scope;
            try {
                if (asOf && Jdbc.tx(ds, c -> KeywordSearch.tooWideAsOf(c, asked, asOfMost))) {
                    throw bad("A search as of another time covers at most " + String.format(java.util.Locale.ROOT, "%,d", asOfMost) + " documents: narrow it with under.");
                }
                scope = asOf ? asked.withEditions(read(c -> KeywordSearch.editions(c, asked))) : read(c -> KeywordSearch.planned(c, asked, MOST_COUNTED));
            } catch (ScopeDocs.Uncovered e) {
                throw bad(TOO_FINE);
            }
            if (tooWide(scope)) {
                throw bad("This search covers more than " + String.format(java.util.Locale.ROOT, "%,d", MOST_CARVED) + " passages you may read: narrow it with under.");
            }
            int budget = budget(scope, laneBudget);
            // the lanes run side by side, each on its own connection: the query's embedding first, as it takes longest to start
            boolean byMeaning = modes.contains(MEANING) && vectors.on();
            PgVectors.Model inUse = byMeaning ? Jdbc.tx(ds, PgVectors::model) : null;
            // S15 ruling 2: the Librarian's search runs with meaning=false when the embedder in use leaves the host, so the reader's question
            // never leaves through the Librarian; the answer record's search_request says so (meaningOff)
            if (byMeaning && LIBRARIAN.equals(via) && vectors.leavesHost(inUse)) {
                byMeaning = false;
                meaningOff = true;
                detail.put("meaningOff", true);
            }
            if (byMeaning) {
                vectors.info(inUse).ifPresent(embedder -> {
                    detail.put("embedPath", embedder.path());        // S15 §2: search.query names the embedder's path and residency
                    detail.put("embedResidency", embedder.residency());
                });
            }
            Lane<ByMeaning> meaning = byMeaning ? lane(MEANING, asOf, budget, lane -> {
                Optional<String> vector = vectors.of(query, inUse);
                // review L5: the cast's size is the model's; a vector of another size (a switch between the two reads) is no vector
                return vector.isEmpty() ? new ByMeaning(List.of(), null)
                        : new ByMeaning(lane.read(c -> MeaningLane.nearest(c, scope, vector.get(), inUse, efSearch)), inUse.id());
            }) : null;
            boolean skipWords = modes.contains(WORDS) && wordsSkipped(scope);
            if (skipWords) {
                detail.put("wordsSkipped", true);
                wordsSkipped = WORDS_SKIPPED;
            }
            Lane<KeywordSearch.Ranked> words = modes.contains(WORDS) && !skipWords ? lane(WORDS, asOf, budget, lane -> lane.read(c -> WordsLane.rank(c, scope, terms, stats::get,
                    WordsLane.route(scope, gin), KeywordSearch.MOST)))
                    : null;
            Set<String> named = modes.contains(CONCEPTS) ? concepts.in(query) : Set.of();
            AtomicBoolean conceptsCut = new AtomicBoolean();
            Lane<List<Long>> about = named.isEmpty() ? null : lane(CONCEPTS, asOf, budget, lane -> {
                // the graph is asked first, and waited for only as long as a reader should wait
                // a search of now asks the graph of now (no instants: no as-of scope is worked out); as of a time, at the same pair
                FutureTask<Set<String>> graph = new FutureTask<>(() -> concepts.near(who, named, asOf ? validAt : null, asOf ? knownAt : null, conceptWait));
                Thread.ofVirtual().name("suci-search-graph").start(graph);
                Set<String> beside;
                try {
                    beside = graph.get(conceptWait, TimeUnit.MILLISECONDS);
                } catch (TimeoutException | ExecutionException e) {
                    graph.cancel(true);
                    beside = Set.of();
                    conceptsCut.set(true);
                    LOG.info("Search: the concepts' neighbours were not ready in time, so the asked concepts alone were used");
                }
                Set<String> near = beside;
                return lane.read(c -> KeywordSearch.about(c, scope, named, near));
            });
            KeywordSearch.Ranked ranked = words == null ? null : words.await(late);
            ByMeaning near = meaning == null ? null : meaning.await(late);
            List<Long> concept = about == null ? null : about.await(late);
            if (concept != null && conceptsCut.get()) {
                detail.put("conceptsCut", true);
            }
            List<Bm25.Hit> wordHits = ranked == null ? List.of() : ranked.hits();
            if (near != null) {
                model = near.model();
            }
            // a concept counts half: it says what a passage is about, not that it answers
            List<Fuser.Fused> fused = Fuser.fuse(List.of(new Fuser.Ranking(2, wordHits.stream().map(Bm25.Hit::id).toList()),
                    new Fuser.Ranking(2, near == null ? List.of() : near.ids()), new Fuser.Ranking(1, concept == null ? List.of() : concept)));
            truncated = collect(fused, scope, terms, limit, perEdition, hits, texts) || ranked != null && ranked.cut();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hits", hits);
        out.put("truncated", truncated);
        out.put("validAt", validAt.toString());
        out.put("knownAt", knownAt.toString());
        out.put("statsVersion", stats.values().iterator().next().version());
        out.put("embedModel", model);                                 // null: searched by words alone
        if (model != null && sweeper != null && sweeper.partial(model)) {
            out.put("meaningPartial", true);                          // S15 §3.4: a switch is being swept; the same for every reader
        }
        if (meaningOff) {
            out.put("meaningOff", true);                              // the Librarian's own search only (via=librarian)
        }
        if (wordsSkipped != null) {                                   // a carved scope too wide for words: answered by meaning only
            out.put("wordsSkipped", wordsSkipped);
        }
        if (!late.isEmpty()) {                                        // a lane past its budget was left out, and is named
            out.put("late", late);
            detail.put("late", late);
        }
        detail.put("hits", hits.size());
        detail.put("truncated", truncated);
        write(who, reader, target, "ALLOWED", detail);
        return out;
    }

    /** A carved search of now over {@link #MOST_WORDS} passages: its words lane is skipped, by the scope's size alone. */
    static boolean wordsSkipped(KeywordSearch.Scope scope) {
        return scope.now() && scope.planned() && scope.carved() && scope.passages() > MOST_WORDS;
    }

    /** A carved search of now over {@link #MOST_CARVED} passages: refused. */
    static boolean tooWide(KeywordSearch.Scope scope) {
        return scope.now() && scope.planned() && scope.carved() && scope.passages() > MOST_CARVED;
    }

    /** A lane's budget: the usual one, or {@link #LARGE_LANE_BUDGET_MILLIS} for a carved scope over {@link #SMALL_CARVED} passages. */
    static int budget(KeywordSearch.Scope scope, int usual) {
        return scope.now() && scope.planned() && scope.carved() && scope.passages() > SMALL_CARVED ? Math.max(usual, LARGE_LANE_BUDGET_MILLIS) : usual;
    }

    /** The first page confirmed: enough for the limit when most proposals are shown (S11 speed §7); then pages of {@link #PAGE}. */
    static int firstPage(int limit) {
        return Math.max(30, 3 * limit);
    }

    /** Confirms the ranked passages in order until {@code limit} are shown; returns whether another one could have been. */
    private boolean collect(List<Fuser.Fused> ranked, KeywordSearch.Scope scope, Map<String, Set<String>> terms, int limit, int perEdition, List<Map<String, Object>> hits,
            List<String> texts) {
        Map<UUID, Integer> of = new HashMap<>();
        for (int from = 0, page = firstPage(limit); from < ranked.size(); from += page, page = PAGE) {
            List<Fuser.Fused> some = ranked.subList(from, Math.min(ranked.size(), from + page));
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
                if (texts != null) {
                    texts.add(text);
                }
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

    /** The meaning lane's answer: the nearest passages, and the model they were searched with (null: the worker gave no vector). */
    record ByMeaning(List<Long> ids, String model) {
    }

    @FunctionalInterface
    interface LaneWork<T> {
        T run(Lane<T> lane) throws Exception;
    }

    /**
     * One lane of a search, on its own virtual thread and connection. In a search of now its statements have its budget ({@link #budget}) from the first
     * one (the query's embedding and the graph wait apart); one still running then is cut off by the database, and the lane left out.
     */
    final class Lane<T> {
        final String name;
        final boolean budgeted;
        final int budget;
        /** When the lane's first statement started ({@code nanoTime}); 0 before. */
        final AtomicLong from = new AtomicLong();
        final FutureTask<T> task;

        Lane(String name, boolean budgeted, int budget, LaneWork<T> work) {
            this.name = name;
            this.budgeted = budgeted;
            this.budget = budget;
            this.task = new FutureTask<>(() -> work.run(this));
        }

        /** Its answer, or null when it was late: then it is named in {@code late}. */
        T await(List<String> late) {
            try {
                while (true) {
                    long started = from.get();
                    if (!budgeted) {
                        return task.get();
                    }
                    long left = started == 0 ? TimeUnit.MILLISECONDS.toNanos(5) : started + TimeUnit.MILLISECONDS.toNanos(budget + Pad.STEP_MILLIS) - System.nanoTime();
                    if (started != 0 && left <= 0 && !task.isDone()) {
                        task.cancel(false);                           // its statement is cut off by its own timeout; nothing waits for it
                        late.add(name);
                        return null;
                    }
                    try {
                        return task.get(Math.max(0, left), TimeUnit.NANOSECONDS);
                    } catch (TimeoutException e) {
                        // look again: not started yet, or past the budget now
                    }
                }
            } catch (ExecutionException e) {
                if (budgeted && cancelled(e.getCause())) {
                    late.add(name);
                    return null;
                }
                throw e.getCause() instanceof RuntimeException r ? r : new IllegalStateException(e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
        }

        /** {@code work} in one transaction, its statements limited to what is left of the lane's budget in a search of now. */
        <R> R read(Jdbc.Work<R> work) {
            long[] t0 = new long[1];
            R out = Jdbc.tx(ds, c -> {
                try (Statement st = c.createStatement()) {
                    st.execute("SET LOCAL statement_timeout = '" + (budgeted ? budget + "ms" : "10s") + "'");
                }
                t0[0] = System.nanoTime();
                from.compareAndSet(0, t0[0]);
                return work.run(c);
            });
            Pad.to(t0[0]);                                            // the lane's time shows only its step, its connection given back
            return out;
        }
    }

    private <T> Lane<T> lane(String name, boolean asOf, int budget, LaneWork<T> work) {
        Lane<T> lane = new Lane<>(name, !asOf, budget, work);
        Thread.ofVirtual().name("suci-search-" + name).start(lane.task);
        return lane;
    }

    /** Whether the database cut the statement off at its timeout (SQLSTATE 57014). */
    private static boolean cancelled(Throwable t) {
        for (; t != null; t = t.getCause()) {
            if (t instanceof SQLException q && "57014".equals(q.getSQLState())) {
                return true;
            }
        }
        return false;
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
            ps.setString(5, JSON.writeValueAsString(com.ash.suci.persistence.PgAudit.marked(c, who, outcome, detail)));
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
