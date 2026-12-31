// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence.epoch;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.epoch.EpochClock;
import com.ash.suci.core.epoch.EpochClock.Reading;
import com.ash.suci.persistence.Epochs;
import com.ash.suci.persistence.WallTimes;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;

/**
 * Library Cards, entitlements and roles <b>now</b>, cached by epoch (Sprint 10, §3). Every answer is the {@link AccessControl} answer at the
 * reading's database {@code now()} (one rule: this class never derives access itself), kept while the {@code acl} and
 * {@code library-card-scope} epochs stand still and the database clock is before the principal's next bitemporal boundary.
 *
 * <p><b>The boundary.</b> A principal's access changes on its own only when a dated row starts or ends: a membership of the principal or of
 * a group it is in, an ACL line or a role assignment of any of them. Rows that start later for a group it joins later are reached through
 * that join's own boundary, which comes first. So an entry made at {@code t} holds until the earliest {@code valid_from}, {@code valid_to},
 * {@code tx_from} or {@code tx_to} after {@code t} among those rows (the same group walk as enforcement, at most 16 levels). Sprint 17 adds
 * the walls: an entry also ends at the next bound of any wall row and at the start or end of the principal's crossings and break-glass grants
 * ({@link WallTimes}, the bound {@code WallScope.liveUntil} gives), because a crossing or a grant that runs out changes no row and moves no
 * epoch.
 *
 * <p>Search (S11), the Access Explorer and the Graph Lens ask for {@link #scope} here; as-of questions go to {@link AccessControl}
 * directly and are never cached.
 */
public final class NowAccess {

    /** The epochs every entry here depends on. */
    public static final Set<String> DEPENDS_ON = Set.of(Epochs.ACL, Epochs.LIBRARY_CARD_SCOPE);

    static final int MAX_GROUP_DEPTH = 16;

    /**
     * Node-keyed entries (permissions and roles at a node) kept per principal: the nodes are the caller's to name, so without a bound of
     * its own one principal asking about many nodes would push everyone else's entries out.
     */
    public static final int NODES_PER_PRINCIPAL = 256;

    private static final String CURRENT = " AND (%1$s.tx_to IS NULL OR %1$s.tx_to > ?) ";
    private static final String TIMES = "(VALUES (%1$s.valid_from), (%1$s.valid_to), (%1$s.tx_from), (%1$s.tx_to)) v(t)";
    static final String BOUNDARY = "WITH RECURSIVE ids(id, depth) AS (SELECT ?::text, 0 UNION "
            + "SELECT gm.group_id, ids.depth + 1 FROM group_members gm JOIN ids ON gm.member_id = ids.id WHERE gm.valid_from <= ? "
            + "AND (gm.valid_to IS NULL OR gm.valid_to > ?) AND gm.tx_from <= ? AND (gm.tx_to IS NULL OR gm.tx_to > ?) AND ids.depth < " + MAX_GROUP_DEPTH
            + "), i AS (SELECT DISTINCT id FROM ids) SELECT min(t) FROM ("
            + "SELECT v.t FROM group_members gm, LATERAL " + TIMES.formatted("gm") + " WHERE gm.member_id IN (SELECT id FROM i)" + CURRENT.formatted("gm")
            + "UNION ALL SELECT v.t FROM library_acl_history a, LATERAL " + TIMES.formatted("a") + " WHERE a.principal_id IN (SELECT id FROM i)" + CURRENT.formatted("a")
            + "UNION ALL SELECT v.t FROM role_assignments ra, LATERAL " + TIMES.formatted("ra") + " WHERE ra.principal_id IN (SELECT id FROM i)" + CURRENT.formatted("ra")
            // S17: a crossing or a break-glass grant ends by time alone, moving no epoch; a wall's rows bound it too (WallScope.liveUntil)
            + WallTimes.union("i")
            + ") x WHERE x.t > ?";

    private record ScopeKey(String principal, Permission permission) {
    }

    private record NodeKey(String principal, CallNumber node) {
    }

    private final AccessControl access;
    private final DataSource ds;
    private final EpochClock clock;
    final EpochCache<String, Instant> boundaries;
    final EpochCache<ScopeKey, CardScope> scopes;
    final EpochCache<NodeKey, Set<String>> permissions;
    final EpochCache<NodeKey, Set<String>> roles;
    final EpochCache<String, Set<String>> installation;
    /** Per principal, the nodes it asked about, least recently asked first. */
    private final Map<String, LinkedHashMap<CallNumber, Boolean>> asked;

