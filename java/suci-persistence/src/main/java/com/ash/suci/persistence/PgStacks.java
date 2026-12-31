// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The Stacks as people browse and arrange them (F-API-01): a node's children with what they hold, who may see a node, and moving a
 * subtree. A move keeps every node's id; roles, key rings and the index follow the subtree; the move is kept in {@code node_moves}.
 * Editions keep the names they were published under, so a Call Number once used by an Edition is never given to another node.
 */
public final class PgStacks {

    /** A node as browsing shows it. */
    public record Node(UUID id, CallNumber callNumber, NodeType type, String name, Instant createdAt, int children, int editions,
            Integer latestVersion, Instant latestAt) {
    }

    public record Moved(UUID moveId, CallNumber from, CallNumber to, int nodes, int roles) {
    }

    public static final class Refused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public Refused(String message) {
            super(message);
        }
    }

    private static final String NODE = "SELECT n.node_id, n.call_number, n.node_type, n.display_name, n.created_at, "
            + "(SELECT count(*) FROM library_nodes k WHERE k.ltree_path ~ (n.ltree_path::text || '.*{1}')::lquery), "
            + "(SELECT count(*) FROM catalog_cards c WHERE c.volume_node_id = n.node_id), "
            + "(SELECT max(version_num) FROM catalog_cards c WHERE c.volume_node_id = n.node_id), "
            + "(SELECT max(committed_at) FROM catalog_cards c WHERE c.volume_node_id = n.node_id) FROM library_nodes n ";

    private final DataSource ds;

    public PgStacks(DataSource ds) {
        this.ds = ds;
    }

    public Optional<Node> node(CallNumber cn) {
        List<Node> one = query(NODE + "WHERE n.call_number = ?", cn.toString());
        return one.isEmpty() ? Optional.empty() : Optional.of(one.getFirst());
    }

    /**
     * Whether a node has this Call Number, by one index probe and nothing else: {@link #node} also counts a node's children and Editions,
     * which would make an existing hidden node measurably slower to refuse than one that does not exist.
     */
    public boolean exists(CallNumber cn) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM library_nodes WHERE call_number = ?)")) {
            bind(ps, cn.toString());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** The children of a node in name order (null: the Libraries), after {@code after} (a Call Number) for paging. */
    public List<Node> children(CallNumber parent, String after, int limit) {
        return children(parent, after, limit, 0);
    }

    /**
     * {@link #children(CallNumber, String, int)}, skipping the first {@code offset} of them: one browse reads its batches this way, so each
     * batch follows the last in the same order (leakage v11 ruling 6).
     */
    public List<Node> children(CallNumber parent, String after, int limit, int offset) {
        if (parent == null) {
            return query(NODE + "WHERE nlevel(n.ltree_path) = 1 AND n.call_number > ? ORDER BY n.call_number LIMIT ? OFFSET ?", after == null ? "" : after,
                    limit, offset);
        }
        return query(NODE + "WHERE n.ltree_path ~ (?::text || '.*{1}')::lquery AND n.call_number > ? ORDER BY n.display_name, n.call_number LIMIT ? OFFSET ?",
                parent.ltree(), after == null ? "" : after, limit, offset);
    }

    /**
     * Of {@code nodes}, those where {@code principal} (or a group it is in) holds a role now, at or below the node: a person may browse
     * down to where they have access, and never sees a branch where they have none.
     */
    public Set<CallNumber> reachable(String principal, List<CallNumber> nodes) {
        Set<CallNumber> out = new HashSet<>();
        if (nodes.isEmpty()) {
            return out;
        }
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT " + REACH.formatted("?::ltree"))) {
            Array ids = ids(c, principal);
            for (CallNumber n : nodes) {
                bind(ps, ids, n.ltree(), n.ltree(), ids, n.ltree(), n.ltree(), ids, n.ltree(), principal, n.ltree());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getBoolean(1)) {
                        out.add(n);
                    }
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read roles: " + e.getMessage(), e);
        }
    }

    /**
     * Of {@code nodes}, those every one of {@code principals} may see (an agent and the people behind it: it sees a node only where they
     * all do). Empty when no principal is named.
     */
    public Set<CallNumber> reachableByAll(List<String> principals, List<CallNumber> nodes) {
        Set<CallNumber> out = new HashSet<>();
        if (nodes.isEmpty() || principals.isEmpty()) {
            return out;
        }
        // every principal is asked about every node, whatever the others answered: the work does not depend on what is hidden
        List<CallNumber> all = List.copyOf(nodes);
        out.addAll(all);
        for (String p : principals) {
            Set<CallNumber> seen = reachable(p, all);
            out.retainAll(seen);
        }
        return out;
    }

    /** How many children of a node every one of {@code principals} may see; none when no principal is named. */
    public int reachableChildrenByAll(List<String> principals, CallNumber node) {
        if (principals.isEmpty()) {
            return 0;
        }
        StringBuilder sql = new StringBuilder("SELECT count(*) FROM library_nodes k WHERE k.ltree_path ~ (?::text || '.*{1}')::lquery");
        for (int i = 0; i < principals.size(); i++) {
            sql.append(" AND ").append(REACH.formatted("k.ltree_path"));
        }
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql.toString())) {
            List<Object> args = new ArrayList<>();
            args.add(node.ltree());
            for (String p : principals) {
                Array ids = ids(c, p);
                args.add(ids);
                args.add(ids);
                args.add(ids);
                args.add(p);
            }
            bind(ps, args.toArray());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read roles: " + e.getMessage(), e);
        }
    }

    /** How many children of a node {@code principal} may see: a count never includes a node it hides. */
    public int reachableChildren(String principal, CallNumber node) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM library_nodes k "
                + "WHERE k.ltree_path ~ (?::text || '.*{1}')::lquery AND " + REACH.formatted("k.ltree_path"))) {
            Array ids = ids(c, principal);
            bind(ps, node.ltree(), ids, ids, ids, principal);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read roles: " + e.getMessage(), e);
        }
    }

    /** What a reader sees of a Volume: the Edition in effect now (its version and when it was committed), if there is one. */
    public Optional<Object[]> readerEdition(UUID volume) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT version_num, committed_at FROM catalog_cards "
                + "WHERE card_id = " + ReaderSql.editionNow("?::uuid"))) {
            bind(ps, volume);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new Object[] {rs.getInt(1), rs.getTimestamp(2).toInstant()}) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * Whether a node may be seen by the identities {@code ?::text[]} (a principal and its groups): a role or a direct ALLOW at, above or
     * below it (or a role over the whole installation), no READ DENY at or above it, and no wall around it that the principal ({@code ?::text},
     * the fourth parameter) is outside of. {@code %1$s} is the node's path.
     */
    static final String REACH = "(EXISTS (SELECT 1 FROM role_assignments r WHERE r.principal_id = ANY(?) AND r.tx_to IS NULL AND r.valid_from <= now() "
            + "AND (r.valid_to IS NULL OR r.valid_to > now()) AND (r.scope_path <@ %1$s OR r.scope_path @> %1$s OR nlevel(r.scope_path) = 0)) "
            + "OR EXISTS (SELECT 1 FROM library_acl_history a JOIN library_nodes an ON an.node_id = a.node_id WHERE a.principal_id = ANY(?) "
            + "AND a.effect = 'ALLOW' AND a.tx_to IS NULL AND a.valid_from <= now() AND (a.valid_to IS NULL OR a.valid_to > now()) "
            + "AND (an.ltree_path <@ %1$s OR an.ltree_path @> %1$s))) "
            + "AND NOT EXISTS (SELECT 1 FROM library_acl_history a JOIN library_nodes an ON an.node_id = a.node_id WHERE a.principal_id = ANY(?) "
            + "AND a.effect = 'DENY' AND a.permission = 'READ' AND a.tx_to IS NULL AND a.valid_from <= now() AND (a.valid_to IS NULL OR a.valid_to > now()) "
            + "AND an.ltree_path @> %1$s) "
            // S17 ruling 1: a node inside a wall the principal is outside of is missing from the Stacks too, whatever role reaches it
            + "AND NOT EXISTS (SELECT 1 FROM walled_paths(?::text, now(), now()) w WHERE w.ltree_path @> %1$s)";

    /** The principal and the groups it is in now, followed through nested groups as access control follows them. */
    static Array ids(Connection c, String principal) throws SQLException {
        List<String> ids = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("WITH RECURSIVE ids(id, depth) AS (SELECT ?::text, 0 UNION SELECT g.group_id, ids.depth + 1 "
                + "FROM group_members g JOIN ids ON g.member_id = ids.id WHERE g.tx_to IS NULL AND g.valid_from <= now() "
                + "AND (g.valid_to IS NULL OR g.valid_to > now()) AND ids.depth < " + PgAccessControl.MAX_GROUP_DEPTH + ") SELECT DISTINCT id FROM ids")) {
            bind(ps, principal);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getString(1));
                }
            }
        }
        return c.createArrayOf("text", ids.toArray());
    }

    /** Whether an Edition was ever published under this exact Call Number (then no other node may take it). */
    public boolean nameUsedByEditions(CallNumber cn) {
        try (Connection c = ds.getConnection()) {
            return used(c, cn);
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private static boolean used(Connection c, CallNumber cn) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM catalog_cards WHERE edition_dn LIKE ? ESCAPE '\\')")) {
            bind(ps, cn.toString().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "@%");
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /** Whether any Edition was published in the subtree. */
    public boolean editionsUnder(CallNumber cn) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM catalog_cards cc "
                + "JOIN library_nodes v ON v.node_id = cc.volume_node_id WHERE v.ltree_path <@ ?::ltree)")) {
            bind(ps, cn.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * Whether moving {@code node} under {@code newParent} would take it out of an OPEN wall (S17 review L1w): a wall around a node strictly
     * above it that does not also cover the new parent. Removing a node from a wall takes two people, so a move may not do it with one, even
     * for an insider. A wall around the node itself, or below it, moves with it.
     */
    public boolean leavesAWall(CallNumber node, CallNumber newParent) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM wall_states s "
                + "JOIN wall_nodes wn ON wn.wall_id = s.wall_id AND wn.valid_from <= now() AND (wn.valid_to IS NULL OR wn.valid_to > now()) AND wn.tx_to IS NULL "
                + "JOIN library_nodes n ON n.node_id = wn.node_id WHERE s.state = 'OPEN' AND s.tx_to IS NULL AND s.valid_from <= now() "
                + "AND (s.valid_to IS NULL OR s.valid_to > now()) AND n.ltree_path @> ?::ltree AND n.ltree_path <> ?::ltree AND NOT n.ltree_path @> ?::ltree)")) {
            bind(ps, node.ltree(), node.ltree(), newParent.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * Moves {@code node} (and everything under it) to {@code to}, within its Library. Checks the shape (a Volume under a Stack, ...), that
     * {@code to} is free and never named an Edition, and that the node is not moved under itself; the caller has checked the rights and
     * the protections. Current role assignments in the subtree follow it (the old rows closed in transaction time, so the database's
     * earlier answers stay on record).
     */
    public Moved move(CallNumber node, CallNumber to, String by) {
        if (node.depth() == 1) {
            throw new Refused("a Library is not moved");
        }
        if (to.depth() == 1 || !to.rdns().getLast().equals(node.rdns().getLast())) {
            throw new Refused("a node moves within its Library: " + node + " cannot go to " + to);
        }
        if (node.contains(to)) {
            throw new Refused("a node cannot move under itself");
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                // one change to a Library's tree at a time, and none while its Editions are committed
                try (PreparedStatement lock = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended('suci-lake-editions:' || l.node_id::text, 0)) "
                        + "FROM library_nodes l WHERE l.call_number = ?")) {
                    bind(lock, new CallNumber(List.of(node.rdns().getLast())).toString());
                    lock.execute();
                }
                // the Shelf rule roots' lock, alone, before any path changes: a rule written at the same time (which takes it shared before it
                // reads its roots' paths) either commits first, and its roots follow the move below, or waits and reads the new paths. Taken
                // before the library_nodes rows, so it never waits on a rule that is itself waiting on those rows.
                try (PreparedStatement roots = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtext('suci.shelf-roots'))")) {
                    roots.execute();
                }
                Row me = row(c, node).orElseThrow(() -> new Refused("there is no node " + node));
                Row parent = row(c, to.parent()).orElseThrow(() -> new Refused("there is no node " + to.parent()));
                if (!me.type.mayBeUnder(parent.type)) {
                    throw new Refused("a " + me.type + " may not sit under a " + parent.type);
                }
                if (row(c, to).isPresent()) {
                    throw new Refused("there is a node at " + to + " already");
                }
                List<Row> subtree = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT node_id, call_number, node_type FROM library_nodes WHERE ltree_path <@ ?::ltree "
                        + "ORDER BY nlevel(ltree_path)")) {
                    bind(ps, node.ltree());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            subtree.add(new Row(rs.getObject(1, UUID.class), CallNumber.parse(rs.getString(2)), NodeType.valueOf(rs.getString(3))));
                        }
                    }
                }
                try (PreparedStatement ps = c.prepareStatement("UPDATE library_nodes SET call_number = ?, ltree_path = ?::ltree, rdn_types = ? WHERE node_id = ?")) {
                    for (Row r : subtree) {
                        CallNumber moved = rebase(r.cn, node, to);
                        if (used(c, moved)) {
                            throw new Refused("Editions were once published as " + moved + "; that name is not given again");
                        }
                        ps.setString(1, moved.toString());
                        ps.setString(2, moved.ltree());
                        ps.setArray(3, c.createArrayOf("text", moved.typesRootFirst().toArray()));
                        ps.setObject(4, r.id);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                // search's scope keys follow the documents, in this transaction: a reader of the old place stops finding them with the commit
                try (PreparedStatement ps = c.prepareStatement("SELECT chunk_index_rekey_under(?)")) {
                    ps.setObject(1, me.id);
                    ps.execute();
                }
                // roles follow the subtree: the rows as they were are closed in transaction time, the same grants reissued at the new place
                int roles;
                try (PreparedStatement ps = c.prepareStatement("WITH old AS (UPDATE role_assignments SET tx_to = now() WHERE tx_to IS NULL AND scope_path <@ ?::ltree "
                        + "RETURNING *) INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, valid_to, granted_by, change_id) "
                        + "SELECT principal_id, role_id, " + rebased("scope_path") + ", valid_from, valid_to, granted_by, change_id FROM old")) {
                    bind(ps, node.ltree(), node.depth(), to.ltree(), to.ltree(), node.depth());
                    roles = ps.executeUpdate();
                }
                for (String table : List.of("key_rings SET scope_path = " + rebased("scope_path") + " WHERE scope_path <@ ?::ltree",
                        "rdf_graphs SET ltree_path = " + rebased("ltree_path") + " WHERE ltree_path <@ ?::ltree",
                        // a Shelf's routing roots and its Volumes by path follow the move, as graphs do (a rule's under is by node)
                        "shelf_rule_roots SET root_path = " + rebased("root_path") + " WHERE root_path <@ ?::ltree",
                        "shelf_volume_index SET path_ord = " + rebased("path_ord") + " WHERE path_ord <@ ?::ltree")) {
                    try (PreparedStatement ps = c.prepareStatement("UPDATE " + table)) {
                        bind(ps, node.depth(), to.ltree(), to.ltree(), node.depth(), node.ltree());
                        ps.executeUpdate();
                    }
                }
                // a rule's under reads where a document is: the Shelf matcher matches the moved documents again. Always written: a rule made
                // while this move runs is not seen here, and the matcher returns at once when no version touches the node.
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO work_queue (kind, partition_key, payload) VALUES ('shelf.rematch', 'shelf.rematch', "
                        + "jsonb_build_object('nodeId', ?::text))")) {
                    bind(ps, me.id.toString());
                    ps.executeUpdate();
                }
                UUID moveId;
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO node_moves (node_id, from_call_number, to_call_number, from_path, to_path, "
                        + "nodes_moved, moved_by) VALUES (?, ?, ?, ?::ltree, ?::ltree, ?, ?) RETURNING move_id")) {
                    bind(ps, me.id, node.toString(), to.toString(), node.ltree(), to.ltree(), subtree.size(), by);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        moveId = rs.getObject(1, UUID.class);
                    }
                }
                try (PreparedStatement ps = c.prepareStatement("SELECT search_off_apply(?)")) {      // moved to where search is off
                    ps.setObject(1, me.id);
                    ps.execute();
                }
                PgReindex.moved(c, me.id, me.type == NodeType.VOLUME && !to.rdns().getFirst().equals(node.rdns().getFirst()));
                c.commit();                                         // the library_nodes trigger bumped the epochs
                return new Moved(moveId, node, to, subtree.size(), roles);
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState())) {
                throw new Refused("the move would put two nodes at one place: " + e.getMessage());
            }
            throw new IllegalStateException("cannot move " + node + ": " + e.getMessage(), e);
        }
    }

    /** A path column rebased onto the new place (parameters: the old depth, the new path, the new path, the old depth). */
    private static String rebased(String column) {
        return "CASE WHEN nlevel(" + column + ") = ? THEN ?::ltree ELSE ?::ltree || subpath(" + column + ", ?) END";
    }

    /** Renames a node's display name (its Call Number is unchanged). */
    public void rename(CallNumber node, String displayName) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("UPDATE library_nodes SET display_name = ? WHERE call_number = ?")) {
            bind(ps, displayName, node.toString());
            if (ps.executeUpdate() != 1) {
                throw new Refused("there is no node " + node);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** {@code cn} (inside {@code from}) as it is once {@code from} is at {@code to}. */
    static CallNumber rebase(CallNumber cn, CallNumber from, CallNumber to) {
        List<CallNumber.Rdn> out = new ArrayList<>(cn.rdns().subList(0, cn.depth() - from.depth()));
        out.addAll(to.rdns());
        return new CallNumber(out);
    }

    private record Row(UUID id, CallNumber cn, NodeType type) {
    }

    private static Optional<Row> row(Connection c, CallNumber cn) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id, call_number, node_type FROM library_nodes WHERE call_number = ? FOR UPDATE")) {
            bind(ps, cn.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new Row(rs.getObject(1, UUID.class), cn, NodeType.valueOf(rs.getString(3)))) : Optional.empty();
            }
        }
    }

    private List<Node> query(String sql, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<Node> out = new ArrayList<>();
                while (rs.next()) {
                    Timestamp latest = rs.getTimestamp(9);
                    out.add(new Node(rs.getObject(1, UUID.class), CallNumber.parse(rs.getString(2)), NodeType.valueOf(rs.getString(3)), rs.getString(4),
                            rs.getTimestamp(5).toInstant(), rs.getInt(6), rs.getInt(7), (Integer) rs.getObject(8), latest == null ? null : latest.toInstant()));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read the Stacks: " + e.getMessage(), e);
        }
    }
}
