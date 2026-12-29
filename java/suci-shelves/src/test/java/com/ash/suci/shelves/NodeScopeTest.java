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
 * The scope as index ranges: for random scopes over a tree whose labels share prefixes and differ in case and length, the ranges select exactly
 * what {@link NodeScope#covers} does, and the Java order of paths is PostgreSQL's ltree order.
 */
class NodeScopeTest {

    static ShelfTestDatabase db;
    static final List<CallNumber> NODES = new ArrayList<>();
    static final String[] LABELS = {"b", "b0", "bb", "B", "a", "b_", "b z", "é", "c"};

    @BeforeAll
    static void build() throws SQLException {
        db = ShelfTestDatabase.create();
        CallNumber root = CallNumber.parse("o=Bank");
        NODES.add(root);
        for (String x : LABELS) {
            CallNumber w = root.child("ou", x);
            NODES.add(w);
            for (String y : LABELS) {
                CallNumber s = w.child("ou", y);
                NODES.add(s);
                for (String z : new String[] {"b", "bb", "B"}) {
                    NODES.add(s.child("cn", z));
                }
            }
        }
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE scope_paths (p ltree PRIMARY KEY)");
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO scope_paths VALUES (?::ltree)")) {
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
    void rangesSelectExactlyWhatTheScopeCovers() throws SQLException {
        Random r = new Random(13);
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
            NODES.stream().filter(s::covers).forEach(n -> expected.add(n.ltree()));
            assertEquals(expected, select(s.sql("p")), "allowed " + allowed + " denied " + denied);
        }
        assertEquals(NODES.size(), select(NodeScope.ALL.sql("p")).size());
        assertEquals(Set.of(), select(NodeScope.NONE.sql("p")));
    }

    @Test
    void theJavaOrderIsLtreeOrder() throws SQLException {
        List<String> db = new ArrayList<>();
        try (Connection c = NodeScopeTest.db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT p::text AS t FROM scope_paths ORDER BY scope_paths.p")) {
            while (rs.next()) {
                db.add(rs.getString(1));
            }
        }
        List<String> java = new ArrayList<>(NODES.stream().map(CallNumber::ltree).toList());
        java.sort(NodeScope::ltreeOrder);
        assertEquals(db, java);
    }

    static Set<String> select(String cond) throws SQLException {
        Set<String> out = new TreeSet<>();
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT p::text FROM scope_paths WHERE " + cond)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }
}
