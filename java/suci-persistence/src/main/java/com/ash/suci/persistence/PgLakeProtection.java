// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

/**
 * Which write protection the lake gives Editions under a node (F-LAKE-03; {@code lake_protection_policies}): the strictest requirement on
 * the path decides, so a Wing's requirement holds for every Stack and Volume in it. A requirement is never loosened where Editions are.
 */
public final class PgLakeProtection {

    public enum Mode { OBJECT_LOCK, AUDIT_TRAIL }

    /** What applies at a node, and the nodes whose requirements make it so. */
    public record Policy(Mode mode, Integer retainDays, List<String> requiredAt) {
        public static final Policy DEFAULT = new Policy(Mode.AUDIT_TRAIL, null, List.of());

        /** Whether {@code other} protects less than this. */
        public boolean looserThan(Policy other) {
            if (other.mode == Mode.OBJECT_LOCK && mode != Mode.OBJECT_LOCK) {
                return true;
            }
            return mode == Mode.OBJECT_LOCK && other.mode == Mode.OBJECT_LOCK && retainDays < other.retainDays;
        }
    }

    /** A change that would loosen protection over Editions already published, or is not well formed. */
    public static final class Refused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public Refused(String message) {
            super(message);
        }
    }

    private final DataSource ds;

    public PgLakeProtection(DataSource ds) {
        this.ds = ds;
    }

    public Policy at(CallNumber node) {
        try (Connection c = ds.getConnection()) {
            return at(c, node);
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read lake protection: " + e.getMessage(), e);
        }
    }

    private static Policy at(Connection c, CallNumber node) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT p.mode, p.retain_days, n.call_number FROM lake_protection_policies p "
                + "JOIN library_nodes n USING (node_id) WHERE n.ltree_path @> ?::ltree ORDER BY nlevel(n.ltree_path)")) {
            bind(ps, node.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                Mode mode = Mode.AUDIT_TRAIL;
                Integer days = null;
                List<String> by = new ArrayList<>();
                while (rs.next()) {
                    if (Mode.valueOf(rs.getString(1)) == Mode.OBJECT_LOCK) {
                        mode = Mode.OBJECT_LOCK;
                        days = days == null ? rs.getInt(2) : Math.max(days, rs.getInt(2));
                        by.add(rs.getString(3));
                    }
                }
                return new Policy(mode, days, List.copyOf(by));
            }
        }
    }

    /** This node's own requirement (not inherited), or null when it states none. */
    public Policy own(CallNumber node) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT p.mode, p.retain_days FROM lake_protection_policies p "
                + "JOIN library_nodes n USING (node_id) WHERE n.call_number = ?")) {
            bind(ps, node.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Policy(Mode.valueOf(rs.getString(1)), (Integer) rs.getObject(2), List.of(node.toString())) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read lake protection: " + e.getMessage(), e);
        }
    }

    /**
     * Sets this node's own requirement ({@code mode} null: removes it). Refused when what would then apply at the node protects less than
     * now and Editions exist under it.
     */
    public Policy set(CallNumber node, Mode mode, Integer retainDays, String by) {
        if (mode == Mode.OBJECT_LOCK && (retainDays == null || retainDays < 1 || retainDays > 36500)) {
            throw new Refused("Object Lock needs a retention of 1 to 36500 days");
        }
        if (mode != Mode.OBJECT_LOCK && retainDays != null) {
            throw new Refused("a retention is given only with Object Lock");
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                // the same lock as the Library's commits: no Edition is published under the node while its protection changes
                try (PreparedStatement lock = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended('suci-lake-editions:' || l.node_id::text, 0)) "
                        + "FROM library_nodes n JOIN library_nodes l ON l.ltree_path = subpath(n.ltree_path, 0, 1) WHERE n.call_number = ?")) {
                    bind(lock, node.toString());
                    try (ResultSet rs = lock.executeQuery()) {
                        if (!rs.next()) {
                            throw new Refused("there is no node " + node);
                        }
                    }
                }
                Policy before = at(c, node);
                if (mode == null) {
                    exec(c, "DELETE FROM lake_protection_policies WHERE node_id = (SELECT node_id FROM library_nodes WHERE call_number = ?)", node.toString());
                } else {
                    exec(c, "INSERT INTO lake_protection_policies (node_id, mode, retain_days, set_by) SELECT node_id, ?, ?, ? FROM library_nodes "
                            + "WHERE call_number = ? ON CONFLICT (node_id) DO UPDATE SET mode = EXCLUDED.mode, retain_days = EXCLUDED.retain_days, "
                            + "set_by = EXCLUDED.set_by, set_at = now()", mode.name(), retainDays, by, node.toString());
                }
                Policy after = at(c, node);
                if (after.looserThan(before) && editionsUnder(c, node)) {
                    throw new Refused("Editions under " + node + " were published with " + describe(before) + "; it cannot be loosened to " + describe(after));
                }
                c.commit();
                return after;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot set lake protection: " + e.getMessage(), e);
        }
    }

    public static String describe(Policy p) {
        return p.mode() == Mode.OBJECT_LOCK ? "Object Lock for " + p.retainDays() + " days" : "the audit trail";
    }

    private static boolean editionsUnder(Connection c, CallNumber node) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM catalog_cards cc JOIN library_nodes v ON v.node_id = cc.volume_node_id "
                + "WHERE v.ltree_path <@ ?::ltree)")) {
            bind(ps, node.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    private static void exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            ps.executeUpdate();
        }
    }
}
