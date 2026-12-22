// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A scope's documents and passages are read from the reader's rule and the documents in it alone: denied subtrees and hidden Editions count
 * nothing, the count stops early, and the Libraries are found from the rule's roots.
 */
class ScopeDocsTest {

    static SearchDb db;
    static UUID bank, other;

    @BeforeAll
    static void build() throws SQLException {
        db = SearchDb.create();
        bank = db.node("o=Bank", NodeType.LIBRARY);
        other = db.node("o=Other", NodeType.LIBRARY);
        for (String w : List.of("ou=Risk,o=Bank", "ou=Ops,o=Bank", "ou=X,o=Other")) {
            db.node(w, NodeType.WING);
        }
        for (String s : List.of("ou=Deny,ou=Risk,o=Bank", "ou=S,ou=Risk,o=Bank", "ou=T,ou=Ops,o=Bank", "ou=U,ou=X,o=Other")) {
            db.node(s, NodeType.STACK);
        }
        try (Connection c = db.ds.getConnection()) {
            plant(c, "cn=A,ou=S,ou=Risk,o=Bank", 3);
            plant(c, "cn=B,ou=S,ou=Risk,o=Bank", 4);
            plant(c, "cn=D,ou=Deny,ou=Risk,o=Bank", 5);
            plant(c, "cn=O,ou=T,ou=Ops,o=Bank", 6);
            plant(c, "cn=Y,ou=U,ou=X,o=Other", 7);
            UUID hidden = plant(c, "cn=H,ou=S,ou=Risk,o=Bank", 8);
            SearchDb.event(c, hidden, "QUARANTINED");
            db.node("cn=E,ou=S,ou=Risk,o=Bank", NodeType.VOLUME);       // a document with no Edition yet
        }
    }

