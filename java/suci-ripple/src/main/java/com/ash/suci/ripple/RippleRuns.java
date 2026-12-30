// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * A ripple run, whole, for {@code ripple.oversee} alone (S16 §5 {@code GET /api/v1/ripples/{cardId}}): its state, whether it was truncated and
 * how many edges a read boundary withheld. Anyone else, and every agent, gets the 404 of a missing run, word for word. Keeps no state.
 */
public final class RippleRuns {

    private final DataSource ds;

    public RippleRuns(DataSource ds) {
        this.ds = ds;
    }

    /** The run of this published Edition. */
    public RippleRun get(Reader r, UUID card) {
        try (Connection c = ds.getConnection()) {
            RippleRun run = byCard(c, card);
            if (!r.oversee() || r.agent() || run == null) {
                throw RippleException.noRun();
            }
            return run;
        } catch (SQLException e) {
            throw new IllegalStateException("The ripple could not be read.", e);
        }
    }

    static RippleRun byCard(Connection c, UUID card) throws SQLException {
        return one(c, "card_id", card);
    }

    static RippleRun byId(Connection c, UUID run) throws SQLException {
        return one(c, "run_id", run);
    }

    private static RippleRun one(Connection c, String column, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT run_id, card_id, previous_card_id, diff_id, log_position, state, truncated, withheld, "
                + "started_at, finished_at FROM ripple_runs WHERE " + (column.equals("run_id") ? "run_id" : "card_id") + " = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Timestamp s = rs.getTimestamp(9), f = rs.getTimestamp(10);
                return new RippleRun(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                        rs.getLong(5), RunState.valueOf(rs.getString(6)), rs.getBoolean(7), rs.getInt(8), s == null ? null : s.toInstant(),
                        f == null ? null : f.toInstant());
            }
        }
    }
}
