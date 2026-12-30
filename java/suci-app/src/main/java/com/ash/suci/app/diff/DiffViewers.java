// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.diff;

import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.app.feed.AsOfAccess;
import com.ash.suci.app.graph.GraphScopes;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.Permission;
import com.ash.suci.diff.DiffViewer;
import com.ash.suci.diff.DiffVocabulary;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * Builds the {@link DiffViewer} of one request from the rules every other door applies, so the diff decides no access of its own (S16 §2):
 *
 * <ul>
 * <li><b>compare</b>: the caller's card for content READ now ({@link GraphScopes}, met with every person behind an agent) and
 * {@code edition.compare} at the Volume ({@link Authority#holds}, met the same way). An agent with nobody behind it, or with anyone behind it
 * gone, compares nothing.</li>
 * <li><b>curate</b>: {@code content.curate} at the Volume, by {@link Authority#holds}; only there may a held Edition be a side.</li>
 * <li><b>then</b>: the caller's card as of an instant ({@link AsOfAccess}, S14's rule), loaded once per request on its own connection;
 * null for the development stand-in.</li>
 * <li><b>graphs</b>: Domain KGs reach a reader through the Edition graphs they are sliced from (the {@code GraphScope} rule admits every
 * Domain KG's slices of an Edition in scope), so a reader with any scope at all sees them, and a blocked one none.</li>
 * </ul>
 * One viewer is one request's: {@link AsOfAccess} keeps its stretches and is not shared between threads.
 */
@Component
public class DiffViewers {

    private final Authority authority;
    private final AccessControl access;
    private final GraphScopes scopes;
    private final DataSource ds;

    public DiffViewers(Authority authority, AccessControl access, GraphScopes scopes, DataSource ds) {
        this.authority = authority;
        this.access = access;
        this.scopes = scopes;
        this.ds = ds;
    }

    public DiffViewer of(String who) {
        Instant now = Instant.now();
        GraphScopes.Reader reader = scopes.forReader(who, AsOfScope.Pair.now(now));
        if (authority.standIn(who)) {
            return new DiffViewer(who, null, true, n -> true, n -> true, null, kg -> true);
        }
        if (reader.blocked() || reader.rule().isEmpty()) {
            return new DiffViewer(who, reader.onBehalfOf(), reader.privileged(), DiffViewer.Covers.NONE, DiffViewer.Covers.NONE, (v, at) -> false,
                    DiffViewer.Graphs.NONE);
        }
        SubtreeScope card = new SubtreeScope(reader.rule().get().allowed(), reader.rule().get().denied());
        AsOfAccess then = new AsOfAccess(authority, access, who, reader.behind());
        try (Connection c = ds.getConnection()) {
            then.load(c, Instant.EPOCH, now);
        } catch (SQLException e) {
            throw new IllegalStateException("The reader's grant history could not be read.", e);
        }
        return new DiffViewer(who, reader.onBehalfOf(), reader.privileged(),
                n -> card.covers(n) && authority.holds(who, DiffVocabulary.COMPARE, n),
                n -> authority.holds(who, "content.curate", n),
                (volume, at) -> then.covers(Permission.READ, volume, at),
                kg -> true);
    }
}
