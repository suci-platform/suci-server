// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * What every search lane needs of a reader's scope (S11 search speed §4), read from the reader's own rule and the documents in it only: never
 * from passages outside it, and never cached (a cache keyed on the tree would miss whenever anyone made a node, and a hidden change would then
 * show in the reader's timing).
 */
final class ScopeDocs {

    private ScopeDocs() {
    }

    /**
     * Passages in scope, summed from {@code chunk_index_documents.passages}; stops counting past {@code most}, and then returns
     * {@code most + 1}. Only the scope's own documents are read.
     */
    static long passages(Connection c, SubtreeScope scope, long most) throws SQLException {
        if (scope.allowed().isEmpty()) {
            return 0;
        }
        List<Object> args = new ArrayList<>();
        String sql = "SELECT d.passages FROM library_nodes n JOIN chunk_index_documents d ON d.volume_node_id = n.node_id WHERE n.node_type = 'VOLUME' AND "
                + in(scope, args) + " AND d.passages > 0";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, 1, args);
            ps.setFetchSize(1_000);                                   // read as needed, in a transaction: a wide scope stops early
            long sum = 0;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sum += rs.getInt(1);
                    if (sum > most) {
                        return most + 1;
                    }
                }
            }
            return sum;
        }
    }

    /**
     * {@code WITH docs AS MATERIALIZED (SELECT n.node_id FROM library_nodes n WHERE n.node_type = 'VOLUME' AND <scope>)}, with a trailing
     * space; its arguments are added to {@code args}. A statement that starts with it tests the scope, its denials too, once per document.
     */
    static String with(SubtreeScope scope, List<Object> args) {
        return "WITH docs AS MATERIALIZED (SELECT n.node_id FROM library_nodes n WHERE n.node_type = 'VOLUME' AND " + in(scope, args) + ") ";
    }

    /**
     * The node {@code n} is under an allowed subtree and under no denied one; its arguments are added to {@code args}. An empty scope admits
     * nothing.
     */
    static String in(SubtreeScope s, List<Object> args) {
        if (s.allowed().isEmpty()) {
            return "FALSE";
        }
        String one = "n.ltree_path <@ ?::ltree";
        s.allowed().forEach(a -> args.add(a.ltree()));
        String allowed = "(" + s.allowed().stream().map(a -> one).collect(Collectors.joining(" OR ")) + ")";
        if (s.denied().isEmpty()) {
            return allowed;
        }
        args.add(s.denied().stream().map(CallNumber::ltree).collect(Collectors.joining(",", "{", "}")));
        return allowed + " AND NOT n.ltree_path <@ ANY (?::ltree[])";
    }

    /** Whether the scope is whole Libraries with nothing denied, decided from the rule's shape alone: then the Library is the only filter. */
    static boolean wholeLibraries(SubtreeScope s) {
        return !s.allowed().isEmpty() && s.denied().isEmpty() && s.allowed().stream().allMatch(a -> a.depth() == 1);
    }

    /**
     * The Libraries the scope's allowed subtrees are in ({@code chunk_index.library_id}), so a statement plans and reads those partitions only.
     * From the rule's roots alone: what is under them is not read.
     */
    static List<UUID> libraries(Connection c, SubtreeScope s) throws SQLException {
        List<UUID> out = new ArrayList<>();
        if (s.allowed().isEmpty()) {
            return out;
        }
        String roots = s.allowed().stream().map(a -> a.ltree().split("\\.", 2)[0]).distinct().collect(Collectors.joining(",", "{", "}"));
        try (PreparedStatement ps = c.prepareStatement("SELECT l.node_id FROM library_nodes l WHERE l.ltree_path = ANY (?::ltree[]) ORDER BY l.node_id")) {
            ps.setString(1, roots);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getObject(1, UUID.class));
                }
            }
        }
        return out;
    }

    static void bind(PreparedStatement ps, int from, List<Object> args) throws SQLException {
        for (Object a : args) {
            ps.setObject(from++, a);
        }
    }
}
