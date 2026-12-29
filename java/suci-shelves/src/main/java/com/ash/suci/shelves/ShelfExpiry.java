// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The {@code shelf.expire} work: a Study Table's expiry, queued for the moment it falls due, claimed by one node at a time ({@code FOR UPDATE
 * SKIP LOCKED}; a dead node's claim runs out). Each one calls {@link PgShelves#expire}, which closes the version and the shares only if the
 * Study Table is still due, so a row queued before its expiry was moved later does nothing. {@link #sweep} beside it expires whatever is due
 * without a row, so a lost row never keeps a Study Table open.
 */
public final class ShelfExpiry {

    private final DataSource ds;
    private final PgShelves shelves;
    private final String node;

    public ShelfExpiry(DataSource ds, PgShelves shelves, String node) {
        this.ds = ds;
        this.shelves = shelves;
        this.node = node;
    }

    /** Runs the due {@code shelf.expire} work, at most {@code most} rows; how many rows it finished. */
    public int runDue(int most, Duration ttl) {
        int done = 0;
        for (int i = 0; i < most; i++) {
            Long work = null;
            UUID shelf = null;
            try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("UPDATE work_queue SET state = 'CLAIMED', claimed_by = ?, "
                    + "attempts = attempts + 1, claim_expires = now() + make_interval(secs => ?) WHERE work_id = (SELECT work_id FROM work_queue WHERE kind = ? "
                    + "AND ((state = 'READY' AND available_at <= now()) OR (state = 'CLAIMED' AND claim_expires < now())) ORDER BY available_at, work_id "
                    + "LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING work_id, payload ->> 'shelfId'")) {
                ps.setString(1, node);
                ps.setDouble(2, ttl.toMillis() / 1000.0);
                ps.setString(3, ShelfVocabulary.EXPIRE_WORK);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        work = rs.getLong(1);
                        shelf = UUID.fromString(rs.getString(2));
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("the Study Table expiries could not be read", e);
            }
            if (work == null) {
                break;
            }
            String error = null;
            try {
                shelves.expire(shelf);
            } catch (RuntimeException e) {
                error = "The Study Table could not be expired and will be tried again.";
            }
            finish(work, error);
            done++;
        }
        return done;
    }

    /** Expires every Study Table that is due, row or no row; how many it closed. */
    public int sweep() {
        return shelves.expireDue();
    }

    private void finish(long work, String error) {
        String sql = error == null
                ? "UPDATE work_queue SET state = 'DONE', finished_at = now(), claim_expires = NULL, error = NULL WHERE work_id = ? AND claimed_by = ?"
                // tried again a minute later; the sweep expires it meanwhile if it can
                : "UPDATE work_queue SET state = 'READY', claimed_by = NULL, claim_expires = NULL, available_at = now() + interval '1 minute', error = ? "
                        + "WHERE work_id = ? AND claimed_by = ?";
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            if (error != null) {
                ps.setString(i++, error);
            }
            ps.setLong(i++, work);
            ps.setString(i, node);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("the Study Table expiry could not be finished", e);
        }
    }
}
