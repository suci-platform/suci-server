// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.hosted.Residencies;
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
 * <p>S15 foundation: the signature and rule 1. The {@code s15-models} lane reads the policies (rule 2); until then every Edition answers as if
 * no policy were set, which is {@code local} only.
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
        return Residencies.LOCAL;
    }

    protected DataSource dataSource() {
        return ds;
    }
}
