// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.query.lexical.Analyzer;
import com.ash.suci.query.lexical.Bm25;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The statistics a search ranks with are held per version once read: the same figures as the tables, known and unknown terms alike, and a
 * new version in use is read at once.
 */
class LexStatsTest {

    static SearchDb db;

    @BeforeAll
    static void build() throws SQLException {
        db = SearchDb.create();
        db.node("o=Bank", NodeType.LIBRARY);
        db.node("ou=W,o=Bank", NodeType.WING);
        db.node("ou=S,ou=W,o=Bank", NodeType.STACK);
        db.node("ou=T,ou=W,o=Bank", NodeType.STACK);
        try (Connection c = db.ds.getConnection()) {
            for (int v = 0; v < 20; v++) {
                List<List<String>> passages = new ArrayList<>();
                for (int p = 0; p < 4; p++) {
                    passages.add(v % 2 == 0 ? List.of("capital", "tier", "ratio" + (p % 2)) : List.of("capital", "liquidity"));
                }
                db.publish(c, db.node("cn=D" + v + (v < 10 ? ",ou=S,ou=W,o=Bank" : ",ou=T,ou=W,o=Bank"), NodeType.VOLUME), v % 4 == 3 ? "fr" : "en", passages);
            }
            SearchDb.run(c, "INSERT INTO principals (principal_id, kind, display_name) VALUES ('ann', 'USER', 'Ann')");
        }
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static void use(Connection c, String version) throws SQLException {
        String change = SearchDb.one(c, "INSERT INTO admin_changes (kind, payload, proposed_by, reason) VALUES ('search.stats.set', '{}', 'ann', 'test') RETURNING change_id");
        SearchDb.run(c, "INSERT INTO lex_stats_used (stats_version, change_id) VALUES ('" + version + "', '" + change + "')");
    }

    static Map<String, Bm25.Statistics> read(Connection c, Map<String, Set<String>> terms) throws SQLException {
        return LexStats.of(c, terms);
    }

    @Test
    void heldFiguresAreTheTablesAndANewVersionIsReadAtOnce() throws SQLException {
        Map<String, Set<String>> terms = Map.of("en", Set.of("capital", "tier", "nowhere"), "fr", Set.of("tier", "liquidity"), "de", Set.of("capital"),
                Analyzer.OTHER, Set.of("capital"));
        try (Connection c = db.ds.getConnection()) {
            assertEquals(Bm25.uniform(), read(c, terms).get("en"), "no version in use yet");
            String whole = LexStats.build(c, CallNumber.parse("o=Bank"), "ann").version();
            use(c, whole);
            Map<String, Bm25.Statistics> first = read(c, terms), again = read(c, terms);
            assertEquals(first, again, "held: the same figures");
            Bm25.Statistics en = first.get("en");
            assertEquals(whole, en.version());
            assertEquals(Set.of("capital", "tier"), en.idf().keySet(), "a word the version does not know has no weight of its own");
            assertEquals(Double.parseDouble(SearchDb.one(c, "SELECT idf FROM lex_stats WHERE stats_version = '" + whole + "' AND lang = 'en' AND term = 'tier'")),
                    en.idf().get("tier"));
            assertEquals(Double.parseDouble(SearchDb.one(c, "SELECT average_length FROM lex_stats_languages WHERE stats_version = '" + whole + "' AND lang = 'en'")),
                    en.averageLength());
            assertEquals(Double.parseDouble(SearchDb.one(c, "SELECT max(highest_idf) FROM lex_stats_languages WHERE stats_version = '" + whole + "'")),
                    first.get("de").highestIdf(), "a language without passages weighs every word as the highest");
            assertTrue(first.get(Analyzer.OTHER).idf().isEmpty());
            Map<String, Bm25.Statistics> wider = read(c, Map.of("en", Set.of("capital", "tier", "nowhere", "liquidity")));
            assertEquals(en.idf().get("tier"), wider.get("en").idf().get("tier"), "a held term and a new one together");
            assertTrue(wider.get("en").idf().containsKey("liquidity"));

            String part = LexStats.build(c, CallNumber.parse("ou=S,ou=W,o=Bank"), "ann").version();
            assertNotEquals(whole, part);
            use(c, part);
            Map<String, Bm25.Statistics> next = read(c, terms);
            assertEquals(part, next.get("en").version(), "the version in use is asked every time");
            assertFalse(next.get("en").idf().equals(en.idf()) && next.get("en").averageLength() == en.averageLength(), "and its own figures are used");
            use(c, whole);
            assertEquals(first, read(c, terms), "and back");
        }
    }
}
