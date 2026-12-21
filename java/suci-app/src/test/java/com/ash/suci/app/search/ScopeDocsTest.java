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
            List<UUID> both = new ArrayList<>(List.of(bank, other));
            both.sort(null);
            assertEquals(both, ScopeDocs.libraries(c, scope(List.of("ou=Ops,o=Bank", "ou=X,o=Other"), List.of())));
            assertEquals(List.of(), ScopeDocs.libraries(c, scope(List.of(), List.of())));
        }
        assertTrue(ScopeDocs.wholeLibraries(scope(List.of("o=Bank", "o=Other"), List.of())));
        assertFalse(ScopeDocs.wholeLibraries(scope(List.of("o=Bank"), List.of("ou=Ops,o=Bank"))), "a denial needs the per-document test");
        assertFalse(ScopeDocs.wholeLibraries(scope(List.of("ou=Ops,o=Bank"), List.of())));
        assertFalse(ScopeDocs.wholeLibraries(scope(List.of(), List.of())));
    }
}
