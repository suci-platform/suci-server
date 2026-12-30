// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * One publication rule in Java (Sprint 10): {@link ReaderSql} is the only main source that names {@code reader_edition}, and its conditions
 * agree with the schema's function at every time of a timeline with a hold, a release and a shred (the same timeline as
 * {@code PublicationRuleTest}).
 */
class ReaderSqlTest {

    static TestDatabase db;
    static String volume;
    /** S14: a document whose timeline is all in the past: @2 quarantined since, @3 shredded since. */
    static String past;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        CallNumber doc = CallNumber.parse("cn=Credit Policy,ou=Credit,ou=Risk,o=Bank");
        dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(doc.parent().parent(), NodeType.WING, "Risk");
        dir.add(doc.parent(), NodeType.STACK, "Credit");
        dir.add(doc, NodeType.VOLUME, "Credit Policy");
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            volume = PublicationRuleTest.nodeId(st, doc);
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
            PublicationRuleTest.card(c, volume, 1, "2027-01-01T00:00Z");
            PublicationRuleTest.card(c, volume, 2, "2027-02-01T00:00Z");
            PublicationRuleTest.card(c, volume, 3, "2027-03-01T00:00Z");
            PublicationRuleTest.event(c, volume, 1, "PUBLISHED", "2027-01-01T01:00Z");
            PublicationRuleTest.event(c, volume, 2, "PUBLISHED", "2027-02-01T01:00Z");
            PublicationRuleTest.event(c, volume, 3, "QUARANTINED", "2027-03-01T01:00Z");
            PublicationRuleTest.event(c, volume, 3, "RELEASED", "2027-03-10T00:00Z");
            PublicationRuleTest.event(c, volume, 3, "SHREDDED", "2027-04-01T00:00Z");
            CallNumber gone = CallNumber.parse("cn=Market Policy,ou=Credit,ou=Risk,o=Bank");
            dir.add(gone, NodeType.VOLUME, "Market Policy");
            past = PublicationRuleTest.nodeId(st, gone);
            PublicationRuleTest.card(c, past, 1, "2026-01-01T00:00Z");
            PublicationRuleTest.card(c, past, 2, "2026-02-01T00:00Z");
            PublicationRuleTest.card(c, past, 3, "2026-04-01T00:00Z");
            PublicationRuleTest.event(c, past, 1, "PUBLISHED", "2026-01-01T01:00Z");
            PublicationRuleTest.event(c, past, 2, "PUBLISHED", "2026-02-01T01:00Z");
            PublicationRuleTest.event(c, past, 2, "QUARANTINED", "2026-03-01T00:00Z");
            PublicationRuleTest.event(c, past, 3, "PUBLISHED", "2026-04-01T01:00Z");
            PublicationRuleTest.event(c, past, 3, "SHREDDED", "2026-05-01T00:00Z");
        }
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void readerSqlIsTheOnlyMainSourceThatNamesTheRule() throws IOException {
        Path root = Path.of("").toAbsolutePath().getParent();
        List<String> found = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java") && p.toString().contains("/src/main/")).toList()) {
                if (Files.readString(f).contains("reader_edition(")) {
                    found.add(root.relativize(f).toString());
                }
            }
        }
        assertEquals(List.of("suci-persistence/src/main/java/com/ash/suci/persistence/ReaderSql.java"), found);
    }

    @Test
    void itsConditionsAgreeWithTheSchemasFunctionAcrossTheTimeline() throws SQLException {
        for (String at : List.of("2026-12-31T00:00:00Z", "2027-01-01T00:30:00Z", "2027-01-15T00:00:00Z", "2027-02-15T00:00:00Z", "2027-03-05T00:00:00Z",
                "2027-03-15T00:00:00Z", "2027-04-15T00:00:00Z")) {
            Instant t = Instant.parse(at);
            assertEquals(byFunction(t), byPublished(t), at);
            assertEquals(byFunction(t), byEditionOf(t), at);
        }
    }

    @Test
    void nowFormsReadTheTransactionClock() {
        assertEquals("(x.card_id = (SELECT reader_edition(rs_cc.volume_node_id, now(), now()) FROM catalog_cards rs_cc WHERE rs_cc.card_id = x.card_id))",
                ReaderSql.publishedNow("x"));
        assertEquals("reader_edition(v.node_id, now(), now())", ReaderSql.editionNow("v.node_id"));
    }

    /**
     * S14 §5: as of any instant, the Edition a reader saw then is shown only while it is still readable now. A quarantine or a shred since hides
     * it at every instant and does not bring back the Edition before it; where the rule itself gave the earlier Edition then, it still does.
     */
    @Test
    void asOfFormsHideWhatIsWithdrawnSinceAtEveryInstant() throws SQLException {
        java.util.Map<String, Integer> expected = new java.util.LinkedHashMap<>();
        expected.put("2025-12-31T00:00:00Z", null);
        expected.put("2026-01-15T00:00:00Z", 1);
        expected.put("2026-02-15T00:00:00Z", null);             // @2 then, quarantined since: hidden, and @1 does not come back
        expected.put("2026-03-15T00:00:00Z", 1);                // @2 already quarantined then: the rule gave @1 then
        expected.put("2026-04-15T00:00:00Z", null);             // @3 then, shredded since
        expected.put("2026-05-15T00:00:00Z", 1);
        for (var e : expected.entrySet()) {
            Instant t = Instant.parse(e.getKey());
            Integer then = oneOn(past, "SELECT version_num FROM catalog_cards WHERE card_id = reader_edition(?::uuid, ?::timestamptz, ?::timestamptz)", t);
            assertEquals(e.getValue(), oneOn(past, "SELECT version_num FROM catalog_cards WHERE card_id = "
                    + ReaderSql.editionAsOf("?::uuid", "?::timestamptz", "?::timestamptz"), t), e.getKey());
            assertEquals(e.getValue(), oneOn(past, "SELECT c.version_num FROM catalog_cards c WHERE c.volume_node_id = ?::uuid AND "
                    + ReaderSql.publishedAsOf("c", t, t), null), e.getKey());
            assertEquals(e.getValue(), oneOn(past, "SELECT version_num FROM catalog_cards WHERE card_id = " + ReaderSql.editionAsOf("?::uuid", t, t), null), e.getKey());
            // the oracle: the schema's rule then, kept only when the card is readable now
            Integer oracle = then == null || !readableNow(then) ? null : then;
            assertEquals(oracle, e.getValue(), e.getKey());
        }
        // at now the as-of form says what the rule of now says
        assertEquals(oneOn(past, "SELECT version_num FROM catalog_cards WHERE card_id = " + ReaderSql.editionNow("?::uuid"), null),
                oneOn(past, "SELECT version_num FROM catalog_cards WHERE card_id = " + ReaderSql.editionAsOf("?::uuid", ReaderSql.NOW, ReaderSql.NOW), null));
        assertEquals(1, oneOn(past, "SELECT version_num FROM catalog_cards WHERE card_id = " + ReaderSql.editionAsOf("?::uuid", ReaderSql.NOW, ReaderSql.NOW), null));
    }

    @Test
    void asOfFormsAddOneReadableNowProbe() {
        assertEquals("edition_readable(x.card_id, now())", ReaderSql.readableNow("x.card_id"));
        assertEquals("(SELECT rs_e.e FROM (SELECT reader_edition(v.node_id, now(), now()) AS e OFFSET 0) rs_e WHERE edition_readable(rs_e.e, now()))",
                ReaderSql.editionAsOf("v.node_id", ReaderSql.NOW, ReaderSql.NOW));
        assertEquals("(" + ReaderSql.publishedNow("x") + " AND edition_readable(x.card_id, now()))", ReaderSql.publishedAsOf("x", ReaderSql.NOW, ReaderSql.NOW));
    }

    private static boolean readableNow(int version) throws SQLException {
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT edition_readable(card_id, now()) FROM catalog_cards WHERE volume_node_id = ?::uuid AND version_num = ?")) {
            ps.setString(1, past);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static Integer oneOn(String vol, String sql, Instant t) throws SQLException {
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, vol);
            if (t != null) {
                ps.setString(2, t.toString());
                ps.setString(3, t.toString());
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : null;
            }
        }
    }

    private static Integer byFunction(Instant t) throws SQLException {
        return one("SELECT version_num FROM catalog_cards WHERE card_id = reader_edition(?::uuid, ?::timestamptz, ?::timestamptz)", t);
    }

    private static Integer byPublished(Instant t) throws SQLException {
        return one("SELECT c.version_num FROM catalog_cards c WHERE c.volume_node_id = ?::uuid AND " + ReaderSql.published("c", t, t), null);
    }

    private static Integer byEditionOf(Instant t) throws SQLException {
        return one("SELECT version_num FROM catalog_cards WHERE card_id = " + ReaderSql.editionOf("?::uuid", "?::timestamptz", "?::timestamptz"), t);
    }

    private static Integer one(String sql, Instant t) throws SQLException {
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, volume);
            if (t != null) {
                ps.setString(2, t.toString());
                ps.setString(3, t.toString());
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : null;
            }
        }
    }
}
