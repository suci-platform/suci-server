// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.shelves;

import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.epoch.EpochClock.Reading;
import com.ash.suci.shelves.NodeScope;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.Viewer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * The one place a {@link Viewer} and a {@link PgShelves.Grantee} are built from {@link Authority}, so the REST API, the MCP tools and the
 * approval handlers cut to the same scope. An agent's scope is already met with everyone behind it.
 */
@Component
public class ShelfViewers {

    private final Authority authority;
    private final DataSource ds;

    public ShelfViewers(Authority authority, DataSource ds) {
        this.authority = authority;
        this.ds = ds;
    }

    public Viewer viewer(String principal) {
        Reading r = authority.read();
        Authority.Behind behind = authority.standIn(principal) ? new Authority.Behind(false, List.of(), true) : authority.behind(r, principal);
        // an agent with anyone behind it gone holds nothing, which a Viewer reads from an empty list
        List<String> people = behind.holdsNothing() ? List.of() : behind.people();
        return new Viewer(principal, behind.agent(), people, scope(r, principal, Permission.READ), scope(r, principal, Permission.CURATE),
                authority.holds(principal, "audit.read", null),
                (permission, node) -> node == null ? authority.power(principal, permission) : authority.holds(principal, permission, node));
    }

    /**
     * Whom a share is for. A principal that does not exist gets a scope of nothing, so {@code PgShelves.share} refuses it with its own
     * sentence after it has checked the caller.
     */
    public PgShelves.Grantee grantee(String principal) {
        String kind = "USER";
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT kind FROM principals WHERE principal_id = ?")) {
            ps.setString(1, principal);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    kind = rs.getString(1);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the principal could not be read", e);
        }
        return new PgShelves.Grantee(principal, kind, scope(authority.read(), principal, Permission.READ));
    }

    /**
     * The scope a member read at {@code at} is cut to (S14 §5): the viewer's READ scope now, met, when the pair reaches back, with their scope
     * as of {@code knownAt} ({@link AsOfScope#scope}). Never wider than {@code v.read()}; whether the Shelf is there stays decided by
     * {@code v.read()}.
     */
    public NodeScope memberScope(Viewer v, AsOfScope.Pair at) {
        if (!at.then() || authority.standIn(v.principal()) || v.read().empty()) {
            return v.read();
        }
        SubtreeScope s = AsOfScope.scope(authority, authority.read(), v.principal(), Permission.READ, at);
        return s.allowed().isEmpty() ? NodeScope.NONE : NodeScope.of(s.allowed(), s.denied());
    }

    private NodeScope scope(Reading r, String principal, Permission permission) {
        if (authority.standIn(principal)) {
            return NodeScope.ALL;
        }
        SubtreeScope s = authority.scopeNow(r, principal, permission);
        return NodeScope.of(s.allowed(), s.denied());
    }
}
