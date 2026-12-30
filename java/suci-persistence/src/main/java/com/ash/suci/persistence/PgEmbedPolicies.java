// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

/**
 * The SQL of how far an embedding policy lets a node's passages travel (S15 §2), in one place for every reader: the search module's policy
 * ({@code EmbedPolicies}), the model proposal's counts, the re-embed queue and the re-index sweep ({@link PgReindex}). Text only; stateless.
 */
public final class PgEmbedPolicies {

    /** A policy row ({@code p}) is in force now. */
    public static final String CURRENT = "p.tx_to IS NULL AND p.valid_from <= now() AND (p.valid_to IS NULL OR p.valid_to > now())";

    /** A residency's rank in SQL: local 0, bank-cloud 1, external 2. */
    private static final String RANK = "CASE p.max_residency WHEN 'local' THEN 0 WHEN 'bank-cloud' THEN 1 ELSE 2 END";

    private PgEmbedPolicies() {
    }

    /**
     * The rank of how far the passages at the node whose path is {@code path} (a column, or {@code ?::ltree}) may travel: the nearest policy's,
     * capped by every locked policy on the path (the locked one's own residency included), and 0 ({@code local}) with no policy (LEAST skips a
     * null, so the empty case is its own). A scalar sub-select.
     */
    public static String furthest(String path) {
        return "(SELECT CASE WHEN count(*) = 0 THEN 0 ELSE LEAST((array_agg(" + RANK + " ORDER BY nlevel(p.scope_path) DESC))[1], "
                + "COALESCE(min(" + RANK + ") FILTER (WHERE p.locked), 2)) END FROM embed_policies p WHERE p.scope_path @> " + path + " AND " + CURRENT + ")";
    }

    /**
     * Whether an Edition ({@code cc}, its node {@code n}) may be sent to an embedder of residency rank {@code rank}: rule 1 (only a passage whose
     * protection is {@code NONE} leaves this server), then its node's policy. Empty for rank 0: everything may go to a local embedder.
     */
    public static String allowed(int rank) {
        return rank == 0 ? "" : " AND cc.protection = 'NONE' AND " + furthest("n.ltree_path") + " >= " + rank;
    }
}
