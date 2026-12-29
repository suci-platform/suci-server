// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.query.lexical.Analyzer;
import com.ash.suci.query.lexical.Bm25;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Words by both routes against the reference ({@code KeywordSearch.rank}): the same answer whenever it is not cut, and by the scope route
 * also when it is; a cut answer on the stop route keeps the rarest terms' passages first. Hidden documents (another Wing, a denied Stack,
 * another Library, quarantined Editions) change no answer of either route.
 */
class WordsLaneTest {

    static final List<String> WORDS = List.of("ledger", "basel", "tier", "capital", "liquidity", "hedge", "swap", "audit", "risk", "limit", "loan", "cash");
    static final String OPEN = "ou=Open,o=Bank", SHUT = "ou=Shut,o=Bank", O1 = "ou=O1," + OPEN, O2 = "ou=O2," + OPEN, O3 = "ou=O3," + OPEN, S1 = "ou=S1," + SHUT;
    /** Passages of each big document: three of them in O1 hold "alpha" 1,800 times, more than one language may rank. */
    static final int BIG = 600;
    static SearchDb db;
    /** Editions in S1 and O3; and one in another Library. */
    static final List<UUID> HIDDEN = new ArrayList<>();
    static UUID far;
    static final Map<String, Bm25.Statistics> STATS = new HashMap<>();

    @BeforeAll
    static void build() throws SQLException {
        db = SearchDb.create();
        db.node("o=Bank", NodeType.LIBRARY);
        db.node("o=Other", NodeType.LIBRARY);
        for (String w : List.of(OPEN, SHUT, "ou=X,o=Other")) {
            db.node(w, NodeType.WING);
        }
        for (String s : List.of(O1, O2, O3, S1, "ou=Y,ou=X,o=Other")) {
            db.node(s, NodeType.STACK);
        }
        Random r = new Random(20261221);
        List<String> stacks = List.of(O1, O2, O3, S1);
        List<String> langs = List.of("en", "fr", "und", "es");
        try (Connection c = db.ds.getConnection()) {
            for (int v = 0; v < 40; v++) {
                String stack = stacks.get(r.nextInt(stacks.size()));
                UUID vol = db.node("cn=D" + v + "," + stack, NodeType.VOLUME);
                List<List<String>> passages = new ArrayList<>();
                for (int p = 0, n = 3 + r.nextInt(15); p < n; p++) {
                    List<String> words = new ArrayList<>();
                    for (int w = 0, m = 1 + r.nextInt(8); w < m; w++) {
                        words.add(WORDS.get(Math.min(WORDS.size() - 1, (int) Math.abs(r.nextGaussian() * 4))));
                    }
                    passages.add(words);
                }
                UUID card = db.publish(c, vol, langs.get(r.nextInt(langs.size())), passages);
                if (stack.equals(S1) || stack.equals(O3)) {
                    HIDDEN.add(card);
                }
            }
            // big documents, with hidden ones between them so that hidden rows lie among the visible ones in storage
            for (int b = 0; b < 3; b++) {
                db.publish(c, db.node("cn=Big" + b + "," + O1, NodeType.VOLUME), "en", big(r, b));
                HIDDEN.add(db.publish(c, db.node("cn=Twin" + b + "," + (b == 1 ? O3 : S1), NodeType.VOLUME), "en", big(r, b + 10)));
            }
            far = db.publish(c, db.node("cn=Far,ou=Y,ou=X,o=Other", NodeType.VOLUME), "en", big(r, 20));
        }
        for (String lang : List.of("en", "fr", "de", "und")) {
            Map<String, Double> idf = new HashMap<>();
            for (int i = 0; i < WORDS.size(); i++) {
                idf.put(WORDS.get(i), 0.5 + i * 0.3);
            }
            idf.put("alpha", 0.2);
            idf.put("beta", 2.0);
            idf.put("gamma", 4.0);
            STATS.put(lang, new Bm25.Statistics("t", lang, 5, 6, idf));
        }
    }