    static UUID plant(Connection c, String dn, int passages) throws SQLException {
        UUID vol = db.node(dn, NodeType.VOLUME);
        return db.publish(c, vol, "en", Collections.nCopies(passages, List.of("word")));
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

    static final SubtreeScope RISK_BUT_DENY = scope(List.of("ou=Risk,o=Bank"), List.of("ou=Deny,ou=Risk,o=Bank"));

    @Test
    void passagesCountsWhatTheReaderCouldBeShownInScopeAndStopsEarly() throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            assertEquals(7, ScopeDocs.passages(c, RISK_BUT_DENY, 100), "the denied Stack and the hidden Edition count nothing");
            assertEquals(12, ScopeDocs.passages(c, scope(List.of("ou=Risk,o=Bank"), List.of()), 100));
            assertEquals(18, ScopeDocs.passages(c, scope(List.of("o=Bank"), List.of()), 100));
            assertEquals(14, ScopeDocs.passages(c, scope(List.of("ou=Risk,o=Bank", "o=Other"), List.of("ou=Deny,ou=Risk,o=Bank")), 100));
            assertEquals(6, ScopeDocs.passages(c, scope(List.of("o=Bank"), List.of()), 5), "past most it says most + 1");
            assertEquals(0, ScopeDocs.passages(c, scope(List.of(), List.of()), 5));
            c.rollback();
        }
    }

    @Test
    void docsAreTheScopesDocumentsWhateverTheirState() throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            List<Object> args = new ArrayList<>();
            String sql = ScopeDocs.with(RISK_BUT_DENY, args) + "SELECT n.call_number FROM docs JOIN library_nodes n USING (node_id) ORDER BY 1";
            List<String> names = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ScopeDocs.bind(ps, 1, args);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        names.add(rs.getString(1));
                    }
                }
            }
            assertEquals(List.of("cn=A,ou=S,ou=Risk,o=Bank", "cn=B,ou=S,ou=Risk,o=Bank", "cn=E,ou=S,ou=Risk,o=Bank", "cn=H,ou=S,ou=Risk,o=Bank"), names);
        }
    }

    @Test
    void librariesComeFromTheRulesRoots() throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            assertEquals(List.of(bank), ScopeDocs.libraries(c, RISK_BUT_DENY));
            assertEquals(Set.of(bank, other), Set.copyOf(ScopeDocs.libraries(c, scope(List.of("ou=Ops,o=Bank", "ou=X,o=Other"), List.of()))));
            assertEquals(List.of(), ScopeDocs.libraries(c, scope(List.of(), List.of())));
        }
        assertTrue(ScopeDocs.wholeLibraries(scope(List.of("o=Bank", "o=Other"), List.of())));
        assertFalse(ScopeDocs.wholeLibraries(scope(List.of("o=Bank"), List.of("ou=Ops,o=Bank"))), "a denial needs the per-document test");
        assertFalse(ScopeDocs.wholeLibraries(scope(List.of("ou=Ops,o=Bank"), List.of())));
        assertFalse(ScopeDocs.wholeLibraries(scope(List.of(), List.of())));
    }

    static ScopeDocs.Cover cover(SubtreeScope s) throws Exception {
        try (Connection c = db.ds.getConnection()) {
            return ScopeDocs.cover(c, s);
        }
    }

    static UUID id(String dn) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            return UUID.fromString(SearchDb.one(c, "SELECT node_id::text FROM library_nodes WHERE call_number = '" + dn + "'"));
        }
    }

    static List<String> strings(Connection c, String sql, List<Object> args) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ScopeDocs.bind(ps, 1, args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        out.sort(null);
        return out;
    }

    @Test
    void theCoverTakesWholeWhatHasNothingDeniedAndNeverOpensADenial() throws Exception {
        ScopeDocs.Cover risk = cover(RISK_BUT_DENY);
        assertEquals(List.of(id("ou=S,ou=Risk,o=Bank")), risk.shelves(), "the Wing is opened, the denied Stack skipped, the other taken whole");
        assertTrue(risk.libraries().isEmpty() && risk.wings().isEmpty() && risk.docs().isEmpty());
        ScopeDocs.Cover bankBut = cover(scope(List.of("o=Bank"), List.of("ou=Deny,ou=Risk,o=Bank")));
        assertEquals(List.of(id("ou=Ops,o=Bank")), bankBut.wings());
        assertEquals(List.of(id("ou=S,ou=Risk,o=Bank")), bankBut.shelves());
        ScopeDocs.Cover oneDocOut = cover(scope(List.of("ou=S,ou=Risk,o=Bank"), List.of("cn=B,ou=S,ou=Risk,o=Bank")));
        assertEquals(Set.of(id("cn=A,ou=S,ou=Risk,o=Bank"), id("cn=E,ou=S,ou=Risk,o=Bank"), id("cn=H,ou=S,ou=Risk,o=Bank")), Set.copyOf(oneDocOut.docs()));
        assertTrue(oneDocOut.shelves().isEmpty(), "a shelf with a denied document is not a key");
        ScopeDocs.Cover whole = cover(scope(List.of("o=Bank", "o=Other"), List.of()));
        assertTrue(whole.whole());
        assertEquals(Set.of(bank, other), Set.copyOf(whole.libraries()));
        assertTrue(cover(scope(List.of("ou=S,ou=Risk,o=Bank"), List.of("ou=Risk,o=Bank"))).empty(), "an allowed subtree inside a denial is nothing");
        assertTrue(cover(scope(List.of("ou=Nowhere,o=Bank"), List.of())).empty());
        try (Connection c = db.ds.getConnection()) {
            try {
                ScopeDocs.cover(c, scope(List.of("ou=S,ou=Risk,o=Bank"), List.of("cn=B,ou=S,ou=Risk,o=Bank")), 2);
                throw new AssertionError("too fine");
            } catch (ScopeDocs.TooFine e) {
                assertTrue(e.getMessage().startsWith("The scope needs "));
            }
        }
    }

    @Test
    void theCoversRowsDocumentsAndPassagesAreTheScopesAsTheTreeSaysThem() throws Exception {
        List<SubtreeScope> scopes = List.of(RISK_BUT_DENY, scope(List.of("o=Bank"), List.of()), scope(List.of("o=Bank"), List.of("ou=Deny,ou=Risk,o=Bank")),
                scope(List.of("ou=Risk,o=Bank", "o=Other"), List.of("ou=Deny,ou=Risk,o=Bank")), scope(List.of("ou=S,ou=Risk,o=Bank"), List.of("cn=B,ou=S,ou=Risk,o=Bank")),
                scope(List.of("cn=O,ou=T,ou=Ops,o=Bank", "ou=U,ou=X,o=Other"), List.of()), scope(List.of("o=Bank", "o=Other"), List.of()),
                scope(List.of("o=Other"), List.of("cn=Y,ou=U,ou=X,o=Other")));
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            for (SubtreeScope s : scopes) {
                ScopeDocs.Cover cover = ScopeDocs.cover(c, s);
                List<Object> byKeys = new ArrayList<>(), byTree = new ArrayList<>();
                String keyed = "SELECT i.chunk_id::text FROM chunk_index i WHERE " + ScopeDocs.rows("i", cover, byKeys);
                String joined = "SELECT i.chunk_id::text FROM chunk_index i JOIN library_nodes n ON n.node_id = i.volume_node_id WHERE " + ScopeDocs.in(s, byTree);
                assertEquals(strings(c, joined, byTree), strings(c, keyed, byKeys), "rows of " + s);
                List<Object> a = new ArrayList<>(), b = new ArrayList<>();
                assertEquals(strings(c, ScopeDocs.with(s, b) + "SELECT node_id::text FROM docs", b), strings(c, ScopeDocs.with(cover, a) + "SELECT node_id::text FROM docs", a),
                        "documents of " + s);
                List<Object> sumArgs = new ArrayList<>();
                long sum = Long.parseLong(strings(c, "SELECT coalesce(sum(d.passages), 0)::text FROM library_nodes n JOIN chunk_index_documents d ON d.volume_node_id = n.node_id "
                        + "WHERE n.node_type = 'VOLUME' AND " + ScopeDocs.in(s, sumArgs), sumArgs).getFirst());
                assertEquals(sum, ScopeDocs.passages(c, cover, 1_000), "passages of " + s);
                assertEquals(Math.min(4, sum), ScopeDocs.passages(c, cover, 3), "stopped early, " + s);
            }
            c.rollback();
        }
    }
}
