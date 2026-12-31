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

    /** The Editions any current scope of the matter covers, open or not: the schema's matter_cards, the rule of card_holds (L7r). */
    static final String COVERED = "SELECT m AS card_id FROM matter_cards(?) m";

    /** Writes HELD or UNHELD for each Edition the matter covers whose last such event no longer says what card_holds says now; how many. */
    static int sync(Connection c, UUID matter, String actor) throws SQLException {
        return RecordsStore.exec(c, "WITH cand AS (" + COVERED + "), st AS (SELECT cand.card_id, EXISTS (SELECT 1 FROM card_holds(cand.card_id)) AS held, "
                + "(SELECT e.kind FROM edition_events e WHERE e.card_id = cand.card_id AND e.kind IN ('HELD','UNHELD') ORDER BY e.at DESC LIMIT 1) AS last "
                + "FROM cand WHERE NOT EXISTS (SELECT 1 FROM edition_events x WHERE x.card_id = cand.card_id AND x.kind = 'SHREDDED')) "
                + "INSERT INTO edition_events (card_id, kind, actor) SELECT card_id, CASE WHEN held THEN 'HELD' ELSE 'UNHELD' END, ? FROM st "
                + "WHERE held <> (last IS NOT DISTINCT FROM 'HELD')", matter, actor);
    }
}
