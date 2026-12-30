// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.holds;

import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * The record curators hear (S17 §0, §3): HELD on edition_events (and so on publication_log and the feed) when the first open matter covers an
 * Edition, UNHELD when the last one lets go. Worked out from the matters themselves after a matter opens, gains a scope or is released; never
 * what a destruction reads (card_held is). A shredded Edition gets neither.
 */
final class HoldEvents {

    private HoldEvents() {
    }

    /** The Editions any current scope of the matter covers, by the rule of card_holds (whether the matter is open or not). */
    static final String COVERED = "SELECT c.card_id FROM catalog_cards c JOIN library_nodes v ON v.node_id = c.volume_node_id "
            + "WHERE EXISTS (SELECT 1 FROM matter_scopes s WHERE s.matter_id = ? AND s.tx_to IS NULL AND ("
            + "(s.kind = 'CARD' AND s.card_id = c.card_id) "
            + "OR (s.kind IN ('NODE','VOLUME') AND EXISTS (SELECT 1 FROM library_nodes h WHERE h.node_id = s.node_id AND h.ltree_path @> v.ltree_path)) "
            + "OR (s.kind = 'CUSTODIAN' AND (EXISTS (SELECT 1 FROM acquisitions a WHERE a.card_id = c.card_id AND a.acquired_by = s.principal_id) "
            + "OR EXISTS (SELECT 1 FROM volume_owners o WHERE o.node_id = c.volume_node_id AND o.principal_id = s.principal_id "
            + "AND (o.tx_to IS NULL OR o.tx_to > s.tx_from))))))";

    /** Writes HELD or UNHELD for each Edition the matter covers whose last such event no longer says what card_holds says now; how many. */
    static int sync(Connection c, UUID matter, String actor) throws SQLException {
        return RecordsStore.exec(c, "WITH cand AS (" + COVERED + "), st AS (SELECT cand.card_id, EXISTS (SELECT 1 FROM card_holds(cand.card_id)) AS held, "
                + "(SELECT e.kind FROM edition_events e WHERE e.card_id = cand.card_id AND e.kind IN ('HELD','UNHELD') ORDER BY e.at DESC LIMIT 1) AS last "
                + "FROM cand WHERE NOT EXISTS (SELECT 1 FROM edition_events x WHERE x.card_id = cand.card_id AND x.kind = 'SHREDDED')) "
                + "INSERT INTO edition_events (card_id, kind, actor) SELECT card_id, CASE WHEN held THEN 'HELD' ELSE 'UNHELD' END, ? FROM st "
                + "WHERE held <> (last IS NOT DISTINCT FROM 'HELD')", matter, actor);
    }
}
