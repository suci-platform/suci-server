// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * An approved {@code key.shred} for the tests that shred (S17 review L13): proposed by {@code shred-proposer} and approved by
 * {@code shred-approver}, two people made here when missing, so whoever destroys is the third. It names the key it destroys.
 */
final class ShredApproval {

    static final String PROPOSER = "shred-proposer", APPROVER = "shred-approver";

    private ShredApproval() {
    }

    /** The id of an approved key.shred change for {@code keyId}. */
    static UUID of(DataSource ds, String keyId) {
        try (Connection c = ds.getConnection()) {
            try (Statement st = c.createStatement()) {
                st.execute("INSERT INTO principals (principal_id, kind, display_name) VALUES ('" + PROPOSER + "', 'USER', 'Shred proposer'), ('" + APPROVER
                        + "', 'USER', 'Shred approver') ON CONFLICT DO NOTHING");
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO admin_changes (kind, payload, proposed_by, reason, state, decided_by, decided_at) VALUES "
                    + "('key.shred', jsonb_build_object('keyId', ?::text), ?, 'the test destroys it', 'APPROVED', ?, now()) RETURNING change_id")) {
                ps.setString(1, keyId);
                ps.setString(2, PROPOSER);
                ps.setString(3, APPROVER);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getObject(1, UUID.class);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the test could not record a key.shred: " + e.getMessage(), e);
        }
    }
}
