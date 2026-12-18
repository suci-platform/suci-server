// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;
import static com.ash.suci.persistence.PgAccessControl.instant;

import com.ash.suci.core.cluster.Cluster;
import com.ash.suci.core.cluster.ClusterException;
import com.ash.suci.core.cluster.Lease;
import com.ash.suci.core.cluster.Member;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * {@link Cluster} on PostgreSQL ({@code cluster_members}, {@code cluster_leases}, {@code fencing_token_seq}). Every decision is one atomic
 * statement judged by the database's clock, so N servers racing for one lease get exactly one winner. A writer guarded by a lease calls
 * {@link #fence(Connection, Lease)} inside its own transaction: the write commits only if the lease is still held with that token.
 */
public final class PgCluster implements Cluster {

    private static final String MEMBER = "node_id, address, version, started_at, heartbeat_at, ready";
    private static final String LEASE = "lease_name, holder, fencing_token, expires_at";

    private final DataSource ds;

    public PgCluster(DataSource ds) {
        this.ds = ds;
    }

    @Override
    public Member join(String nodeId, String address, String version) {
        return one("INSERT INTO cluster_members (node_id, address, version) VALUES (?, ?, ?) ON CONFLICT (node_id) DO UPDATE SET address = EXCLUDED.address, "
                + "version = EXCLUDED.version, started_at = now(), heartbeat_at = now(), ready = FALSE RETURNING " + MEMBER, PgCluster::member, nodeId, address, version)
                .orElseThrow();
    }

    @Override
    public void ready(String nodeId, boolean ready) {
        if (count("UPDATE cluster_members SET ready = ? WHERE node_id = ?", ready, nodeId) != 1) {
            throw new ClusterException("not a member: " + nodeId);
        }
    }

    @Override
    public boolean heartbeat(String nodeId) {
        return count("UPDATE cluster_members SET heartbeat_at = now() WHERE node_id = ?", nodeId) == 1;
    }

    @Override
    public void leave(String nodeId) {
        count("DELETE FROM cluster_members WHERE node_id = ?", nodeId);       // leases: holder set to null by the foreign key
    }

    @Override
    public List<Member> live(Duration staleAfter) {
        return all("SELECT " + MEMBER + " FROM cluster_members WHERE heartbeat_at > now() - ? * interval '1 millisecond' ORDER BY node_id",
                PgCluster::member, staleAfter.toMillis());
    }

    @Override
    public int reap(Duration staleAfter) {
        return count("DELETE FROM cluster_members WHERE heartbeat_at <= now() - ? * interval '1 millisecond'", staleAfter.toMillis());
    }

    @Override
    public Optional<Lease> acquire(String leaseName, String nodeId, Duration ttl) {
        // Free, expired or released: a new holder and a new, higher token. Held by this node and live: extended, same token. Otherwise: no row.
        return one("INSERT INTO cluster_leases (lease_name, holder, expires_at) VALUES (?, ?, now() + ? * interval '1 millisecond') "
                + "ON CONFLICT (lease_name) DO UPDATE SET holder = EXCLUDED.holder, expires_at = EXCLUDED.expires_at, "
                + "fencing_token = CASE WHEN cluster_leases.holder = EXCLUDED.holder AND cluster_leases.expires_at > now() "
                + "THEN cluster_leases.fencing_token ELSE EXCLUDED.fencing_token END "
                + "WHERE cluster_leases.holder IS NULL OR cluster_leases.expires_at <= now() OR cluster_leases.holder = EXCLUDED.holder "
                + "RETURNING " + LEASE, PgCluster::lease, leaseName, nodeId, ttl.toMillis());
    }

    @Override
    public Optional<Lease> renew(Lease lease, Duration ttl) {
        return one("UPDATE cluster_leases SET expires_at = now() + ? * interval '1 millisecond' WHERE lease_name = ? AND holder = ? AND fencing_token = ? "
                + "AND expires_at > now() RETURNING " + LEASE, PgCluster::lease, ttl.toMillis(), lease.name(), lease.holder(), lease.fencingToken());
    }

    @Override
    public void release(Lease lease) {
        count("UPDATE cluster_leases SET holder = NULL, expires_at = now() WHERE lease_name = ? AND holder = ? AND fencing_token = ?",
                lease.name(), lease.holder(), lease.fencingToken());
    }

    /**
     * Inside the caller's transaction: refuses ({@link ClusterException}) unless the lease is still held by this holder with this token, and
     * holds a share lock on it until the transaction ends, so the lease cannot change hands before the write commits.
     */
    public static void fence(Connection c, Lease lease) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM cluster_leases WHERE lease_name = ? AND holder = ? AND fencing_token = ? "
                + "AND expires_at > now() FOR SHARE")) {
            bind(ps, lease.name(), lease.holder(), lease.fencingToken());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ClusterException("fenced: lease " + lease.name() + " token " + lease.fencingToken() + " is no longer held by " + lease.holder());
                }
            }
        }
    }

    private static Member member(ResultSet rs) throws SQLException {
        return new Member(rs.getString(1), rs.getString(2), rs.getString(3), instant(rs, 4), instant(rs, 5), rs.getBoolean(6));
    }

    private static Lease lease(ResultSet rs) throws SQLException {
        return new Lease(rs.getString(1), rs.getString(2), rs.getLong(3), instant(rs, 4));
    }

    interface Row<T> {
        T read(ResultSet rs) throws SQLException;
    }

    private <T> Optional<T> one(String sql, Row<T> row, Object... args) {
        List<T> out = all(sql, row, args);
        return out.isEmpty() ? Optional.empty() : Optional.of(out.getFirst());
    }

    private <T> List<T> all(String sql, Row<T> row, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            List<T> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(row.read(rs));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new ClusterException("cluster storage failed: " + e.getMessage(), e);
        }
    }

    private int count(String sql, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new ClusterException("cluster storage failed: " + e.getMessage(), e);
        }
    }
}
