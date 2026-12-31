// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * For tests outside this package: builds a version of the frozen word statistics with the server's own {@link LexStats#build} and puts it in
 * use, as an approved {@code search.stats.set} would. Leakage v11 ruling 9: twin worlds build theirs before their hidden rows, so both carry
 * the same version.
 */
public final class FrozenStats {

    private FrozenStats() {
    }

    /** Builds the version from what readers see under {@code under} now and uses it; the version's name. */
    public static String buildAndUse(Connection c, CallNumber under, String by) throws SQLException {
        String version = LexStats.build(c, under, by).version();
        String change;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO admin_changes (kind, payload, proposed_by, reason) VALUES (?, '{}', ?, "
                + "'The twin worlds rank with one frozen version.') RETURNING change_id")) {
            ps.setString(1, SearchStatsChange.KIND);
            ps.setString(2, by);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                change = rs.getString(1);
            }
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO lex_stats_used (stats_version, change_id) VALUES (?, ?::uuid)")) {
            ps.setString(1, version);
            ps.setString(2, change);
            ps.executeUpdate();
        }
        return version;
    }
}
