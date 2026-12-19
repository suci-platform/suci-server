// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Admin override rows (config_overrides), changed with four eyes through admin_changes (kind setting.change): one administrator proposes a
 * value (or a reset), another approves it, and only then is the row written. Which keys may be changed is the caller's rule.
 */
public final class PgConfigOverrides {

    /** A proposed change, waiting for a second administrator. */
    public record Pending(UUID changeId, String key, String value, boolean reset, String proposedBy, String reason) {
    }

    private final DataSource ds;

    public PgConfigOverrides(DataSource ds) {
        this.ds = ds;
    }

    /** Proposes {@code key = value}, or a reset when {@code value} is null. */
    public UUID propose(String key, String value, String reason, String by) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO admin_changes (kind, payload, proposed_by, reason) "
                + "VALUES ('setting.change', jsonb_build_object('key', ?::text, 'value', ?::text, 'reset', ?::boolean), ?, ?) RETURNING change_id")) {
            bind(ps, key, value, value == null, by, reason == null || reason.isBlank() ? "(no reason given)" : reason);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        } catch (SQLException e) {
            throw new IllegalArgumentException("the change was not recorded: " + e.getMessage(), e);
        }
    }

    /** Approves and applies a proposed change; refused for its own proposer (four eyes) or a change no longer proposed. */
    public void approve(UUID changeId, String by) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                String key, value, proposer;
                boolean reset;
                try (PreparedStatement ps = c.prepareStatement("SELECT payload->>'key', payload->>'value', (payload->>'reset')::boolean, proposed_by "
                        + "FROM admin_changes WHERE change_id = ? AND kind = 'setting.change' AND state = 'PROPOSED' FOR UPDATE")) {
                    bind(ps, changeId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new IllegalArgumentException("no proposed setting change " + changeId);
                        }
                        key = rs.getString(1);
                        value = rs.getString(2);
                        reset = rs.getBoolean(3);
                        proposer = rs.getString(4);
                    }
                }
                if (proposer.equals(by)) {
                    throw new IllegalArgumentException("four eyes: " + by + " proposed this change and may not approve it");
                }
                exec(c, "UPDATE config_overrides SET tx_to = now() WHERE key = ? AND tx_to IS NULL", key);
                if (!reset) {
                    exec(c, "INSERT INTO config_overrides (key, value, proposed_by, approved_by, change_id) VALUES (?, ?, ?, ?, ?)", key, value, proposer, by, changeId);
                }
                exec(c, "UPDATE admin_changes SET state = 'APPLIED', decided_by = ?, decided_at = now(), applied_at = now() WHERE change_id = ?", by, changeId);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalArgumentException("the change was not applied: " + e.getMessage(), e);
        }
    }

    /** The rows in force whose key starts with {@code prefix} (e.g. {@code console.}). */
    public Map<String, String> current(String prefix) {
        Map<String, String> out = new LinkedHashMap<>();
        query("SELECT key, value FROM config_overrides WHERE tx_to IS NULL AND key LIKE ? ORDER BY key", rs -> out.put(rs.getString(1), rs.getString(2)), prefix + "%");
        return out;
    }

    public List<Pending> pending() {
        List<Pending> out = new ArrayList<>();
        query("SELECT change_id, payload->>'key', payload->>'value', (payload->>'reset')::boolean, proposed_by, reason FROM admin_changes "
                + "WHERE kind = 'setting.change' AND state = 'PROPOSED' ORDER BY proposed_at", rs -> out.add(new Pending(rs.getObject(1, UUID.class),
                rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getString(5), rs.getString(6))));
        return out;
    }

    interface Row {
        void read(ResultSet rs) throws SQLException;
    }

    private void query(String sql, Row row, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    row.read(rs);
                }
            }
        } catch (SQLException e) {
            throw new IllegalArgumentException("settings storage failed: " + e.getMessage(), e);
        }
    }

    private static void exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            ps.executeUpdate();
        }
    }
}
