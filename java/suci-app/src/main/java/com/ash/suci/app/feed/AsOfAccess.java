// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.Permission;
import com.ash.suci.persistence.WallTimes;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What one subscriber could do as of each event of a page (the feed's "as of the event" half of its scope rule). A Library Card as of a time is
 * never cached elsewhere and costs several statements, so it is asked once per stretch of time in which nothing about this subscriber's grants
 * changed: the stretches are cut at every time one of their ACL lines, role assignments or group memberships (and those of the people behind
 * an agent) starts or ends, in either time axis, and (S17) at every bound of a wall row and of their crossings and break-glass grants. Inside a stretch the answer cannot differ, so it is asked at the first event that falls there.
 *
 * <p>One page's, on one thread: not shared. The Time Machine's ticks (S14 §5) use it the same way, one request's, for one Volume's marks.
 */
public final class AsOfAccess {

    /** Above this many points in one page, every event's time is asked on its own (correct, only slower; it needs a very busy grant history). */
    static final int MOST_POINTS = 512;

    private static final String CHANGES = "WITH RECURSIVE ids(id, depth) AS (SELECT unnest(?::text[]), 0 UNION "
            + "SELECT gm.group_id, ids.depth + 1 FROM group_members gm JOIN ids ON gm.member_id = ids.id WHERE ids.depth < 16), "
            + "who AS (SELECT DISTINCT id FROM ids) "
            + "SELECT DISTINCT t FROM (SELECT unnest(ARRAY[a.valid_from, a.valid_to, a.tx_from, a.tx_to]) AS t FROM library_acl_history a "
            + "WHERE a.principal_id IN (SELECT id FROM who) "
            + "UNION ALL SELECT unnest(ARRAY[r.valid_from, r.valid_to, r.tx_from, r.tx_to]) FROM role_assignments r WHERE r.principal_id IN (SELECT id FROM who) "
            + "UNION ALL SELECT unnest(ARRAY[g.valid_from, g.valid_to, g.tx_from, g.tx_to]) FROM group_members g WHERE g.member_id IN (SELECT id FROM who)"
            // S17: walls, crossings and break-glass cut the stretches too (a crossing that ends moves no other row)
            + WallTimes.union("who") + ") x "
            + "WHERE t > ? AND t <= ? ORDER BY t LIMIT " + (MOST_POINTS + 1);

    private final Authority authority;
    private final AccessControl access;
    private final String principal;
    private final List<String> behind;
    private Instant[] points = new Instant[0];
    private boolean exact;
    private final Map<String, SubtreeScope> cards = new HashMap<>();
    private final Map<String, Boolean> permissions = new HashMap<>();

    public AsOfAccess(Authority authority, AccessControl access, String principal, List<String> behind) {
        this.authority = authority;
        this.access = access;
        this.principal = principal;
        this.behind = List.copyOf(behind);
    }

    /** Reads where the stretches are cut between {@code from} (exclusive) and {@code to}. */
    public void load(Connection c, Instant from, Instant to) throws SQLException {
        List<String> ids = new ArrayList<>();
        ids.add(principal);
        ids.addAll(behind);
        List<Instant> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(CHANGES)) {
            ps.setArray(1, c.createArrayOf("text", ids.toArray()));
            ps.setObject(2, java.time.OffsetDateTime.ofInstant(from, java.time.ZoneOffset.UTC));
            ps.setObject(3, java.time.OffsetDateTime.ofInstant(to, java.time.ZoneOffset.UTC));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getTimestamp(1).toInstant());
                }
            }
        }
        exact = out.size() > MOST_POINTS;
        points = exact ? new Instant[0] : out.toArray(Instant[]::new);
    }

    /** Whether the subscriber's Library Card for {@code permission} covered {@code node} at {@code t}. */
    public boolean covers(Permission permission, CallNumber node, Instant t) {
        return card(permission, t).covers(node);
    }

    /** Whether the subscriber's Library Card for {@code permission} reached anything at {@code t}. */
    boolean any(Permission permission, Instant t) {
        return !card(permission, t).allowed().isEmpty();
    }

    /**
     * Whether the subscriber held the role permission {@code permission} at {@code node} (null: over the whole installation) at {@code t}, and, for
     * an agent, so did every person behind it (the rule of {@link Authority#holds}, as of a time).
     */
    boolean holds(String permission, CallNumber node, Instant t) {
        return permissions.computeIfAbsent(stretch(t) + "|" + permission + "|" + node, k -> {
            AsOf at = new AsOf(t, t);
            if (!own(principal, permission, node, at)) {
                return false;
            }
            for (String person : behind) {
                if (!own(person, permission, node, at)) {
                    return false;
                }
            }
            return true;
        });
    }

    private boolean own(String who, String permission, CallNumber node, AsOf at) {
        Set<String> held = node == null ? access.installationPermissions(who, at) : access.permissionsAt(who, node, at);
        return held.contains(permission);
    }

    private SubtreeScope card(Permission permission, Instant t) {
        return cards.computeIfAbsent(stretch(t) + "|" + permission, k -> authority.scope(principal, permission, new AsOf(t, t)));
    }

    /** Which stretch {@code t} falls in: the number of cuts at or before it (a grant holds from its start, inclusive, to its end, exclusive). */
    private String stretch(Instant t) {
        if (exact) {
            return t.toString();
        }
        int i = Arrays.binarySearch(points, t);
        return Integer.toString(i >= 0 ? i + 1 : -i - 1);
    }
}
