// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AccessException;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Derivation;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.access.RoleAssignment;
import com.ash.suci.core.access.RoleLevel;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * {@link AccessControl} on PostgreSQL: {@code library_acl_history}, {@code group_members}, {@code role_assignments} (all bitemporal) and the
 * role catalogue. A change closes the current record ({@code tx_to = now()}) and inserts its successor in the same transaction, so history is
 * never rewritten. Group membership is followed transitively (at most {@value #MAX_GROUP_DEPTH} levels).
 */
public final class PgAccessControl implements AccessControl {

    static final int MAX_GROUP_DEPTH = 16;

    /** The purpose a break-glass READ line carries in a {@link Derivation} (the Access Explorer shows it as such). */
    public static final String BREAK_GLASS = "break-glass";

    /**
     * What survives at a node inside a wall the principal is outside of (S17 review B1): the records and oversight rights that manage a wall,
     * judge it, or keep and destroy what it protects without reading it. Every other permission, content and node administration alike
     * (rename, move, Hold Shelf review), is dropped, so a curator or node administrator outside the wall answers as one with no grant.
     */
    public static final Set<String> OUTSIDE_A_WALL = Set.of("wall.manage", "audit.read", "hold.manage", "retention.manage", "keys.manage",
            "disposition.decide", "change.approve", "wall.cross.approve", "breakglass.approve", "breakglass.review");

    /** Role permissions that give content access, and the Library Card permission each gives. */
    private static final Map<String, Permission> CONTENT = Map.of(
            "content.read", Permission.READ, "content.write", Permission.WRITE, "content.curate", Permission.CURATE);

    /** Rows current as of a point: valid at {@code ?1}, known at {@code ?2}. {@code %s} is the table alias. */
    private static final String AT = " %1$s.valid_from <= ? AND (%1$s.valid_to IS NULL OR %1$s.valid_to > ?)"
            + " AND %1$s.tx_from <= ? AND (%1$s.tx_to IS NULL OR %1$s.tx_to > ?) ";

    private static final String IDENTITIES = "WITH RECURSIVE ids(id, depth) AS (SELECT ?::text, 0 UNION "
            + "SELECT gm.group_id, ids.depth + 1 FROM group_members gm JOIN ids ON gm.member_id = ids.id WHERE" + AT.formatted("gm")
            + "AND ids.depth < " + MAX_GROUP_DEPTH + ") SELECT DISTINCT id FROM ids";

    private final DataSource ds;

    public PgAccessControl(DataSource ds) {
        this.ds = ds;
    }

    // ------------------------------------------------------------------------------------------------------------- principals and groups

    @Override
    public void addPrincipal(String principalId, PrincipalKind kind, String displayName) {
        update("INSERT INTO principals (principal_id, kind, display_name) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", 1,
                "already a principal: " + principalId, principalId, kind.name(), displayName);
    }

    @Override
    public void addMember(String groupId, String memberId, Instant validFrom) {
        tx(c -> {
            if (!"GROUP".equals(kind(c, groupId, true))) {
                throw new AccessException("not a group: " + groupId);
            }
            kind(c, memberId, false);
            if (identities(c, groupId, new AsOf(validFrom, Instant.now())).contains(memberId)) {
                throw new AccessException("a cycle: " + groupId + " is already inside " + memberId);
            }
            run(c, "INSERT INTO group_members (group_id, member_id, valid_from, source) VALUES (?, ?, ?, 'MANUAL')", groupId, memberId, ts(validFrom));
            return null;
        });
    }

    @Override
    public void endMembership(String groupId, String memberId, Instant validTo) {
        tx(c -> {
            int n = run(c, "WITH old AS (UPDATE group_members SET tx_to = now() WHERE group_id = ? AND member_id = ? AND tx_to IS NULL AND valid_to IS NULL "
                    + "AND valid_from < COALESCE(?::timestamptz, now()) RETURNING *) INSERT INTO group_members (group_id, member_id, valid_from, valid_to, source) "
                    + "SELECT group_id, member_id, valid_from, COALESCE(?::timestamptz, now()), source FROM old", groupId, memberId, ts(validTo), ts(validTo));
            if (n != 1) {
                throw new AccessException("no open membership of " + memberId + " in " + groupId + " starting before " + (validTo == null ? "now" : validTo));
            }
            return null;
        });
    }

    // ------------------------------------------------------------------------------------------------------------------------------ ACLs

    @Override
    public AclEntry grant(AclEntry e) {
        return tx(c -> {
            UUID node = nodeId(c, e.node());
            kind(c, e.principalId(), false);
            UUID id;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO library_acl_history (node_id, principal_id, permission, effect, valid_from, valid_to, "
                    + "granted_by, reason) VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING acl_event_id")) {
                bind(ps, node, e.principalId(), e.permission().name(), e.effect().name(), ts(e.validFrom()), ts(e.validTo()), e.grantedBy(), e.reason());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    id = (UUID) rs.getObject(1);
                }
            }
            return new AclEntry(id, e.node(), e.principalId(), e.permission(), e.effect(), e.validFrom(), e.validTo(), e.grantedBy(), e.reason());
        });
    }

    @Override
    public void endGrant(UUID aclId, Instant validTo, String by, String reason) {
        tx(c -> {
            int n = run(c, "WITH old AS (UPDATE library_acl_history SET tx_to = now() WHERE acl_event_id = ? AND tx_to IS NULL "
                    + "AND valid_from < COALESCE(?::timestamptz, now()) AND (valid_to IS NULL OR valid_to > COALESCE(?::timestamptz, now())) RETURNING *) "
                    + "INSERT INTO library_acl_history (node_id, principal_id, permission, effect, purpose, valid_from, valid_to, granted_by, reason) "
                    + "SELECT node_id, principal_id, permission, effect, purpose, valid_from, COALESCE(?::timestamptz, now()), ?, ? FROM old",
                    aclId, ts(validTo), ts(validTo), ts(validTo), by, reason);
            if (n != 1) {
                throw new AccessException("no current ACL line " + aclId + " that is open at " + (validTo == null ? "now" : validTo));
            }
            return null;
        });
    }

    // ----------------------------------------------------------------------------------------------------------------------------- roles

    @Override
    public RoleAssignment assignRole(String principalId, String roleId, CallNumber scope, Instant validFrom, String grantedBy) {
        if (principalId.equals(grantedBy)) {
            throw new AccessException("four eyes: no one grants a role to themselves; propose it and a second person approves");
        }
        return tx(c -> assign(c, principalId, roleId, scope, validFrom, grantedBy, null));
    }

    @Override
    public UUID proposeRole(String principalId, String roleId, CallNumber scope, String reason, String proposedBy) {
        return tx(c -> {
            kind(c, principalId, false);
            roleLevel(c, roleId);
            if (scope != null) {
                nodeId(c, scope);
            }
            return PgAdminChanges.record(c, new RoleAssignChange(), RoleAssignChange.payload(principalId, roleId, scope), reason, proposedBy);
        });
    }

    @Override
    public RoleAssignment approveRole(UUID changeId, String approvedBy) {
        return tx(c -> {
            String principal, role, scope, proposer;
            try (PreparedStatement ps = c.prepareStatement("SELECT payload->>'principal', payload->>'role', payload->>'scope', proposed_by FROM admin_changes "
                    + "WHERE change_id = ? AND kind = 'role.assign' AND state = 'PROPOSED' FOR UPDATE")) {
                bind(ps, changeId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new AccessException("no proposed role assignment " + changeId);
                    }
                    principal = rs.getString(1);
                    role = rs.getString(2);
                    scope = rs.getString(3);
                    proposer = rs.getString(4);
                }
            }
            if (PgPeople.samePerson(c, approvedBy, proposer) || PgPeople.samePerson(c, approvedBy, principal)) {
                throw new AccessException("four eyes: " + approvedBy + (PgPeople.samePerson(c, approvedBy, proposer) ? " proposed" : " would receive")
                        + " this role and may not approve it");
            }
            RoleAssignment r = assign(c, principal, role, scope == null ? null : CallNumber.parse(scope), Instant.now(), approvedBy, changeId);
            run(c, "UPDATE admin_changes SET state = 'APPLIED', decided_by = ?, decided_at = now(), applied_at = now() WHERE change_id = ?", approvedBy, changeId);
            return r;
        });
    }

    @Override
    public RoleLevel roleLevel(String roleId) {
        return tx(c -> roleLevel(c, roleId));
    }

    @Override
    public Set<String> installationPermissions(String principalId, AsOf asOf) {
        return tx(c -> {
            Set<String> ids = identities(c, principalId, asOf);
            Set<String> out = new TreeSet<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT rp.permission FROM role_assignments ra JOIN role_permissions rp ON rp.role_id = ra.role_id "
                    + "WHERE ra.principal_id = ANY(?) AND nlevel(ra.scope_path) = 0 AND" + AT.formatted("ra"))) {
                bind(ps, c.createArrayOf("text", ids.toArray()));
                at(ps, 2, asOf);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            }
            return out;
        });
    }

    @Override
    public Set<String> rolesAt(String principalId, CallNumber node, AsOf asOf) {
        return tx(c -> {
            Set<String> ids = identities(c, principalId, asOf);
            Set<String> out = new TreeSet<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT ra.role_id FROM role_assignments ra "
                    + "WHERE ra.principal_id = ANY(?) AND ra.scope_path @> ?::ltree AND" + AT.formatted("ra"))) {
                bind(ps, c.createArrayOf("text", ids.toArray()), node.ltree());
                at(ps, 3, asOf);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            }
            return out;
        });
    }

    @Override
    public Set<String> holders(String roleId, AsOf asOf) {
        return tx(c -> {
            Set<String> out = new TreeSet<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT ra.principal_id FROM role_assignments ra JOIN principals p ON p.principal_id = ra.principal_id "
                    + "WHERE ra.role_id = ? AND p.active AND" + AT.formatted("ra"))) {
                ps.setString(1, roleId);
                at(ps, 2, asOf);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            }
            return out;
        });
    }

    private static RoleLevel roleLevel(Connection c, String roleId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT level FROM roles WHERE role_id = ?")) {
            ps.setString(1, roleId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccessException("no role " + roleId);
                }
                return RoleLevel.valueOf(rs.getString(1));
            }
        }
    }

    /** Assigns in {@code c}'s transaction (also the role.assign change's apply). */
    static RoleAssignment assign(Connection c, String principalId, String roleId, CallNumber scope, Instant validFrom, String grantedBy,
            UUID changeId) throws SQLException {
        kind(c, principalId, true);                         // locks the principal: concurrent assignments to it are serialised
        roleLevel(c, roleId);
        String path = scope == null ? "" : scope.ltree();   // null: the whole installation (the empty path contains every node)
        if (scope != null) {
            nodeId(c, scope);
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT ra.role_id, ra.scope_path::text, rc.reason FROM role_assignments ra "
                + "JOIN role_conflicts rc ON (rc.role_a = ? AND rc.role_b = ra.role_id) OR (rc.role_b = ? AND rc.role_a = ra.role_id) "
                + "WHERE ra.principal_id = ? AND ra.tx_to IS NULL AND (ra.valid_to IS NULL OR ra.valid_to > ?) "
                + "AND (ra.scope_path @> ?::ltree OR ra.scope_path <@ ?::ltree)")) {
            bind(ps, roleId, roleId, principalId, ts(validFrom), path, path);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw new AccessException("separation of duties: " + principalId + " holds " + rs.getString(1) + " over an overlapping scope; "
                            + rs.getString(3));
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by, change_id) "
                + "VALUES (?, ?, ?::ltree, ?, ?, ?) RETURNING assignment_id")) {
            bind(ps, principalId, roleId, path, ts(validFrom), grantedBy, changeId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new RoleAssignment((UUID) rs.getObject(1), principalId, roleId, scope, validFrom, null, grantedBy);
            }
        }
    }

    @Override
    public void endRole(UUID assignmentId, Instant validTo, String by) {
        tx(c -> {
            int n = run(c, "WITH old AS (UPDATE role_assignments SET tx_to = now() WHERE assignment_id = ? AND tx_to IS NULL "
                    + "AND valid_from < COALESCE(?::timestamptz, now()) AND (valid_to IS NULL OR valid_to > COALESCE(?::timestamptz, now())) RETURNING *) "
                    + "INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, valid_to, granted_by, change_id) "
                    + "SELECT principal_id, role_id, scope_path, valid_from, COALESCE(?::timestamptz, now()), ?, change_id FROM old", assignmentId, ts(validTo), ts(validTo), ts(validTo), by);
            if (n != 1) {
                throw new AccessException("no current role assignment " + assignmentId + " that is open at " + (validTo == null ? "now" : validTo));
            }
            return null;
        });
    }

    // --------------------------------------------------------------------------------------------------------------------------- reading

    @Override
    public CardScope scope(String principalId, Permission permission, AsOf asOf) {
        return tx(c -> {
            Set<String> ids = identities(c, principalId, asOf);
            return card(c, principalId, permission, asOf, ids, bearing(c, principalId, ids, permission, asOf));
        });
    }

    @Override
    public Derivation derive(String principalId, Permission permission, AsOf asOf) {
        return tx(c -> {
            Set<String> ids = identities(c, principalId, asOf);
            List<Derivation.Line> lines = bearing(c, principalId, ids, permission, asOf);
            CardScope scope = card(c, principalId, permission, asOf, ids, lines);
            Map<String, List<String>> paths = groupPaths(c, principalId, ids, asOf);
            // each statement has its own snapshot, so a membership may have ended since the identities were read: the holder alone is then named
            return new Derivation(scope, lines.stream().map(l -> l.through(paths.getOrDefault(l.holder(), List.of(l.holder())))).toList());
        });
    }

    /**
     * The Library Card: the lines folded (ALLOW − DENY), then every node inside an information wall the principal is outside of taken out
     * (S17 ruling 1, {@link CardScope#walledOff}). This is the one place a wall is applied, so {@link #scope}, {@link #derive} and every door
     * built on them agree, and a walled node is a node the principal holds no grant for, whatever role the grant came through. Break-glass
     * arrives as READ lines in {@code lines} (from {@link #bearing}), so it is folded first and walled after: it never crosses a wall, by the
     * order of this method and not by the order a caller asks in.
     */
    static CardScope card(Connection c, String principalId, Permission permission, AsOf asOf, Set<String> ids, List<Derivation.Line> lines)
            throws SQLException {
        return fold(principalId, permission, asOf, ids, lines).walledOff(walled(c, principalId, asOf));
    }

    /** The schema's walled_paths: the subtrees the principal is walled off from at the point (valid at, known at; S17 review L2). */
    static List<CallNumber> walled(Connection c, String principalId, AsOf asOf) throws SQLException {
        List<CallNumber> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT n.ltree_path::text, n.rdn_types FROM walled_paths(?, ?, ?) w "
                + "JOIN library_nodes n ON n.node_id = w.node_id")) {
            bind(ps, principalId, ts(asOf.validAt()), ts(asOf.knownAt()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(callNumber(rs, 1));
                }
            }
        }
        return out;
    }

    /** Whether the node lies inside a wall the principal is outside of at the point. */
    private static boolean walledAt(Connection c, String principalId, CallNumber node, AsOf asOf) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM walled_paths(?, ?, ?) w WHERE w.ltree_path @> ?::ltree)")) {
            bind(ps, principalId, ts(asOf.validAt()), ts(asOf.knownAt()), node.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /**
     * The break-glass grants live for the principal at the point (the schema's break_glass_paths), as READ lines of the principal itself:
     * ordinary ALLOWs, so a DENY still wins and a wall is still taken out after them. They bear on READ only (no WRITE, CURATE or ADMIN);
     * an agent has none.
     */
    private static List<Derivation.Line> breakGlass(Connection c, String principalId, Permission permission, AsOf asOf) throws SQLException {
        List<Derivation.Line> out = new ArrayList<>();
        if (!Permission.READ.includes(permission)) {
            return out;
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT n.ltree_path::text, n.rdn_types, g.grant_id, g.opened_at, "
                + "LEAST(g.expires_at, COALESCE(g.closed_at, g.expires_at)), g.change_id FROM break_glass_paths(?, ?, ?) b "
                + "JOIN break_glass_grants g ON g.grant_id = b.grant_id JOIN library_nodes n ON n.node_id = b.node_id ORDER BY g.grant_id")) {
            bind(ps, principalId, ts(asOf.validAt()), ts(asOf.knownAt()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Derivation.Line(Derivation.Via.DIRECT, principalId, List.of(), (UUID) rs.getObject(3), null, callNumber(rs, 1), false,
                            Effect.ALLOW, Permission.READ.name(), BREAK_GLASS, instant(rs, 4), instant(rs, 5), instant(rs, 4), null, null,
                            (UUID) rs.getObject(6)));
                }
            }
        }
        return out;
    }

    /** Whether a live break-glass grant of the principal opens the node for READ at the point. */
    private static boolean breakGlassAt(Connection c, String principalId, CallNumber node, AsOf asOf) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM break_glass_paths(?, ?, ?) b WHERE b.ltree_path @> ?::ltree)")) {
            bind(ps, principalId, ts(asOf.validAt()), ts(asOf.knownAt()), node.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /**
     * Whether the principal reads {@code node} now without any break-glass grant (S17 §2: a read the person could have made anyway is not
     * marked with a grant's id). Its own lines only; an agent's people are the caller's concern, and an agent has no grant.
     */
    static boolean readsWithoutBreakGlass(Connection c, String principalId, CallNumber node) throws SQLException {
        AsOf now = AsOf.now();
        Set<String> ids = identities(c, principalId, now);
        return card(c, principalId, Permission.READ, now, ids, ordinary(c, ids, Permission.READ, now)).covers(node);
    }

    /** The Library Card the lines add up to. Enforcement and the Access Explorer both get their answer here. */
    private static CardScope fold(String principalId, Permission permission, AsOf asOf, Set<String> ids, List<Derivation.Line> lines) {
        Set<CallNumber> allowed = new LinkedHashSet<>();
        Set<CallNumber> denied = new LinkedHashSet<>();
        for (Derivation.Line l : lines) {
            (l.effect() == Effect.ALLOW ? allowed : denied).add(l.at());
        }
        List<CallNumber> deny = outermost(denied).stream().filter(d -> allowed.stream().anyMatch(a -> a.contains(d) || d.contains(a))).toList();
        List<CallNumber> allow = outermost(allowed).stream().filter(a -> deny.stream().noneMatch(d -> d.contains(a))).toList();
        return new CardScope(principalId, permission, asOf, ids, allow, allow.isEmpty() ? List.of() : deny);
    }

    /**
     * Every line that allows or denies {@code permission} to any of {@code ids}: ACL lines, role assignments and the principal's live
     * break-glass grants (READ only), not yet with group paths.
     */
    private static List<Derivation.Line> bearing(Connection c, String principalId, Set<String> ids, Permission permission, AsOf asOf) throws SQLException {
        List<Derivation.Line> out = new ArrayList<>(breakGlass(c, principalId, permission, asOf));
        out.addAll(ordinary(c, ids, permission, asOf));
        return out;
    }

    /** ACL lines and role assignments that bear on {@code permission} for any of {@code ids}. */
    private static List<Derivation.Line> ordinary(Connection c, Set<String> ids, Permission permission, AsOf asOf) throws SQLException {
        List<Derivation.Line> out = new ArrayList<>();
        for (Acl a : acls(c, ids, asOf)) {
            AclEntry e = a.entry();
            if (e.effect() == Effect.ALLOW ? e.permission().includes(permission) : permission.includes(e.permission())) {
                out.add(new Derivation.Line(Derivation.Via.DIRECT, e.principalId(), List.of(), e.id(), null, e.node(), false, e.effect(),
                        e.permission().name(), a.purpose(), e.validFrom(), e.validTo(), a.txFrom(), a.txTo(), e.grantedBy(), null));
            }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT n.ltree_path::text, n.rdn_types, ra.principal_id, ra.assignment_id, ra.role_id, "
                + "nlevel(ra.scope_path) = 0, g.gives, ra.valid_from, ra.valid_to, ra.tx_from, ra.tx_to, ra.granted_by, ra.change_id FROM role_assignments ra "
                // one row per assignment, however many of its role's permissions include the one asked about: the nearest is named
                + "JOIN LATERAL (SELECT rp.permission AS gives FROM role_permissions rp WHERE rp.role_id = ra.role_id AND rp.permission = ANY(?) "
                + "ORDER BY array_position(?::text[], rp.permission) LIMIT 1) g ON TRUE "
                // a role at a node covers its subtree; a role over the whole installation (the empty path) covers every Library
                + "JOIN library_nodes n ON n.ltree_path = ra.scope_path OR (nlevel(ra.scope_path) = 0 AND n.node_type = 'LIBRARY') "
                + "WHERE ra.principal_id = ANY(?) AND" + AT.formatted("ra"))) {
            Array giving = c.createArrayOf("text", giving(permission));
            bind(ps, giving, giving, c.createArrayOf("text", ids.toArray()));
            at(ps, 4, asOf);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Derivation.Line(Derivation.Via.ROLE, rs.getString(3), List.of(), (UUID) rs.getObject(4), rs.getString(5), callNumber(rs, 1),
                            rs.getBoolean(6), Effect.ALLOW, rs.getString(7), null, instant(rs, 8), instant(rs, 9), instant(rs, 10), instant(rs, 11),
                            rs.getString(12), (UUID) rs.getObject(13)));
                }
            }
        }
        return out;
    }

    /** The role permissions that give {@code permission}, the nearest first. */
    private static String[] giving(Permission permission) {
        return CONTENT.entrySet().stream().filter(x -> x.getValue().includes(permission)).sorted(Map.Entry.comparingByValue()).map(Map.Entry::getKey)
                .toArray(String[]::new);
    }

    /**
     * From the principal to each identity, the groups on the shortest way (none for itself). Breadth first over the memberships among
     * {@code ids}, so a cycle or many ways to one group cost no more than the memberships there are.
     */
    private static Map<String, List<String>> groupPaths(Connection c, String principalId, Set<String> ids, AsOf asOf) throws SQLException {
        Map<String, List<String>> paths = new HashMap<>(Map.of(principalId, List.of()));
        if (ids.size() == 1) {
            return paths;
        }
        Map<String, List<String>> groupsOf = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT gm.member_id, gm.group_id FROM group_members gm WHERE gm.member_id = ANY(?) "
                + "AND gm.group_id = ANY(?) AND" + AT.formatted("gm") + "ORDER BY gm.member_id, gm.group_id")) {
            Array all = c.createArrayOf("text", ids.toArray());
            bind(ps, all, all);
            at(ps, 3, asOf);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    groupsOf.computeIfAbsent(rs.getString(1), x -> new ArrayList<>()).add(rs.getString(2));
                }
            }
        }
        ArrayDeque<String> next = new ArrayDeque<>(List.of(principalId));
        while (!next.isEmpty()) {
            String member = next.poll();
            for (String group : groupsOf.getOrDefault(member, List.of())) {
                if (!paths.containsKey(group)) {
                    List<String> path = new ArrayList<>(paths.get(member));
                    path.add(group);
                    paths.put(group, path);
                    next.add(group);
                }
            }
        }
        return paths;
    }

    @Override
    public List<String> candidates(CallNumber node, Permission permission, AsOf asOf, String group, String after, int limit) {
        return tx(c -> {
            String from = after == null ? "" : after;
            List<String> out = new ArrayList<>();
            // ids compare by their bytes, whatever the database's collation: a page never skips or repeats one
            String sql = group != null
                    ? "SELECT DISTINCT gm.member_id COLLATE \"C\" AS id FROM group_members gm WHERE gm.group_id = ? AND" + AT.formatted("gm")
                    : "SELECT a.principal_id COLLATE \"C\" AS id FROM library_acl_history a JOIN library_nodes n ON n.node_id = a.node_id "
                            + "WHERE a.effect = 'ALLOW' AND a.permission = ANY(?) AND n.ltree_path @> ?::ltree AND" + AT.formatted("a")
                            + "UNION SELECT ra.principal_id COLLATE \"C\" FROM role_assignments ra JOIN role_permissions rp ON rp.role_id = ra.role_id "
                            + "WHERE rp.permission = ANY(?) AND ra.scope_path @> ?::ltree AND" + AT.formatted("ra");
            try (PreparedStatement ps = c.prepareStatement("SELECT id FROM (" + sql + ") x WHERE id > ? ORDER BY id LIMIT ?")) {
                int next;
                if (group != null) {
                    ps.setString(1, group);
                    at(ps, 2, asOf);
                    next = 6;
                } else {
                    ps.setArray(1, c.createArrayOf("text", Arrays.stream(Permission.values()).filter(x -> x.includes(permission)).map(Enum::name).toArray()));
                    ps.setString(2, node.ltree());
                    at(ps, 3, asOf);
                    ps.setArray(7, c.createArrayOf("text", giving(permission)));
                    ps.setString(8, node.ltree());
                    at(ps, 9, asOf);
                    next = 13;
                }
                ps.setString(next, from);
                ps.setInt(next + 1, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            }
            return out;
        });
    }

    @Override
    public Set<String> permissionsAt(String principalId, CallNumber node, AsOf asOf) {
        return tx(c -> {
            Set<String> ids = identities(c, principalId, asOf);
            Set<String> out = new TreeSet<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT rp.permission FROM role_assignments ra JOIN role_permissions rp ON rp.role_id = ra.role_id "
                    + "WHERE ra.principal_id = ANY(?) AND ra.scope_path @> ?::ltree AND" + AT.formatted("ra"))) {
                bind(ps, c.createArrayOf("text", ids.toArray()), node.ltree());
                at(ps, 3, asOf);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            }
            // ACL lines at or above the node: a direct ALLOW adds a content permission, a DENY takes it away whatever the roles say
            // (the same rule as scope(), so a check by permission and a check by scope never disagree)
            Set<String> denied = new TreeSet<>();
            for (AclEntry e : lines(c, ids, asOf)) {
                if (!e.node().equals(node) && !e.node().contains(node)) {
                    continue;
                }
                for (Map.Entry<String, Permission> x : CONTENT.entrySet()) {
                    if (e.effect() == Effect.ALLOW && e.permission().includes(x.getValue())) {
                        out.add(x.getKey());
                    } else if (e.effect() == Effect.DENY && x.getValue().includes(e.permission())) {
                        denied.add(x.getKey());
                    }
                }
            }
            // break-glass is an ALLOW of READ at its node (S17 §2), so a DENY above still wins, as in scope()
            if (!out.contains("content.read") && breakGlassAt(c, principalId, node, asOf)) {
                out.add("content.read");
            }
            out.removeAll(denied);
            // a wall takes every permission but the named few away at a node inside it, whatever role gave it (S17 review L1, B1):
            // Authority.holds and require decide here, so a curator or administrator outside the wall answers as one with no grant
            if (walledAt(c, principalId, node, asOf)) {
                out.retainAll(OUTSIDE_A_WALL);
            }
            return out;
        });
    }

    @Override
    public List<AclEntry> aclLines(String principalId, AsOf asOf) {
        return tx(c -> lines(c, identities(c, principalId, asOf), asOf));
    }

    // --------------------------------------------------------------------------------------------------------------------------- helpers

    private static Set<String> identities(Connection c, String principalId, AsOf asOf) throws SQLException {
        Set<String> ids = new LinkedHashSet<>();
        try (PreparedStatement ps = c.prepareStatement(IDENTITIES)) {
            ps.setString(1, principalId);
            at(ps, 2, asOf);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getString(1));
                }
            }
        }
        return ids;
    }

    /** An ACL line with what {@link AclEntry} leaves out. */
    private record Acl(AclEntry entry, String purpose, Instant txFrom, Instant txTo) {
    }

    private static List<AclEntry> lines(Connection c, Set<String> ids, AsOf asOf) throws SQLException {
        return acls(c, ids, asOf).stream().map(Acl::entry).toList();
    }

    private static List<Acl> acls(Connection c, Set<String> ids, AsOf asOf) throws SQLException {
        List<Acl> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT a.acl_event_id, n.ltree_path::text, n.rdn_types, a.principal_id, a.permission, a.effect, "
                + "a.valid_from, a.valid_to, a.granted_by, a.reason, a.purpose, a.tx_from, a.tx_to FROM library_acl_history a JOIN library_nodes n ON n.node_id = a.node_id "
                + "WHERE a.principal_id = ANY(?) AND" + AT.formatted("a") + "ORDER BY n.ltree_path, a.valid_from")) {
            ps.setArray(1, c.createArrayOf("text", ids.toArray()));
            at(ps, 2, asOf);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Acl(new AclEntry((UUID) rs.getObject(1), callNumber(rs, 2), rs.getString(4), Permission.valueOf(rs.getString(5)),
                            Effect.valueOf(rs.getString(6)), instant(rs, 7), instant(rs, 8), rs.getString(9), rs.getString(10)),
                            rs.getString(11), instant(rs, 12), instant(rs, 13)));
                }
            }
        }
        return out;
    }

    /** Drops every Call Number that sits under another one in the set. */
    private static List<CallNumber> outermost(Set<CallNumber> set) {
        return set.stream().filter(x -> set.stream().noneMatch(y -> !y.equals(x) && y.contains(x))).sorted((a, b) -> a.ltree().compareTo(b.ltree())).toList();
    }

    private static String kind(Connection c, String principalId, boolean lock) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT kind FROM principals WHERE principal_id = ? AND active" + (lock ? " FOR UPDATE" : ""))) {
            ps.setString(1, principalId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccessException("no active principal " + principalId);
                }
                return rs.getString(1);
            }
        }
    }

    private static UUID nodeId(Connection c, CallNumber cn) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id FROM library_nodes WHERE ltree_path = ?::ltree FOR SHARE")) {
            ps.setString(1, cn.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccessException("no node " + cn);
                }
                return (UUID) rs.getObject(1);
            }
        }
    }

    private static CallNumber callNumber(ResultSet rs, int col) throws SQLException {
        Array types = rs.getArray(col + 1);
        return CallNumber.fromLtree(rs.getString(col), Arrays.asList((String[]) types.getArray()));
    }

    private static void at(PreparedStatement ps, int first, AsOf asOf) throws SQLException {
        ps.setObject(first, ts(asOf.validAt()));
        ps.setObject(first + 1, ts(asOf.validAt()));
        ps.setObject(first + 2, ts(asOf.knownAt()));
        ps.setObject(first + 3, ts(asOf.knownAt()));
    }

    static OffsetDateTime ts(Instant t) {
        return t == null ? null : t.atOffset(ZoneOffset.UTC);
    }

    static Instant instant(ResultSet rs, int col) throws SQLException {
        OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    static void bind(PreparedStatement ps, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            ps.setObject(i + 1, args[i]);
        }
    }

    private static int run(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        }
    }

    private void update(String sql, int expected, String refusal, Object... args) {
        tx(c -> {
            if (run(c, sql, args) != expected) {
                throw new AccessException(refusal);
            }
            return null;
        });
    }

    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    /** One transaction; rolled back on any failure. Storage errors become {@link AccessException}. */
    private <T> T tx(Work<T> work) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                T out = work.run(c);
                c.commit();
                return out;
            } catch (RuntimeException | SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new AccessException("access control storage failed: " + e.getMessage(), e);
        }
    }
}
