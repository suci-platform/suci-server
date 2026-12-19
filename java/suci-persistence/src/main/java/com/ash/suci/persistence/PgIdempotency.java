// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import javax.sql.DataSource;

/**
 * Idempotency keys ({@code idempotency_keys}): a mutating request sent again with the same key, to any node, takes effect once; the
 * retry gets the first answer. The key belongs to the principal; the same key with another request is refused. Also the catalogue's
 * position (the database's write-ahead log position), so a reader can ask to see at least what a write made.
 */
public final class PgIdempotency {

    public enum State { FIRST, REPLAY, OTHER_REQUEST, IN_FLIGHT }

    /** {@code status} and {@code responseJson} only for REPLAY. */
    public record Claim(State state, Integer status, String responseJson) {
    }

    private final DataSource ds;

    public PgIdempotency(DataSource ds) {
        this.ds = ds;
    }

    /** Takes the key for this request, or says what became of it. */
    public Claim claim(String principal, String key, String requestHash) {
        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO idempotency_keys (principal, idem_key, request_hash) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")) {
                bind(ps, principal, key, requestHash);
                if (ps.executeUpdate() == 1) {
                    return new Claim(State.FIRST, null, null);
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT request_hash, status, response::text FROM idempotency_keys WHERE principal = ? AND idem_key = ?")) {
                bind(ps, principal, key);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return claim(principal, key, requestHash);      // swept meanwhile: take it afresh
                    }
                    if (!rs.getString(1).equals(requestHash)) {
                        return new Claim(State.OTHER_REQUEST, null, null);
                    }
                    Integer status = (Integer) rs.getObject(2);
                    return status == null ? new Claim(State.IN_FLIGHT, null, null) : new Claim(State.REPLAY, status, rs.getString(3));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("idempotency keys: " + e.getMessage(), e);
        }
    }

    /** The first answer, kept for retries. */
    public void complete(String principal, String key, int status, String responseJson) {
        run("UPDATE idempotency_keys SET status = ?, response = ?::jsonb WHERE principal = ? AND idem_key = ?", status, responseJson, principal, key);
    }

    /** The request failed on the server's side: a retry may run it again. */
    public void release(String principal, String key) {
        run("DELETE FROM idempotency_keys WHERE principal = ? AND idem_key = ? AND status IS NULL", principal, key);
    }

    /** Keys older than {@code keep} are forgotten (a retry after that runs again). */
    public int sweep(Duration keep) {
        return run("DELETE FROM idempotency_keys WHERE created_at < now() - make_interval(secs => ?)", (double) keep.toSeconds());
    }

    /** Where the catalogue's writes have reached on this database (a primary: its own; a replica: what it has replayed). */
    public String position() {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT (CASE WHEN pg_is_in_recovery() THEN pg_last_wal_replay_lsn() ELSE pg_current_wal_insert_lsn() END)::text")) {
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("catalogue position: " + e.getMessage(), e);
        }
    }

    /** Whether this database has reached {@code position}. */
    public boolean reached(String position) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT (CASE WHEN pg_is_in_recovery() THEN pg_last_wal_replay_lsn() ELSE pg_current_wal_insert_lsn() END) >= ?::pg_lsn")) {
            bind(ps, position);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("catalogue position: " + e.getMessage(), e);
        }
    }

    private int run(String sql, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("idempotency keys: " + e.getMessage(), e);
        }
    }
}
