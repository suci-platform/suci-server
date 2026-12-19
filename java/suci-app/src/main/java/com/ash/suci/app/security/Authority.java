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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * What a person may do at a node, now: the RBAC permissions their roles give over it. The development user (sign-in off) holds everything.
 * A power "somewhere" (the profile's powers) decides menus; this decides each action, at its node.
 *
 * <p>An agent does no more than the people answerable for it: it holds a permission at a node only if it does and so does every person
 * behind it, its sponsor (or, for an agent made before sponsors were recorded, everyone who issued it a key). An agent with nobody behind
 * it, or with anyone behind it inactive, holds nothing: a sponsor's deactivation takes effect on their agents at once, wherever they read.
 */
@Component
public class Authority {

    private final AccessControl access;
    private final Identities identities;
    private final DataSource ds;
    private final boolean signInOff;

    public Authority(AccessControl access, Identities identities, DataSource ds, SuciConfig config) {
        this.access = access;
        this.identities = identities;
        this.ds = ds;
        this.signInOff = !config.auth().enabled();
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
        if (!own(user, permission, node)) {
            return false;
        }
        if (!"AGENT".equals(profile.kind())) {
            return true;
        }
        Behind behind = behind(user);
        if (!behind.agent()) {
            return true;
        }
        if (behind.holdsNothing()) {
            return false;
        }
        for (String person : behind.people()) {
            if (!own(person, permission, node)) {
                return false;
            }
        }
        return true;
    }

    private boolean own(String user, String permission, CallNumber node) {
        return node == null ? access.installationPermissions(user, now()).contains(permission) : access.permissionsAt(user, node, now()).contains(permission);
    }

    /**
     * The subtrees where the principal holds {@code permission} as of {@code asOf}: their Library Card, met, for an agent, with the card of
     * every person behind it (the same rule as {@link #holds}, for a whole query at once).
     */
    public SubtreeScope scope(String principal, Permission permission, AsOf asOf) {
        CardScope card = access.scope(principal, permission, asOf);
        SubtreeScope s = new SubtreeScope(card.allowed(), card.denied());
        Behind behind = behind(principal);
        if (!behind.agent()) {
            return s;
        }
        if (behind.holdsNothing()) {
            return new SubtreeScope(List.of(), List.of());
        }
        for (String person : behind.people()) {
            CardScope theirs = access.scope(person, permission, asOf);
            s = SubtreeScope.intersect(s, new SubtreeScope(theirs.allowed(), theirs.denied()));
        }
        return s;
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

    public void require(String user, String permission, CallNumber node) {
        if (!holds(user, permission, node)) {
            throw new SuciException(ErrorCode.FORBIDDEN, "this needs " + permission + (node == null ? " over the installation" : " over " + node));
        }
    }

    public Set<String> rolesAt(String user, CallNumber node) {
        return standIn(user) ? Set.of() : access.rolesAt(user, node, now());
    }

    public static AsOf now() {
        return AsOf.valid(Instant.now());
    }
}
