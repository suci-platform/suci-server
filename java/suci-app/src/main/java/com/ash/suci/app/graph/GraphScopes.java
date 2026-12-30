// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.epoch.EpochClock.Reading;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.persistence.PgStacks;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * The leak boundary of the graph (Sprint 9): what one reader may query, as a {@link GraphScope.Rule.Subtrees}. It is their Library Card for
 * content READ, now: the Time Machine moves the Editions and statements read ({@code validAt}, {@code knownAt}), so a leaver or a reader
 * whose role ended cannot read the past they no longer may. As of a time (S14 §5, owner decision 4) it is also met with their card as of
 * {@code knownAt}, by {@link AsOfScope}: what they could read then and may read now.
 *
 * <p>An agent reads no more than the people answerable for it, by {@link Authority#scope}, the rule every other door applies. Reads that
 * reach content through system-admin are flagged privileged, as every other content read is.
 *
 * <p>The reader's rights are always their rights now, so they come from the epoch caches (Sprint 10), all from one reading of the epochs
 * taken before anything is used.
 */
@Component
public class GraphScopes {

    /**
     * What a reader may query: the rule (empty when they may read nothing at all), whether it is privileged, and, for an agent, the people
     * behind it ({@code onBehalfOf} is how the audit names them) and whether it holds nothing (nobody behind it, or anyone behind it gone):
     * then no node is there for it either.
     */
    public record Reader(String principal, Optional<GraphScope.Rule.Subtrees> rule, boolean privileged, List<String> behind, boolean blocked) {
        public Reader {
            behind = List.copyOf(behind);
        }

        public String onBehalfOf() {
            return behind.isEmpty() ? null : String.join(",", behind);
        }
    }

    private final Authority authority;
    private final PgStacks stacks;

    public GraphScopes(Authority authority, PgStacks stacks) {
        this.authority = authority;
        this.stacks = stacks;
    }

    /**
     * The reader's scope for a read of now that carries these instants (the reader's card now only). A read as of a time named by the caller
     * uses {@link #forReader(String, AsOfScope.Pair)}.
     */
    public Reader forReader(String principal, Instant validAt, Instant knownAt) {
        return forReader(principal, new AsOfScope.Pair(validAt, knownAt, false, false));
    }

    /**
     * The reader's scope at {@code at.validAt()}, as known at {@code at.knownAt()}: their card now, met, when the pair reaches back, with their
     * card as of {@code knownAt} ({@link AsOfScope#scope}).
     */
    public Reader forReader(String principal, AsOfScope.Pair at) {
        Instant validAt = at.validAt(), knownAt = at.knownAt();
        if (authority.standIn(principal)) {
            List<CallNumber> libraries = stacks.children(null, null, 10_000).stream().map(PgStacks.Node::callNumber).toList();
            return new Reader(principal, subtrees(libraries, List.of(), validAt, knownAt), true, List.of(), false);
        }
        // the one rule every door applies: an agent meets the people behind it, and reads nothing if any of them is gone
        Reading now = authority.read();
        SubtreeScope card = AsOfScope.scope(authority, now, principal, Permission.READ, at);
        Authority.Behind behind = authority.behind(now, principal);
        boolean privileged = false;
        for (CallNumber a : card.allowed()) {
            if (authority.rolesAt(now, principal, a).contains("system-admin")) {
                privileged = true;
                break;
            }
        }
        return new Reader(principal, subtrees(card.allowed(), card.denied(), validAt, knownAt), privileged, behind.people(), behind.holdsNothing());
    }

    private static Optional<GraphScope.Rule.Subtrees> subtrees(List<CallNumber> allowed, List<CallNumber> denied, Instant validAt, Instant knownAt) {
        return allowed.isEmpty() ? Optional.empty() : Optional.of(new GraphScope.Rule.Subtrees(allowed, denied, validAt, knownAt));
    }
}
