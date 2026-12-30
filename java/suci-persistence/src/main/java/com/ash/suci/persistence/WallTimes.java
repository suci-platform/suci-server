// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

/**
 * When walls, crossings and break-glass change a principal's scope by time alone (S17 §1, §2). A crossing or a grant that reaches its end
 * changes no row and moves no epoch, so whatever keeps a scope (the epoch caches, the feed's stretches) must also stop at these instants: the
 * bounds of every wall's state, nodes and insiders (walls are few, and an agent's answer depends on the insiders behind it), and the start, end
 * and early end of the crossings and grants of the identities given.
 *
 * <p>{@link #union} is a SQL fragment that begins with {@code UNION ALL} and yields one column {@code t}; it reads the identities from a CTE
 * the caller names and takes no parameters. The epoch caches ({@code NowAccess}), the feed's stretches ({@code AsOfAccess}) and
 * {@code WallScope.liveUntil} all read this one fragment, so the three cannot disagree about when a wall's answer moves.
 */
public final class WallTimes {

    private WallTimes() {
    }

    /** The fragment over the identities in CTE {@code ids} (a column {@code id}). */
    public static String union(String ids) {
        String who = " IN (SELECT id FROM " + ids + ") ";
        return " UNION ALL SELECT v.t FROM wall_states s, LATERAL (VALUES (s.valid_from), (s.valid_to), (s.tx_from), (s.tx_to)) v(t)"
                + " UNION ALL SELECT v.t FROM wall_nodes wn, LATERAL (VALUES (wn.valid_from), (wn.valid_to), (wn.tx_from), (wn.tx_to)) v(t)"
                + " UNION ALL SELECT v.t FROM wall_insiders wi, LATERAL (VALUES (wi.valid_from), (wi.valid_to), (wi.tx_from), (wi.tx_to)) v(t)"
                + " UNION ALL SELECT v.t FROM wall_crossings wc, LATERAL (VALUES (wc.created_at), (wc.valid_from), (wc.expires_at), (wc.ended_at)) v(t)"
                + " WHERE wc.principal_id" + who
                + " UNION ALL SELECT v.t FROM break_glass_grants bg, LATERAL (VALUES (bg.opened_at), (bg.expires_at), (bg.closed_at)) v(t)"
                + " WHERE bg.principal_id" + who;
    }

    /**
     * The first instant after {@code ?2} at which the walls' answer for principal {@code ?1} may change by time (null: none ahead). Two
     * parameters: the principal and the instant.
     */
    public static final String NEXT = "WITH RECURSIVE ids(id, depth) AS (SELECT ?::text, 0 UNION SELECT gm.group_id, ids.depth + 1 FROM group_members gm "
            + "JOIN ids ON gm.member_id = ids.id WHERE gm.tx_to IS NULL AND ids.depth < " + PgAccessControl.MAX_GROUP_DEPTH + "), i AS (SELECT DISTINCT id FROM ids) "
            + "SELECT min(x.t) FROM (SELECT NULL::timestamptz AS t WHERE FALSE" + union("i") + ") x WHERE x.t > ?";
}
