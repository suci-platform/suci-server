// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import com.ash.suci.persistence.PgEditionKeys;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * A key.shred as the server tests carry one out since S17 (review L13): a destruction has three different people, so the change naming the
 * key is proposed by {@code shred-proposer} and approved by {@code shred-approver} (made here when missing), and the key custodian who
 * destroys is the third.
 */
public final class ShredApproval {

    public static final String PROPOSER = "shred-proposer", APPROVER = "shred-approver";

    private ShredApproval() {
    }

    /** The id of an approved key.shred change for {@code keyId}. */
    public static UUID of(DataSource ds, String keyId) {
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

    /** Destroys {@code keyId} as {@code by}, under an approved key.shred of two other people. */
    public static void destroy(PgEditionKeys keys, DataSource ds, String keyId, String by) {
        keys.destroy(keyId, by, of(ds, keyId));
    }
}
