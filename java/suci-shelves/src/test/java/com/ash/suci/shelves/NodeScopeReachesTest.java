// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@link NodeScope#reaches} (S13 Tier C): for random scopes, a node passes exactly when something at or below it is covered, so a membership
 * read that skips the other member nodes skips only nodes with nothing visible below them.
 */
class NodeScopeReachesTest {

    static ShelfTestDatabase db;
    static final List<CallNumber> NODES = new ArrayList<>();

    @BeforeAll
    static void build() throws SQLException {
        db = ShelfTestDatabase.create();
        CallNumber root = CallNumber.parse("o=Bank");
        NODES.add(root);
        for (String x : new String[] {"b", "bb", "B", "a"}) {
            CallNumber w = root.child("ou", x);
            NODES.add(w);
            for (String y : new String[] {"b", "b0", "c"}) {
                CallNumber s = w.child("ou", y);
                NODES.add(s);
                for (String z : new String[] {"b", "B"}) {
                    NODES.add(s.child("cn", z));
                }
            }
        }
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE reach_paths (p ltree PRIMARY KEY)");
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO reach_paths VALUES (?::ltree)")) {
                for (CallNumber n : NODES) {
                    ps.setString(1, n.ltree());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void aNodeIsReachedExactlyWhenSomethingAtOrBelowItIsCovered() throws SQLException {
        Random r = new Random(17);
        for (int run = 0; run < 300; run++) {
            List<CallNumber> allowed = new ArrayList<>(), denied = new ArrayList<>();
            for (int k = r.nextInt(3) + 1; k > 0; k--) {
                allowed.add(NODES.get(r.nextInt(NODES.size())));
            }
            for (int k = r.nextInt(4); k > 0; k--) {
                denied.add(NODES.get(r.nextInt(NODES.size())));
            }
            NodeScope s = NodeScope.of(allowed, denied);
            Set<String> expected = new TreeSet<>();
            for (CallNumber n : NODES) {
                if (NODES.stream().anyMatch(d -> n.contains(d) && s.covers(d))) {
                    expected.add(n.ltree());
                }
            }
            assertEquals(expected, select(s.reaches("p")), "allowed " + allowed + " denied " + denied);
        }
        assertEquals(NODES.size(), select(NodeScope.ALL.reaches("p")).size());
        assertEquals(Set.of(), select(NodeScope.NONE.reaches("p")));
    }

    static Set<String> select(String cond) throws SQLException {
        Set<String> out = new TreeSet<>();
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT p::text FROM reach_paths WHERE " + cond)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }
}
