// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Version state changes, in the caller's transaction: a change is the open row closed and a new one written, never an update. The backfill
 * (S13 §2) ends with {@link #activate}; a rule changed again while its backfill runs calls {@link #abandon} first.
 */
public final class ShelfVersions {

    private static final String COLUMNS = "shelf_id, version, name, description, mode, rule, rule_sha256, compiled_for, expires_at, created_by";

    private ShelfVersions() {
    }

    /**
     * Makes the PENDING {@code version} ACTIVE and the ACTIVE one SUPERSEDED, at once, so readers see the old rule until this commits and never
     * a half-built one. False (and nothing written) when that version is no longer the PENDING one.
     */
    public static boolean activate(Connection c, UUID shelf, int version) throws SQLException {
        if (!lockPending(c, shelf, version)) {
            return false;
        }
        replace(c, shelf, "state = 'ACTIVE'", "SUPERSEDED", "NULL");
        replace(c, shelf, "state = 'PENDING'", "ACTIVE", "now()");
        try (PreparedStatement ps = c.prepareStatement("UPDATE shelf_backfills SET state = 'DONE', finished_at = now() WHERE shelf_id = ? AND version = ? AND state = 'RUNNING'")) {
            ps.setObject(1, shelf);
            ps.setInt(2, version);
            ps.executeUpdate();
        }
        return true;
    }

    /** Abandons the PENDING version, if there is one, and its backfill; false when there was none. */
    public static boolean abandon(Connection c, UUID shelf) throws SQLException {
        Integer v = null;
        try (PreparedStatement ps = c.prepareStatement("SELECT version FROM shelf_versions WHERE shelf_id = ? AND state = 'PENDING' AND tx_to IS NULL FOR UPDATE")) {
            ps.setObject(1, shelf);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    v = rs.getInt(1);
                }
            }
        }
        if (v == null) {
            return false;
        }
        replace(c, shelf, "state = 'PENDING'", "ABANDONED", "NULL");
        try (PreparedStatement ps = c.prepareStatement("UPDATE shelf_backfills SET state = 'ABANDONED', finished_at = now() WHERE shelf_id = ? AND version = ? AND state = 'RUNNING'")) {
            ps.setObject(1, shelf);
            ps.setInt(2, v);
            ps.executeUpdate();
        }
        return true;
    }

    private static boolean lockPending(Connection c, UUID shelf, int version) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM shelf_versions WHERE shelf_id = ? AND version = ? AND state = 'PENDING' AND tx_to IS NULL FOR UPDATE")) {
            ps.setObject(1, shelf);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Closes the open rows matching {@code where} and writes each again with {@code state} (and {@code active_from}: an SQL expression, or NULL
     * to keep the old one). SUPERSEDED and ABANDONED rows are written closed, so a retired Shelf is one with no open version.
     */
    static void replace(Connection c, UUID shelf, String where, String state, String activeFrom) throws SQLException {
        boolean terminal = state.equals("SUPERSEDED") || state.equals("ABANDONED");
        try (PreparedStatement ps = c.prepareStatement("WITH old AS (UPDATE shelf_versions SET tx_to = now() WHERE shelf_id = ? AND tx_to IS NULL AND " + where
                + " RETURNING " + COLUMNS + ", active_from, valid_from) INSERT INTO shelf_versions (" + COLUMNS + ", state, active_from, valid_from, tx_from, tx_to) "
                + "SELECT " + COLUMNS + ", ?, " + ("NULL".equals(activeFrom) ? "old.active_from" : activeFrom) + ", old.valid_from, "
                + "now(), " + (terminal ? "now() + interval '1 microsecond'" : "NULL") + " FROM old")) {
            ps.setObject(1, shelf);
            ps.setString(2, state);
            ps.executeUpdate();
        }
    }
}