    public NowAccess(AccessControl access, DataSource ds, EpochClock clock, int maxEntries) {
        this.access = access;
        this.ds = ds;
        this.clock = clock;
        this.boundaries = new EpochCache<>("access-boundary", clock, DEPENDS_ON, maxEntries);
        this.scopes = new EpochCache<>("card-scope", clock, DEPENDS_ON, maxEntries);
        this.permissions = new EpochCache<>("permissions-at", clock, DEPENDS_ON, maxEntries);
        this.roles = new EpochCache<>("roles-at", clock, DEPENDS_ON, maxEntries);
        this.installation = new EpochCache<>("installation-permissions", clock, DEPENDS_ON, maxEntries);
        this.asked = new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, LinkedHashMap<CallNumber, Boolean>> eldest) {
                return size() > maxEntries;          // a principal no longer tracked keeps its entries under the caches' own bound
            }
        };
    }

    public EpochClock clock() {
        return clock;
    }

    /** A reading to pass to several of the methods below, so one request's answers agree with each other. */
    public Reading read() {
        return clock.read();
    }

    /** The principal's Library Card for {@code permission} at the reading. Its {@code asOf} is the instant it was computed for. */
    public CardScope scope(Reading r, String principal, Permission permission) {
        return scopes.get(r, new ScopeKey(principal, permission), x -> new EpochCache.Computed<>(access.scope(principal, permission, at(x)),
                boundary(x, principal)));
    }

    public CardScope scope(String principal, Permission permission) {
        return scope(read(), principal, permission);
    }

    /** {@link AccessControl#permissionsAt} at the reading. */
    public Set<String> permissionsAt(Reading r, String principal, CallNumber node) {
        asked(principal, node);
        return permissions.get(r, new NodeKey(principal, node), x -> new EpochCache.Computed<>(Set.copyOf(access.permissionsAt(principal, node, at(x))),
                boundary(x, principal)));
    }

    public Set<String> permissionsAt(String principal, CallNumber node) {
        return permissionsAt(read(), principal, node);
    }

    /** {@link AccessControl#rolesAt} at the reading. */
    public Set<String> rolesAt(Reading r, String principal, CallNumber node) {
        asked(principal, node);
        return roles.get(r, new NodeKey(principal, node), x -> new EpochCache.Computed<>(Set.copyOf(access.rolesAt(principal, node, at(x))),
                boundary(x, principal)));
    }

    public Set<String> rolesAt(String principal, CallNumber node) {
        return rolesAt(read(), principal, node);
    }

    /** {@link AccessControl#installationPermissions} at the reading. */
    public Set<String> installationPermissions(Reading r, String principal) {
        return installation.get(r, principal, x -> new EpochCache.Computed<>(Set.copyOf(access.installationPermissions(principal, at(x))),
                boundary(x, principal)));
    }

    public Set<String> installationPermissions(String principal) {
        return installationPermissions(read(), principal);
    }

    /** The earliest boundary of any of {@code principals} after the reading (null: none ahead): until then their access stands still. */
    public Instant validUntil(Reading r, Collection<String> principals) {
        Instant min = null;
        for (String p : principals) {
            Instant b = boundary(r, p);
            if (b != null && (min == null || b.isBefore(min))) {
                min = b;
            }
        }
        return min;
    }

    /** Records that {@code principal} asked about {@code node}; past {@link #NODES_PER_PRINCIPAL} its least recent node's entries go. */
    private void asked(String principal, CallNumber node) {
        CallNumber dropped = null;
        synchronized (asked) {
            LinkedHashMap<CallNumber, Boolean> nodes = asked.computeIfAbsent(principal, k -> new LinkedHashMap<>(16, 0.75f, true));
            nodes.put(node, Boolean.TRUE);
            if (nodes.size() > NODES_PER_PRINCIPAL) {
                dropped = nodes.keySet().iterator().next();
                nodes.remove(dropped);
            }
        }
        if (dropped != null) {
            permissions.remove(new NodeKey(principal, dropped));
            roles.remove(new NodeKey(principal, dropped));
        }
    }

    /** The access point a reading stands for: valid and known at the database's {@code now()}. */
    public static AsOf at(Reading r) {
        return new AsOf(r.dbNow(), r.dbNow());
    }

    /** The principal's next boundary after the reading, or null. */
    Instant boundary(Reading r, String principal) {
        return boundaries.get(r, principal, x -> {
            Instant b = queryBoundary(principal, x.dbNow());
            return new EpochCache.Computed<>(b, b);
        });
    }

    private Instant queryBoundary(String principal, Instant now) {
        OffsetDateTime t = now.atOffset(ZoneOffset.UTC);
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(BOUNDARY)) {
            ps.setString(1, principal);
            for (int i = 2; i <= 9; i++) {
                ps.setObject(i, t);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                OffsetDateTime b = rs.getObject(1, OffsetDateTime.class);
                return b == null ? null : b.toInstant();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read when access next changes: " + e.getMessage(), e);
        }
    }
}
