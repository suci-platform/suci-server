// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.security;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.identity.Identities;
import com.ash.suci.core.identity.UserProfile;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.epoch.EpochClock.Reading;
import com.ash.suci.persistence.Epochs;
import com.ash.suci.persistence.PgStacks;
import com.ash.suci.persistence.epoch.EpochCache;
import com.ash.suci.persistence.epoch.NowAccess;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * What a person may do at a node, now: the RBAC permissions their roles give over it. The development user (sign-in off) holds everything.
 * A power "somewhere" (the profile's powers) decides menus; this decides each action, at its node.
 *
 * <p>An agent does no more than the people answerable for it: it holds a permission at a node only if it does and so does every person
 * behind it, its sponsor (or, for an agent made before sponsors were recorded, everyone who issued it a key). An agent with nobody behind
 * it, or with anyone behind it inactive, holds nothing: a sponsor's deactivation takes effect on their agents at once, wherever they read.
 *
 * <p>Questions about now go through the epoch caches ({@link NowAccess}, Sprint 10): one reading of the epochs per question, taken before
 * anything is computed or used, so a change committed before the question is always seen. As-of questions ({@link #scope}) are never cached.
 */
@Component
public class Authority {

    private final AccessControl access;
    private final Identities identities;
    private final DataSource ds;
    private final PgStacks stacks;
    private final boolean signInOff;
    private final NowAccess now;
    private final EpochCache<String, Behind> behindNow;

    public Authority(AccessControl access, Identities identities, DataSource ds, PgStacks stacks, SuciConfig config, NowAccess now) {
        this.access = access;
        this.identities = identities;
        this.ds = ds;
        this.stacks = stacks;
        this.signInOff = !config.auth().enabled();
        this.now = now;
        // who is behind an agent: principals (sponsor, active) and access_keys (who issued them), both of which bump acl; no dates
        this.behindNow = new EpochCache<>("agent-behind", now.clock(), Set.of(Epochs.ACL), 50_000);
    }

    /** The stand-in for every call while sign-in is off (development only). With sign-in on, that name is an ordinary account. */
    public boolean standIn(String user) {
        return signInOff && TokenFilter.DEV_USER.equals(user);
    }

    public UserProfile profile(String user) {
        if (standIn(user)) {
            return new UserProfile(user, "Development admin", "USER", List.of("*"), List.of("*"), true, false);
        }
        return identities.profile(user).orElseThrow(() -> new SuciException(ErrorCode.UNAUTHENTICATED, "session ended: sign in again"));
    }

    /**
     * Holds {@code permission} over {@code node}; for null, over the whole installation (a role assigned there, not at one Library): a
     * system-admin of one Library may not grant platform roles.
     */
    public boolean holds(String user, String permission, CallNumber node) {
        UserProfile profile = profile(user);
        if (profile.powers().contains("*")) {
            return true;
        }
        Reading r = now.read();
        if (!own(r, user, permission, node)) {
            return false;
        }
        if (!"AGENT".equals(profile.kind())) {
            return true;
        }
        Behind behind = behind(r, user);
        if (!behind.agent()) {
            return true;
        }
        if (behind.holdsNothing()) {
            return false;
        }
        for (String person : behind.people()) {
            if (!own(r, person, permission, node)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Holds {@code permission} somewhere (a power: what the profile's powers say), met, for an agent, with every person behind it. For doors
     * gated by a power rather than at a node: the audit log, the configuration, approving. It tests an installation-wide power per
     * principal: the agent may hold it at one node and its person at another, and both pass. If a power door ever becomes node-scoped,
     * intersect by node instead (as {@link #reachable} does), or an agent gains the power where only one of them holds it.
     */
    public boolean power(String user, String permission) {
        UserProfile profile = profile(user);
        if (profile.powers().contains("*")) {
            return true;
        }
        if (!profile.powers().contains(permission)) {
            return false;
        }
        return everyoneBehind(user, person -> identities.profile(person).map(x -> x.powers().contains(permission)).orElse(false));
    }

    /**
     * An administrator (a permission of area ADMIN somewhere), met, for an agent, with every person behind it. Like {@link #power} it
     * tests an installation-wide power per principal, not at a node: a door that becomes node-scoped must intersect by node instead.
     */
    public boolean admin(String user) {
        UserProfile profile = profile(user);
        if (profile.powers().contains("*")) {
            return true;
        }
        if (!profile.admin()) {
            return false;
        }
        return everyoneBehind(user, person -> identities.profile(person).map(UserProfile::admin).orElse(false));
    }

    /**
     * Of {@code nodes}, those the principal may see in the Stacks (a role at, above or below each), met, for an agent, with every person
     * behind it; nothing for an agent that holds nothing.
     */
    public Set<CallNumber> reachable(String user, List<CallNumber> nodes) {
        List<String> seers = seers(user);
        return seers == null ? Set.copyOf(nodes) : stacks.reachableByAll(seers, nodes);
    }

    /** How many children of a node the principal may see, by the rule of {@link #reachable}: a count never includes a node it hides. */
    public int reachableChildren(String user, CallNumber node, int all) {
        List<String> seers = seers(user);
        return seers == null ? all : stacks.reachableChildrenByAll(seers, node);
    }

    /**
     * The principals whose Stacks views are met for {@code user}: the principal, and for an agent everyone behind it; none for an agent
     * holding nothing; null for the development stand-in, who sees everything.
     */
    public List<String> seers(String user) {
        if (profile(user).powers().contains("*")) {
            return null;
        }
        Behind behind = behind(user);
        if (!behind.agent()) {
            return List.of(user);
        }
        if (behind.holdsNothing()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        out.add(user);
        out.addAll(behind.people());
        return out;
    }

    private boolean everyoneBehind(String user, java.util.function.Predicate<String> test) {
        Behind behind = behind(user);
        if (!behind.agent()) {
            return true;
        }
        if (behind.holdsNothing()) {
            return false;
        }
        for (String person : behind.people()) {
            if (!test.test(person)) {
                return false;
            }
        }
        return true;
    }

    private boolean own(Reading r, String user, String permission, CallNumber node) {
        return node == null ? now.installationPermissions(r, user).contains(permission) : now.permissionsAt(r, user, node).contains(permission);
    }

    /**
     * {@link #scope} now, from the epoch caches: the principal's Library Card, met, for an agent, with the card of every person behind it,
     * all as of one reading.
     */
    public SubtreeScope scopeNow(Reading r, String principal, Permission permission) {
        return met(now.scope(r, principal, permission), behind(r, principal), person -> now.scope(r, person, permission));
    }

    /**
     * A Library Card met, for an agent, with the card of every person behind it: the one place where the two are put together, for
     * enforcement (now and as of a time) and for the Access Explorer.
     */
    public static SubtreeScope met(CardScope card, Behind behind, Function<String, CardScope> theirCard) {
        SubtreeScope s = new SubtreeScope(card.allowed(), card.denied());
        if (!behind.agent()) {
            return s;
        }
        if (behind.holdsNothing()) {
            return new SubtreeScope(List.of(), List.of());
        }
        for (String person : behind.people()) {
            CardScope theirs = theirCard.apply(person);
            s = SubtreeScope.intersect(s, new SubtreeScope(theirs.allowed(), theirs.denied()));
        }
        return s;
    }

    /** A reading of the epochs, for several questions about now that must agree with each other. */
    public Reading read() {
        return now.read();
    }

    /** {@link #behind(String)} as of a reading, from the cache. */
    public Behind behind(Reading r, String principal) {
        return behindNow.get(r, principal, x -> new EpochCache.Computed<>(behind(principal), null));
    }

    /** The roles the user holds over the node at a reading (none for the development stand-in). */
    public Set<String> rolesAt(Reading r, String user, CallNumber node) {
        return standIn(user) ? Set.of() : now.rolesAt(r, user, node);
    }

    /**
     * The subtrees where the principal holds {@code permission} as of {@code asOf}: their Library Card, met, for an agent, with the card of
     * every person behind it (the same rule as {@link #holds}, for a whole query at once).
     */
    public SubtreeScope scope(String principal, Permission permission, AsOf asOf) {
        return met(access.scope(principal, permission, asOf), behind(principal), person -> access.scope(person, permission, asOf));
    }

    /**
     * The subtrees where the principal holds a named role permission now, such as {@code task.work}: the rule of {@link #holds} for a whole query
     * at once. A role at a node covers its subtree, a role over the installation every Library; roles reach the principal directly or through
     * their groups; an agent's is met with every person behind it, and an agent holding nothing holds it nowhere. Named permissions come from
     * roles only (ACL lines carry the content ladder, {@link Permission}). Not walled (S17 review ruling 4): every caller meets it with the
     * reader's Library Card, which is.
     */
    public SubtreeScope where(String principal, String permission) {
        UserProfile profile = profile(principal);
        if (profile.powers().contains("*")) {
            return new SubtreeScope(libraries(), List.of());
        }
        SubtreeScope s = rolesWhere(principal, permission);
        Behind behind = behind(principal);
        if (!behind.agent()) {
            return s;
        }
        if (behind.holdsNothing()) {
            return new SubtreeScope(List.of(), List.of());
        }
        for (String person : behind.people()) {
            s = SubtreeScope.intersect(s, rolesWhere(person, permission));
        }
        return s;
    }

    private SubtreeScope rolesWhere(String principal, String permission) {
        Set<String> ids = access.scope(principal, Permission.READ, now()).identities();
        Instant at = Instant.now();
        List<CallNumber> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT DISTINCT n.call_number FROM role_assignments ra "
                + "JOIN role_permissions rp ON rp.role_id = ra.role_id AND rp.permission = ? "
                + "JOIN library_nodes n ON n.ltree_path = ra.scope_path OR (nlevel(ra.scope_path) = 0 AND n.node_type = 'LIBRARY') "
                + "WHERE ra.principal_id = ANY (?) AND ra.valid_from <= ? AND (ra.valid_to IS NULL OR ra.valid_to > ?) "
                + "AND ra.tx_from <= ? AND (ra.tx_to IS NULL OR ra.tx_to > ?)")) {
            ps.setString(1, permission);
            ps.setArray(2, c.createArrayOf("text", ids.toArray()));
            for (int i = 3; i <= 6; i++) {
                ps.setObject(i, at.atOffset(java.time.ZoneOffset.UTC));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(CallNumber.parse(rs.getString(1)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the principal's roles could not be read", e);
        }
        return new SubtreeScope(out, List.of());
    }

    private List<CallNumber> libraries() {
        List<CallNumber> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT call_number FROM library_nodes WHERE node_type = 'LIBRARY'");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(CallNumber.parse(rs.getString(1)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the Libraries could not be read", e);
        }
        return out;
    }

    /**
     * Whether the principal is an agent, the people answerable for it, and whether every one of them is still active (a key issuer who is
     * no principal at all counts as inactive).
     */
    public record Behind(boolean agent, List<String> people, boolean allActive) {
        public Behind {
            people = List.copyOf(people);
        }

        /** An agent with nobody answerable for it, or with anyone behind it gone, holds nothing. */
        public boolean holdsNothing() {
            return agent && (people.isEmpty() || !allActive);
        }
    }

    public Behind behind(String principal) {
        try (Connection c = ds.getConnection()) {
            String sponsor;
            try (PreparedStatement ps = c.prepareStatement("SELECT kind, sponsor FROM principals WHERE principal_id = ?")) {
                ps.setString(1, principal);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || !"AGENT".equals(rs.getString(1))) {
                        return new Behind(false, List.of(), true);
                    }
                    sponsor = rs.getString(2);
                }
            }
            List<String> people = new ArrayList<>();
            if (sponsor != null) {
                people.add(sponsor);
            } else {
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT DISTINCT created_by FROM access_keys WHERE principal_id = ? AND created_by <> ? ORDER BY created_by")) {
                    ps.setString(1, principal);
                    ps.setString(2, principal);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            people.add(rs.getString(1));
                        }
                    }
                }
            }
            int active = 0;
            if (!people.isEmpty()) {
                try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM principals WHERE principal_id = ANY (?) AND active")) {
                    ps.setArray(1, c.createArrayOf("text", people.toArray()));
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        active = rs.getInt(1);
                    }
                }
            }
            return new Behind(true, people, active == people.size());
        } catch (SQLException e) {
            throw new IllegalStateException("the principal could not be read", e);
        }
    }

    /**
     * Refuses unless the principal holds {@code permission} at {@code node}. A node that is not there, or that the principal cannot see in
     * the Stacks (a wall it is outside of included, S17 review B2), answers the 404 of a missing node; 403 is left for a node the principal
     * sees but may not change.
     */
    public void require(String user, String permission, CallNumber node) {
        if (!holds(user, permission, node)) {
            // both asked always, never one short-circuiting the other, so a walled node and a missing one cost the same (v11 ruling 9, t1a)
            boolean there = node != null && exists(node);
            boolean seen = node != null && !reachable(user, List.of(node)).isEmpty();
            if (node != null && (!there || !seen)) {
                throw new SuciException(ErrorCode.NOT_FOUND, "there is no node " + node);   // the Stacks door's own sentence
            }
            throw new SuciException(ErrorCode.FORBIDDEN, "this needs " + permission + (node == null ? " over the installation" : " over " + node));
        }
    }

    /** Whether a node with this Call Number is in the Directory now. */
    public boolean exists(CallNumber node) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT 1 FROM library_nodes WHERE ltree_path = ?::ltree")) {
            ps.setString(1, node.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the Directory could not be read", e);
        }
    }

    public Set<String> rolesAt(String user, CallNumber node) {
        return standIn(user) ? Set.of() : now.rolesAt(user, node);
    }

    public static AsOf now() {
        return AsOf.valid(Instant.now());
    }
}
