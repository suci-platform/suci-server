// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.hosted.Residencies;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgEditions;
import javax.sql.DataSource;

/**
 * Whether a passage may be sent to an embedder of a residency (S15 §2). Two rules, in this order:
 * <ol>
 * <li><b>Sealed content never leaves.</b> A passage of an ENVELOPE Edition goes only to a {@code local} embedder. A personal-data Edition is
 * always ENVELOPE ({@code PgEditionKeys.decide} refuses it anything else), so the one test covers both doors, as Tier 3's does. This is
 * answered before any policy is read, and no setting or policy reaches it.</li>
 * <li><b>Per node.</b> The nearest {@code embed_policies} row above the Edition's node wins; a locked row stops a wider one below; no row means
 * {@code local}, so approving a hosted model sends nothing until a policy is widened.</li>
 * </ol>
 *
 * <p>Rule 2 reads {@link EmbedPolicies} each time it is asked (one indexed query on the Edition's path), so a narrowing stops the next send at
 * once, on every node. Without a database (tests of rule 1) every Edition answers {@code local}. Stateless; safe on any thread.
 */
public class EmbedPolicy {

    /** The one {@code protection} that is not sealed: any other value (ENVELOPE today, anything added later) stays local. */
    static final String CLEAR = "NONE";

    private final DataSource ds;

    public EmbedPolicy(DataSource ds) {
        this.ds = ds;
    }

    /**
     * Whether a passage of {@code edition} may be sent to an embedder of {@code residency} ({@code local}, {@code bank-cloud} or {@code external};
     * anything else is refused with IllegalArgumentException).
     */
    public final boolean allows(PgEditions.Card edition, String residency) {
        Residencies.of(residency);
        if (!CLEAR.equals(edition.protection())) {
            return Residencies.LOCAL.equals(residency);
        }
        return Residencies.within(residency, furthest(edition));
    }

    /** How far the nearest policy above the Edition's node lets its passages travel; {@code local} where there is none. */
    protected String furthest(PgEditions.Card edition) {
        if (ds == null || edition.volume() == null) {
            return Residencies.LOCAL;
        }
        return Jdbc.tx(ds, c -> EmbedPolicies.furthest(c, edition.volume()));
    }

    protected DataSource dataSource() {
        return ds;
    }
}
