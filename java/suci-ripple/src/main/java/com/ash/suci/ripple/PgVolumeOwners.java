// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * {@link VolumeOwners} on PostgreSQL ({@code volume_owners}, bitemporal and close-only), and naming an owner ({@code volume.owner.set}): applied
 * at once by a curator at the Volume, audited, no maker-checker (owning grants nothing). Keeps no state of its own, so one instance serves every
 * thread.
 */
public final class PgVolumeOwners implements VolumeOwners {

    private final DataSource ds;
    private final String node;

    /**
     * @param node this server's node name, for audit lines
     */
    public PgVolumeOwners(DataSource ds, String node) {
        this.ds = ds;
        this.node = node;
    }

    @Override
    public Owner now(Connection c, UUID volume) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT principal_id, group_id FROM volume_owners WHERE node_id = ? AND tx_to IS NULL "
                + "AND valid_from <= now() AND (valid_to IS NULL OR valid_to > now())")) {
            ps.setObject(1, volume);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new Owner.Curators();
                }
                String person = rs.getString(1);
                return person != null ? new Owner.Person(person) : new Owner.Group(rs.getString(2));
            }
        }
    }

    /** The owner of a Volume the reader may read now: a Volume outside their read is the 404 of a missing one. */
    public Owner get(Reader r, UUID volume) {
        try (Connection c = ds.getConnection()) {
            CallNumber cn = volume(c, volume);
            if (cn == null || !r.read().covers(cn)) {
                throw RippleException.noVolume();
            }
            return now(c, volume);
        } catch (SQLException e) {
            throw new IllegalStateException("The owner could not be read.", e);
        }
    }

    /**
     * Names the Volume's owner, a person or a group, or with {@link Owner.Curators} removes it (its tasks then belong to whoever holds
     * content.curate there). Needs content.curate at the Volume; a Volume the caller cannot read is the 404 of a missing one. Audited as
     * {@code volume.owner.set}; the new row's {@code change_id} is in the audit line's detail.
     */
    public Owner set(Reader r, UUID volume, Owner owner) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                Owner out = set(c, r, volume, owner);
                c.commit();
                return out;
            } catch (RippleException e) {
                c.rollback();
                deny(r, volume);
                throw e;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The owner could not be named.", e);
        }
    }

    private Owner set(Connection c, Reader r, UUID volume, Owner owner) throws SQLException {
        CallNumber cn = volume(c, volume);
        if (cn == null || !r.read().covers(cn)) {
            throw RippleException.noVolume();
        }
        if (r.agent() || !r.curate().covers(cn)) {
            throw new RippleException(RippleException.Kind.FORBIDDEN, "Naming a Volume's owner needs content.curate there.");
        }
        String person = owner instanceof Owner.Person p ? p.principal() : null;
        String group = owner instanceof Owner.Group g ? g.group() : null;
        if (person != null || group != null) {
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM principals WHERE principal_id = ? AND kind = ? AND active")) {
                ps.setString(1, person != null ? person : group);
                ps.setString(2, person != null ? "USER" : "GROUP");
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new RippleException(RippleException.Kind.INVALID, "An owner is an active person or group.");
                    }
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE volume_owners SET tx_to = now() WHERE node_id = ? AND tx_to IS NULL")) {
            ps.setObject(1, volume);
            ps.executeUpdate();
        }
        UUID change = UUID.randomUUID();
        if (person != null || group != null) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO volume_owners (node_id, principal_id, group_id, set_by, change_id) VALUES (?, ?, ?, ?, ?)")) {
                ps.setObject(1, volume);
                ps.setString(2, person);
                ps.setString(3, group);
                ps.setString(4, r.principal());
                ps.setObject(5, change);
                ps.executeUpdate();
            }
        }
        // the Volume's open tasks go to the new owner at once (review L11); who sees them is still decided at read time, the source included
        try (PreparedStatement ps = c.prepareStatement("UPDATE tasks SET assignee_principal = ?, assignee_group = ?, by_permission = ? "
                + "WHERE node_id = ? AND state = 'OPEN' AND kind IN ('ripple.quote', 'ripple.citation')")) {
            ps.setString(1, person);
            ps.setString(2, group);
            ps.setString(3, person == null && group == null ? Owner.Curators.PERMISSION : null);
            ps.setObject(4, volume);
            ps.executeUpdate();
        }
        RippleAudit.line(c, node, r.principal(), RippleVocabulary.AUDIT_OWNER_SET, volume.toString(), "ALLOWED", "{\"changeId\":\"" + change + "\"}");
        return person != null || group != null ? owner : new Owner.Curators();
    }

    private void deny(Reader r, UUID volume) {
        try (Connection c = ds.getConnection()) {
            RippleAudit.line(c, node, r.principal(), RippleVocabulary.AUDIT_OWNER_SET, volume.toString(), "DENIED", null);
        } catch (SQLException e) {
            throw new IllegalStateException("The refusal could not be audited.", e);
        }
    }

    /** The Volume's Call Number, or null when the node is not a Volume. */
    static CallNumber volume(Connection c, UUID node) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT call_number FROM library_nodes WHERE node_id = ? AND node_type = 'VOLUME'")) {
            ps.setObject(1, node);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? CallNumber.parse(rs.getString(1)) : null;
            }
        }
    }
}
