// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import com.ash.suci.core.directory.Directory;
import com.ash.suci.core.directory.DirectoryException;
import com.ash.suci.core.directory.DirectoryNode;
import com.ash.suci.core.directory.NodeType;

import com.ash.suci.core.CallNumber;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The {@link Directory} on PostgreSQL ({@code suci.library_nodes}). A node is added under an existing parent of a type that may hold it; a Library is the only
 * root. Reading a subtree is one indexed {@code ltree} query. Safe on every cluster node at once: the database's unique keys decide a race.
 */
public final class PgDirectory implements Directory {

    private static final String COLUMNS = "node_id, call_number, ltree_path::text, rdn_types, node_type, display_name, created_at";

    private final DataSource ds;

    public PgDirectory(DataSource ds) {
        this.ds = ds;
    }

    @Override
    public DirectoryNode add(CallNumber cn, NodeType type, String displayName) {
        if (displayName == null || displayName.isBlank()) {
            throw new DirectoryException("a display name is required: " + cn);
        }
        CallNumber parent = cn.parent();
        if (parent == null && type != NodeType.LIBRARY) {
            throw new DirectoryException("only a LIBRARY is a root: " + cn);
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                if (parent != null) {
                    DirectoryNode p = find(c, parent, true).orElseThrow(() -> new DirectoryException("no parent " + parent + " for " + cn));
                    if (!type.mayBeUnder(p.type())) {
                        throw new DirectoryException("a " + type + " may not sit under a " + p.type() + ": " + cn);
                    }
                }
                DirectoryNode node;
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES (?, ?::ltree, ?, ?, ?) "
                                + "ON CONFLICT DO NOTHING RETURNING " + COLUMNS)) {
                    ps.setString(1, cn.toString());
                    ps.setString(2, cn.ltree());
                    ps.setArray(3, c.createArrayOf("text", cn.typesRootFirst().toArray()));
                    ps.setString(4, type.name());
                    ps.setString(5, displayName);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new DirectoryException("already in the Directory: " + cn);
                        }
                        node = row(rs);
                    }
                }
                c.commit();
                return node;
            } catch (RuntimeException | SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new DirectoryException("cannot add " + cn + ": " + e.getMessage(), e);
        }
    }

    @Override
    public Optional<DirectoryNode> find(CallNumber cn) {
        try (Connection c = ds.getConnection()) {
            return find(c, cn, false);
        } catch (SQLException e) {
            throw new DirectoryException("cannot read " + cn + ": " + e.getMessage(), e);
        }
    }

    @Override
    public List<DirectoryNode> subtree(CallNumber cn) {
        return query("SELECT " + COLUMNS + " FROM library_nodes WHERE ltree_path <@ ?::ltree ORDER BY ltree_path", cn.ltree());
    }

    @Override
    public List<DirectoryNode> children(CallNumber cn) {
        return query("SELECT " + COLUMNS + " FROM library_nodes WHERE ltree_path <@ ?::ltree AND nlevel(ltree_path) = ? ORDER BY ltree_path",
                cn.ltree(), cn.depth() + 1);
    }

    private Optional<DirectoryNode> find(Connection c, CallNumber cn, boolean lock) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS + " FROM library_nodes WHERE ltree_path = ?::ltree" + (lock ? " FOR SHARE" : ""))) {
            ps.setString(1, cn.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(row(rs)) : Optional.empty();
            }
        }
    }

    private List<DirectoryNode> query(String sql, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            List<DirectoryNode> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(row(rs));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new DirectoryException("cannot read the Directory: " + e.getMessage(), e);
        }
    }

    private static DirectoryNode row(ResultSet rs) throws SQLException {
        Array types = rs.getArray(4);
        List<String> rootFirst = Arrays.asList((String[]) types.getArray());
        CallNumber cn = CallNumber.fromLtree(rs.getString(3), rootFirst);
        if (!cn.toString().equals(rs.getString(2))) {
            throw new SQLException("row disagrees with itself: " + rs.getString(2) + " vs path " + rs.getString(3));
        }
        return new DirectoryNode((UUID) rs.getObject(1), cn, NodeType.valueOf(rs.getString(5)), rs.getString(6),
                rs.getTimestamp(7).toInstant());
    }
}
