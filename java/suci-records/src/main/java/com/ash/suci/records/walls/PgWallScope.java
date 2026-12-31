// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.persistence.WallTimes;
import com.ash.suci.records.RecordsException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * {@link WallScope} on the schema's functions: walled_paths, break_glass_paths and {@link WallTimes#NEXT}. The scope itself is made in
 * {@code PgAccessControl} from the same two functions (break-glass folded in as READ lines, then the walls taken out); this class answers the
 * same questions for the console's banner, the review screens and the tests, and {@link #liveUntil} is the bound the epoch caches keep to.
 * Stateless.
 */
public final class PgWallScope implements WallScope {

    private final DataSource ds;

    public PgWallScope(DataSource ds) {
        this.ds = ds;
    }

    @Override
    public List<CallNumber> walled(String principalId, AsOf at) {
        return paths("SELECT call_number FROM walled_paths(?, ?, ?) ORDER BY call_number", principalId, at);
    }

    @Override
    public List<CallNumber> breakGlass(String principalId, AsOf at) {
        return paths("SELECT DISTINCT call_number FROM break_glass_paths(?, ?, ?) ORDER BY call_number", principalId, at);
    }

    @Override
    public Optional<Instant> liveUntil(String principalId, Instant now) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(WallTimes.NEXT)) {
            ps.setString(1, principalId);
            ps.setObject(2, now.atOffset(ZoneOffset.UTC));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                OffsetDateTime t = rs.getObject(1, OffsetDateTime.class);
                return Optional.ofNullable(t == null ? null : t.toInstant());
            }
        } catch (SQLException e) {
            throw new RecordsException(RecordsException.Kind.FAILED, "When the walls next change could not be read.", e);
        }
    }

    private List<CallNumber> paths(String sql, String principalId, AsOf at) {
        List<CallNumber> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, principalId);
            ps.setObject(2, at.validAt().atOffset(ZoneOffset.UTC));
            ps.setObject(3, at.knownAt().atOffset(ZoneOffset.UTC));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(CallNumber.parse(rs.getString(1)));
                }
            }
        } catch (SQLException e) {
            throw new RecordsException(RecordsException.Kind.FAILED, "The walls could not be read.", e);
        }
        return out;
    }
}
