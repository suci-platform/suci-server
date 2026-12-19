// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.app.security.Authority;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Permission;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.persistence.PgStacks;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * The leak boundary of the graph (Sprint 9): what one reader may query, as a {@link GraphScope.Rule.Subtrees}. It is their Library Card for
 * content READ, now: the Time Machine moves the Editions and statements read ({@code validAt}, {@code knownAt}), never the reader's rights,
 * so a leaver or a reader whose role ended cannot read the past they no longer may.
 *
 * <p>An agent reads no more than the person answerable for it: its card is intersected with its sponsor's (or, for an agent made before
 * sponsors were recorded, with that of every person who issued it a key; an agent with nobody behind it reads nothing). Reads that reach
 * content through system-admin are flagged privileged, as every other content read is.
 */
@Component
public class GraphScopes {

    /**
     * What a reader may query: the rule (empty when they may read nothing at all), whether it is privileged, and, for an agent, the people
     * behind it ({@code onBehalfOf} is how the audit names them).
     */
    public record Reader(String principal, Optional<GraphScope.Rule.Subtrees> rule, boolean privileged, List<String> behind) {
        public Reader {
            behind = List.copyOf(behind);
        }

        public String onBehalfOf() {
            return behind.isEmpty() ? null : String.join(",", behind);
        }
    }

    private final AccessControl access;
    private final Authority authority;
    private final PgStacks stacks;
    private final DataSource ds;

    public GraphScopes(AccessControl access, Authority authority, PgStacks stacks, DataSource ds) {
        this.access = access;
        this.authority = authority;
        this.stacks = stacks;
        this.ds = ds;
    }

    /** The reader's scope at {@code validAt}, as known at {@code knownAt}. */
    public Reader forReader(String principal, Instant validAt, Instant knownAt) {
        AsOf now = AsOf.now();
        if (authority.standIn(principal)) {
            List<CallNumber> libraries = stacks.children(null, null, 10_000).stream().map(PgStacks.Node::callNumber).toList();
            return new Reader(principal, subtrees(libraries, List.of(), validAt, knownAt), true, List.of());
        }
        CardScope card = access.scope(principal, Permission.READ, now);
        List<CallNumber> allowed = card.allowed();
        List<CallNumber> denied = card.denied();
        Behind behind = behind(principal);
        if (behind.agent()) {
            if (behind.people().isEmpty()) {
                allowed = List.of();
            }
            for (String person : behind.people()) {
                CardScope theirs = access.scope(person, Permission.READ, now);
                Scope s = intersect(new Scope(allowed, denied), new Scope(theirs.allowed(), theirs.denied()));
                allowed = s.allowed();
                denied = s.denied();
            }
        }
        boolean privileged = false;
        for (CallNumber a : allowed) {
            if (access.rolesAt(principal, a, now).contains("system-admin")) {
                privileged = true;
                break;
            }
        }
        return new Reader(principal, subtrees(allowed, denied, validAt, knownAt), privileged, behind.people());
    }

    private static Optional<GraphScope.Rule.Subtrees> subtrees(List<CallNumber> allowed, List<CallNumber> denied, Instant validAt, Instant knownAt) {
        return allowed.isEmpty() ? Optional.empty() : Optional.of(new GraphScope.Rule.Subtrees(allowed, denied, validAt, knownAt));
    }

    /** Allowed and denied subtrees. */
    record Scope(List<CallNumber> allowed, List<CallNumber> denied) {
    }

    /**
     * What both scopes admit: each pair of allowed subtrees meets at the deeper one (or not at all), and a denial of either holds. A subtree
     * left wholly inside a denial is dropped; the denials kept are those that cut into what is left.
     */
    static Scope intersect(Scope a, Scope b) {
        Set<CallNumber> allowed = new LinkedHashSet<>();
        for (CallNumber x : a.allowed()) {
            for (CallNumber y : b.allowed()) {
                if (x.contains(y)) {
                    allowed.add(y);
                } else if (y.contains(x)) {
                    allowed.add(x);
                }
            }
        }
        Set<CallNumber> deny = new LinkedHashSet<>(a.denied());
        deny.addAll(b.denied());
        List<CallNumber> keptAllowed = outermost(allowed).stream().filter(x -> deny.stream().noneMatch(d -> d.contains(x))).toList();
        List<CallNumber> keptDenied = outermost(deny).stream().filter(d -> keptAllowed.stream().anyMatch(x -> x.contains(d))).toList();
        return new Scope(keptAllowed, keptAllowed.isEmpty() ? List.of() : keptDenied);
    }

    /** The narrowest of a scope and one subtree ({@code under}): what is allowed beneath or above it, met at the deeper node. */
    static Scope under(Scope s, CallNumber under) {
        return intersect(s, new Scope(List.of(under), List.of()));
    }

    private static List<CallNumber> outermost(Set<CallNumber> set) {
        List<CallNumber> out = new ArrayList<>();
        for (CallNumber x : set) {
            if (set.stream().noneMatch(y -> !y.equals(x) && y.contains(x))) {
                out.add(x);
            }
        }
        out.sort((p, q) -> p.ltree().compareTo(q.ltree()));
        return out;
    }

    /** Whether the principal is an agent, and the people answerable for it. */
    record Behind(boolean agent, List<String> people) {
    }

    Behind behind(String principal) {
        try (Connection c = ds.getConnection()) {
            String sponsor;
            try (PreparedStatement ps = c.prepareStatement("SELECT kind, sponsor FROM principals WHERE principal_id = ?")) {
                ps.setString(1, principal);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || !"AGENT".equals(rs.getString(1))) {
                        return new Behind(false, List.of());
                    }
                    sponsor = rs.getString(2);
                }
            }
            if (sponsor != null) {
                return new Behind(true, List.of(sponsor));
            }
            List<String> issuers = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT created_by FROM access_keys WHERE principal_id = ? AND created_by <> ? "
                    + "ORDER BY created_by")) {
                ps.setString(1, principal);
                ps.setString(2, principal);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        issuers.add(rs.getString(1));
                    }
                }
            }
            return new Behind(true, List.copyOf(issuers));
        } catch (SQLException e) {
            throw new IllegalStateException("the principal could not be read: " + e.getMessage(), e);
        }
    }
}