    /** {@link #BIG} passages, every one with "alpha", one in 10 with "beta", one in 100 with "gamma", and two other words. */
    static List<List<String>> big(Random r, int salt) {
        List<List<String>> out = new ArrayList<>();
        for (int p = 0; p < BIG; p++) {
            List<String> words = new ArrayList<>(List.of("alpha", WORDS.get(r.nextInt(WORDS.size())), WORDS.get(r.nextInt(WORDS.size()))));
            if ((p + salt) % 10 == 0) {
                words.add("beta");
            }
            if ((p + salt) % 100 == 3) {
                words.add("gamma");
            }
            out.add(words);
        }
        return out;
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static SubtreeScope scope(List<String> allowed, List<String> denied) {
        return new SubtreeScope(allowed.stream().map(CallNumber::parse).toList(), denied.stream().map(CallNumber::parse).toList());
    }

    static final List<SubtreeScope> SCOPES = List.of(scope(List.of("o=Bank", "o=Other"), List.of()), scope(List.of("o=Bank"), List.of()), scope(List.of(OPEN), List.of()), scope(List.of(OPEN), List.of(O3)),
            scope(List.of(O2), List.of()), scope(List.of(O2, S1), List.of()), scope(List.of("o=Bank", "o=Other"), List.of(SHUT)), scope(List.of(O1), List.of()));

    /** The query as every language reads it: these words are their own terms in each. */
    static Map<String, Set<String>> terms(List<String> words) {
        Map<String, Set<String>> m = new HashMap<>();
        for (String l : List.of(Analyzer.OTHER, "en", "fr", "de")) {
            m.put(l, new TreeSet<>(words));
        }
        return m;
    }

    interface Search {
        KeywordSearch.Ranked run(Connection c) throws SQLException;
    }

    static KeywordSearch.Ranked in(Search s) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                return s.run(c);
            } finally {
                c.rollback();
            }
        }
    }

    static KeywordSearch.Ranked reference(KeywordSearch.Scope scope, Map<String, Set<String>> terms) throws SQLException {
        return in(c -> KeywordSearch.rank(c, scope, terms, STATS::get));
    }

    static KeywordSearch.Ranked by(KeywordSearch.Scope scope, Map<String, Set<String>> terms, WordsLane.Route route) throws SQLException {
        return in(c -> WordsLane.rank(c, scope, terms, STATS::get, route, KeywordSearch.MOST));
    }

    /** Every Library whole, nothing denied: the only scope that may take the stop route. */
    static final SubtreeScope EVERYTHING = scope(List.of("o=Bank", "o=Other"), List.of());

    /**
     * The routes a scope may take: the scope route and GIN-first always (now); the stop route only when nothing in the index is hidden from
     * the reader.
     */
    static List<WordsLane.Route> routes(KeywordSearch.Scope scope) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            WordsLane.Route route = WordsLane.route(c, scope);
            c.rollback();
            return route == WordsLane.Route.STOP ? List.of(WordsLane.Route.values()) : List.of(WordsLane.Route.SCOPE, WordsLane.Route.GIN);
        }
    }

    @Test
    void bothRoutesGiveTheReferenceAnswerWhenItIsNotCut() throws SQLException {
        Random r = new Random(7);
        int compared = 0, found = 0;
        for (int q = 0; q < 60; q++) {
            List<String> words = new ArrayList<>();
            for (int w = 0, n = 1 + r.nextInt(4); w < n; w++) {
                words.add(WORDS.get(r.nextInt(WORDS.size())));
            }
            if (r.nextInt(4) == 0) {
                words.add("gamma");
            }
            SubtreeScope nodes = SCOPES.get(r.nextInt(SCOPES.size()));
            KeywordSearch.Scope scope = new KeywordSearch.Scope(nodes, null, null);
            KeywordSearch.Ranked want = reference(scope, terms(words));
            String at = "query " + q + " " + words + " in " + nodes;
            if (want.cut()) {
                continue;
            }
            for (WordsLane.Route route : routes(scope)) {
                assertEquals(want, by(scope, terms(words), route), at + ", " + route + " route");
            }
            compared++;
            found += want.hits().size();
        }
        assertTrue(compared > 20 && found > 500, "the test compared answers: " + compared + ", " + found);
    }

    @Test
    void aCutAnswerKeepsTheRarestTermsFirst() throws SQLException {
        KeywordSearch.Scope scope = new KeywordSearch.Scope(scope(List.of(OPEN), List.of(O3)), null, null);
        Map<String, Set<String>> terms = terms(List.of("alpha", "beta", "gamma"));
        KeywordSearch.Ranked want = reference(scope, terms), byScope = by(scope, terms, WordsLane.Route.SCOPE);
        assertTrue(want.cut());
        assertEquals(want, byScope, "the scope route keeps the same passages: the lowest numbers within a term");
        assertEquals(want, by(scope, terms, WordsLane.Route.GIN), "GIN-first keeps the same passages as the scope route");
        KeywordSearch.Ranked byTerm = by(new KeywordSearch.Scope(EVERYTHING, null, null), terms, WordsLane.Route.STOP);
        assertTrue(byTerm.cut());
        assertEquals(KeywordSearch.MOST, byTerm.hits().size());
        try (Connection c = db.ds.getConnection()) {
            Set<Long> kept = new HashSet<>(byTerm.hits().stream().map(Bm25.Hit::id).toList());
            String visible = "SELECT i.chunk_id FROM chunk_index i WHERE (i.window_to IS NULL OR i.window_to > now()) AND i.lang = 'en' AND i.lex_terms @@ ";
            List<Long> gamma = SearchDb.longs(c, visible + "'gamma'"), beta = SearchDb.longs(c, visible + "'beta'");
            assertTrue(kept.containsAll(gamma) && kept.containsAll(beta), "every passage of the rarer terms is kept");
            assertTrue(gamma.size() + beta.size() < KeywordSearch.MOST);
        }
    }

    @Test
    void asOfIsReadFromTheScopesDocumentsAsTheReferenceReadsIt() throws SQLException {
        Instant now = Instant.now();
        for (SubtreeScope nodes : SCOPES) {
            KeywordSearch.Scope scope = new KeywordSearch.Scope(nodes, now, now);
            try (Connection c = db.ds.getConnection()) {
                assertEquals(WordsLane.Route.SCOPE, WordsLane.route(c, scope));
            }
            for (List<String> words : List.of(List.of("ledger", "gamma"), List.of("alpha", "beta", "gamma"), List.of("cash"))) {
                assertEquals(reference(scope, terms(words)), in(c -> WordsLane.rank(c, scope, terms(words), STATS::get)), words + " as of now in " + nodes);
            }
        }
    }

    @Test
    void onlyAReaderOfEveryLibraryWholeReachesTheIndexRoute() throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            assertEquals(WordsLane.Route.STOP, WordsLane.route(c, new KeywordSearch.Scope(EVERYTHING, null, null)),
                    "every Library whole, nothing denied: nothing in the index is hidden");
            for (SubtreeScope carved : List.of(scope(List.of("o=Bank"), List.of()), scope(List.of(O2), List.of()), scope(List.of(OPEN), List.of(O3)),
                    scope(List.of("o=Bank", "o=Other"), List.of(SHUT)))) {
                KeywordSearch.Scope s = new KeywordSearch.Scope(carved, null, null);
                assertEquals(WordsLane.Route.SCOPE, WordsLane.route(c, s), "a carved scope reads its own documents (GIN-first off by default): " + carved);
                assertEquals(WordsLane.Route.GIN, WordsLane.route(WordsLane.planned(c, s), true), "and GIN-first when it is on: " + carved);
                try {
                    WordsLane.rank(c, s, terms(List.of("alpha")), STATS::get, WordsLane.Route.STOP, KeywordSearch.MOST);
                    throw new AssertionError("the stop route is refused to " + carved);
                } catch (IllegalArgumentException e) {
                    assertEquals("the stop route reads an index holding rows hidden from this reader", e.getMessage());
                }
            }
            c.rollback();
        }
    }

    @Test
    void hiddenDocumentsChangeNoAnswerOfEitherRoute() throws SQLException {
        List<UUID> all = new ArrayList<>(HIDDEN);
        all.add(far);
        int cut = same(List.of(new KeywordSearch.Scope(scope(List.of(OPEN), List.of(O3)), null, null), new KeywordSearch.Scope(scope(List.of(O1, O2), List.of()), null, null)),
                all);
        cut += same(List.of(new KeywordSearch.Scope(scope(List.of("o=Bank"), List.of()), null, null)), List.of(far));
        assertTrue(cut > 0, "a cut answer was among them");
    }

    /** Asserts that taking the Editions out of the index changes no answer in these scopes; returns how many answers were cut. */
    static int same(List<KeywordSearch.Scope> scopes, List<UUID> hidden) throws SQLException {
        List<List<String>> queries = List.of(List.of("alpha", "beta", "gamma"), List.of("alpha"), List.of("ledger", "risk", "gamma"));
        List<KeywordSearch.Ranked> before = new ArrayList<>();
        for (KeywordSearch.Scope s : scopes) {
            for (List<String> q : queries) {
                for (WordsLane.Route route : routes(s)) {
                    before.add(by(s, terms(q), route));
                }
            }
        }
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            for (UUID card : hidden) {
                SearchDb.event(c, card, "QUARANTINED");
            }
            List<KeywordSearch.Ranked> after = new ArrayList<>();
            for (KeywordSearch.Scope s : scopes) {
                for (List<String> q : queries) {
                    for (WordsLane.Route route : routes(s)) {
                        after.add(WordsLane.rank(c, s, terms(q), STATS::get, route, KeywordSearch.MOST));
                    }
                }
            }
            c.rollback();
            for (int i = 0; i < before.size(); i++) {
                assertEquals(before.get(i), after.get(i), "answer " + i + " with the hidden documents and without them");
            }
        }
        return (int) before.stream().filter(KeywordSearch.Ranked::cut).count();
    }

    /** Inline terms (S12 §4a item 2): the stripped copy has every term and no position, and stays in the row. */
    @Test
    void theInlineTermsAreTheTermsWithoutPositionsKeptInTheRow() throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            assertEquals("0", SearchDb.one(c, "SELECT count(*) FROM suci.chunk_index WHERE lex_terms IS DISTINCT FROM strip(lex) OR array_length(tsvector_to_array(lex_terms), 1) "
                    + "IS DISTINCT FROM array_length(tsvector_to_array(lex), 1)"));
            assertEquals("0", SearchDb.one(c, "SELECT count(*) FROM suci.chunk_index WHERE lex_terms::text ~ ':[0-9]'"), "no positions");
            assertEquals("0", SearchDb.one(c, "SELECT count(*) FROM pg_attribute a JOIN pg_class k ON k.oid = a.attrelid WHERE k.relname LIKE 'chunk_index%' "
                    + "AND k.relkind IN ('r', 'p') AND a.attname = 'lex_terms' AND a.attstorage <> 'm'"), "kept in the row (STORAGE MAIN) in every partition");
            assertEquals("0", SearchDb.one(c, "SELECT count(*) FROM suci.chunk_index WHERE scope_keys <> ARRAY[library_id, wing_node_id, shelf_node_id, volume_node_id]"));
            assertEquals("0", SearchDb.one(c, "SELECT count(*) FROM pg_class k JOIN pg_index x ON x.indexrelid = k.oid JOIN pg_class t ON t.oid = x.indrelid "
                    + "WHERE t.relname LIKE 'chunk_index_p%' AND k.relname LIKE '%lex_terms%' AND NOT coalesce(k.reloptions, '{}') @> '{fastupdate=off}'"),
                    "no pending list in any partition's keyword index: a scan would read lately written hidden rows whole");
        }
    }

    @Test
    void anUnknownLanguageIsRefused() {
        Map<String, Set<String>> terms = Map.of("xx", Set.of("ledger"));
        KeywordSearch.Scope scope = new KeywordSearch.Scope(scope(List.of(O2), List.of()), null, null);
        Function<String, Bm25.Statistics> stats = l -> Bm25.uniform();
        try {
            in(c -> WordsLane.rank(c, scope, terms, stats, WordsLane.Route.SCOPE, 10));
            throw new AssertionError("refused");
        } catch (IllegalArgumentException | SQLException e) {
            assertEquals("There is no language xx in search.", e.getMessage());
        }
    }
}
