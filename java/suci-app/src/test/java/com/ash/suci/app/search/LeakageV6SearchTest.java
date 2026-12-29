// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.leakage.LeakageV6Recorder;
import com.ash.suci.app.leakage.V6;
import com.ash.suci.eval.leakage.LeakageV6;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Leakage v6 at search (S12 §4a, ruling at the S12 lanes): inline {@code lex_terms} and the keyword GIN on {@code (lang_group, lex_terms,
 * scope_keys)}, by the stop and scope routes (GIN-first is off by default and out of v6). {@link SearchRoutesLeakageTest} whole, folded in: two
 * copied worlds differing only in hidden plants give the same passages on every route a carved reader can reach, its scope route reading
 * {@code lex_terms}, within the paired-shift gate; a carved reader never reaches the stop route; the control plants a leak and it is seen. Beside
 * it: passages whose window has closed, which no reader may read now, are planted where the stop route (a reader of every Library) and the scope
 * route (a carved reader) look, and no route answers them.
 */
@ExtendWith(LeakageV6Recorder.class)
@V6(family = "search")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LeakageV6SearchTest extends SearchRoutesLeakageTest {

    static final int CLOSED = 500;

    @Override
    @Test
    @V6(control = true)
    void theProbeSeesAPlantedLeak() throws Exception {
        super.theProbeSeesAPlantedLeak();
    }

    /** Copies of a Volume's first passage, {@link #CLOSED} of them, into the search copy with their window closed an hour ago. */
    static void closedCopies(Connection c, String volume, int from) throws Exception {
        long chunk = SearchDb.longs(c, "SELECT i.chunk_id FROM suci.chunk_index i JOIN suci.library_nodes n ON n.node_id = i.volume_node_id "
                + "WHERE n.call_number = '" + volume + "' ORDER BY i.chunk_id LIMIT 1").getFirst();
        SearchDb.run(c, "INSERT INTO suci.catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, chunker_version, content, "
                + "content_enc, lex, lex_length) SELECT card_id, card_no, " + from + " + g, kind, lang, heading, span_ref, words, chunk_sha256, chunker_version, "
                + "content, content_enc, lex, lex_length FROM suci.catalog_chunks, generate_series(1, " + CLOSED + ") g WHERE chunk_id = " + chunk);
        SearchDb.run(c, "INSERT INTO suci.chunk_index (chunk_id, library_id, volume_node_id, card_no, lang, lex, lex_length, window_to, model_id, embedding) "
                + "SELECT k.chunk_id, i.library_id, i.volume_node_id, i.card_no, i.lang, i.lex, i.lex_length, now() - interval '1 hour', i.model_id, i.embedding "
                + "FROM suci.catalog_chunks k JOIN suci.chunk_index i ON i.chunk_id = " + chunk + " WHERE k.ordinal > " + from + " AND k.ordinal <= " + (from + CLOSED)
                + " AND k.card_no = i.card_no");
    }

    static Map<String, List<Long>> routes() throws Exception {
        Map<String, List<Long>> out = new LinkedHashMap<>();
        out.put("words stop, every Library", run(0, c -> words(c, EVERYTHING, WordsLane.Route.STOP)));
        out.put("words as planned, every Library", run(0, c -> words(c, EVERYTHING, null)));
        out.put("words scope, denied", run(0, c -> words(c, VERA, WordsLane.Route.SCOPE)));
        out.put("words scope, one Library", run(0, c -> words(c, HAL, WordsLane.Route.SCOPE)));
        out.put("meaning exact, denied", run(0, c -> MeaningLane.search(c, VERA, query, MODEL).ids()));
        return out;
    }

    @Test
    @Order(Integer.MAX_VALUE)                                     // last: it plants in the first world, then takes the plants out
    void passagesPastTheirWindowAreAnsweredByNoRoute() throws Exception {
        Map<String, List<Long>> before = routes();
        try (Connection c = worlds[0].ds.getConnection()) {
            c.setAutoCommit(true);
            closedCopies(c, "cn=V1," + PUB, 300_000);
            closedCopies(c, "cn=V1,ou=S,ou=W," + hal, 400_000);
            SearchDb.run(c, "ANALYZE suci.chunk_index");
        }
        try {
            Map<String, List<Long>> after = routes();
            List<String> findings = new ArrayList<>();
            List<Long> planted;
            try (Connection c = worlds[0].ds.getConnection()) {
                planted = SearchDb.longs(c, "SELECT chunk_id FROM suci.catalog_chunks WHERE ordinal > 300000");
                // the probe is one that would see them: the index holds them, under the asked word, where both routes look
                long indexed = SearchDb.longs(c, "SELECT count(*) FROM suci.chunk_index WHERE lex_terms @@ 'word'::tsquery AND window_to <= now() "
                        + "AND chunk_id IN (SELECT chunk_id FROM suci.catalog_chunks WHERE ordinal > 300000)").getFirst();
                assertEquals(2L * CLOSED, indexed, "the closed passages are in the keyword index under the asked word");
            }
            for (String route : before.keySet()) {
                if (!before.get(route).equals(after.get(route))) {
                    findings.add(route + ": " + after.get(route) + " where it answered " + before.get(route));
                }
                if (after.get(route).stream().anyMatch(planted::contains)) {
                    findings.add(route + " answers a passage past its window");
                }
                assertTrue(!after.get(route).isEmpty(), route + " answers something, so it is a probe that sees");
            }
            LeakageV6Recorder.residual("search", "stop route, passages past their window", "No route answers a passage past its window; the stop route "
                    + "reads such an index entry and drops it on the window's recheck until the sweep (suci.search.sweep-seconds, 5 s by default) refreshes the "
                    + "search copy, so for at most that long its time may follow them. It is read by a reader of every Library only.",
                    LeakageV6.figures("plantedPerRoute", CLOSED, "routes", before.size()));
            assertEquals(List.of(), findings);
        } finally {
            try (Connection c = worlds[0].ds.getConnection()) {
                c.setAutoCommit(true);
                SearchDb.run(c, "DELETE FROM suci.chunk_index WHERE chunk_id IN (SELECT chunk_id FROM suci.catalog_chunks WHERE ordinal > 300000)");
                SearchDb.run(c, "DELETE FROM suci.catalog_chunks WHERE ordinal > 300000");
            }
        }
    }
}
