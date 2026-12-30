// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

import com.ash.suci.persistence.ReaderSql;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The one membership rule in SQL (S13 §1): which Volumes of a Shelf a reader sees at (validAt, knownAt), and which Edition of each. Member
 * reads, Tier C's shelf selector and {@code shelf=} on search all use this text, so membership has one meaning. A reader sees Volume V when:
 * <ol>
 * <li>the Edition the reader sees of V at (validAt, knownAt) ({@code ReaderSql.editionAsOf}: the rule then, still readable now, S14 §5), e, is
 * not null;</li>
 * <li>V is in the reader's scope ({@link NodeScope}, already met with every person behind an agent);</li>
 * <li>no EXCLUDE covers V;</li>
 * <li>and (a) an INCLUDE without a pin covers V, and V has no pin; or (b) V's pin is {@code e}, or the reader may read history (curate) and
 * the pinned Edition is readable as known then (owner decision 2: a pin never widens); or (c) {@code (S, the version ACTIVE at knownAt, e)} is
 * in {@code shelf_matches} and V is still under the rule's top-level roots, at their current paths (so a move needs no backfill).</li>
 * </ol>
 * Dynamic membership is decided only by the Edition the reader sees: a held @3 that matches changes nothing for a reader on @2.
 *
 * <p>The read starts from the reader's side: the candidates come from {@code shelf_volume_index} and the INCLUDE subtrees cut to the reader's
 * own index ranges, so a hidden Volume costs nothing; each visible candidate costs one {@code reader_edition} probe. Every literal is built
 * here (ids, paths from Call Numbers, instants); nothing comes from a request.
 */
public final class MembershipSql {

    private MembershipSql() {
    }

    /**
     * The Shelf as it stands at knownAt.
     *
     * @param version the version ACTIVE at knownAt; null while the first rule is still PENDING (no rule matches yet)
     * @param mode    STATIC, DYNAMIC or HYBRID, of the version open at knownAt
     */
    public record Target(UUID shelfId, Integer version, String mode) {
        boolean includes() {
            return !"DYNAMIC".equals(mode);
        }

        boolean matches() {
            return version != null && !"STATIC".equals(mode);
        }
    }

    /**
     * The members a reader sees, in path order, after {@code afterPath} (an ltree path; null from the start), at most {@code limit} rows:
     * {@code node_id, path, call_number, display_name, card_id, version_num, via}. Null when the Shelf can have no member for anybody.
     */
    public static String members(Target t, NodeScope read, NodeScope curate, Instant validAt, Instant knownAt, String afterPath, int limit) {
        String core = core(t, read, curate, validAt, knownAt, afterPath);
        if (core == null) {
            return null;
        }
        return core + " SELECT ch.node_id, ch.ltree_path::text, ch.call_number, ch.display_name, cc.card_id, cc.version_num, ch.via FROM chosen ch "
                + "JOIN catalog_cards cc ON cc.card_id = CASE WHEN ch.via = 'PIN' THEN ch.pin ELSE ch.e END WHERE ch.via IS NOT NULL "
                + "ORDER BY ch.ltree_path LIMIT " + Math.max(1, limit);
    }

    /**
     * The member Editions a reader sees, as {@code SELECT card_id, volume_node_id}: Tier C's selector and {@code shelf=} on search embed it.
     * Null when the Shelf can have no member for anybody.
     */
    public static String cards(Target t, NodeScope read, NodeScope curate, Instant validAt, Instant knownAt) {
        String core = core(t, read, curate, validAt, knownAt, null);
        if (core == null) {
            return null;
        }
        return core + " SELECT CASE WHEN ch.via = 'PIN' THEN ch.pin ELSE ch.e END AS card_id, ch.node_id AS volume_node_id FROM chosen ch WHERE ch.via IS NOT NULL";
    }

    /**
     * The member documents a search reads (S13 Tier C, {@code shelf=} on search), as {@code SELECT call_number, ltree_path}: those whose member
     * Edition is the one the reader sees now. A pin to an earlier Edition (a curator's view) is left out: search reads the Edition each reader
     * sees. Null when the Shelf can have no member for anybody.
     */
    public static String documents(Target t, NodeScope read, NodeScope curate, Instant validAt, Instant knownAt) {
        String core = core(t, read, curate, validAt, knownAt, null);
        if (core == null) {
            return null;
        }
        return core + " SELECT ch.call_number, ch.ltree_path FROM chosen ch WHERE ch.via IS NOT NULL AND (ch.via <> 'PIN' OR ch.pin = ch.e)";
    }

    private static String core(Target t, NodeScope read, NodeScope curate, Instant validAt, Instant knownAt, String afterPath) {
        if (read.empty() || (!t.includes() && !t.matches())) {
            return null;
        }
        String s = "'" + t.shelfId() + "'::uuid";
        String va = ReaderSql.ts(validAt), ka = ReaderSql.ts(knownAt);
        String after = afterPath == null ? "" : " AND vol.ltree_path > " + NodeScope.lit(afterPath);
        List<String> branches = new ArrayList<>();
        if (t.matches()) {
            // one keyed read of shelf_volume_index for each of the reader's index ranges, each behind OFFSET 0: as one OR, PostgreSQL may read
            // by (shelf_id, version) alone and filter path_ord after, every row of the Shelf version, hidden Volumes included (leakage v7 plan
            // probe, rule B). The Volume is then a LATERAL step by node_id. A reader of everything has no ranges and reads the version whole.
            String key = "svi.shelf_id = " + s + " AND svi.version = " + t.version();
            List<String> ranges = read.ranges("svi.path_ord");
            List<String> reads = new ArrayList<>();
            for (String r : ranges.isEmpty() ? List.of("TRUE") : ranges) {
                reads.add("(SELECT svi.volume_node_id FROM shelf_volume_index svi WHERE " + key + " AND " + r + " OFFSET 0)");
            }
            branches.add("SELECT vol.node_id, vol.ltree_path, vol.call_number, vol.display_name FROM (" + String.join(" UNION ALL ", reads) + ") svi "
                    + "CROSS JOIN LATERAL (SELECT vol.node_id, vol.ltree_path, vol.call_number, vol.display_name FROM library_nodes vol "
                    + "WHERE vol.node_id = svi.volume_node_id AND " + read.sql("vol.ltree_path") + after + " OFFSET 0) vol");
        }
        if (t.includes()) {
            // the Shelf's INCLUDE rows, open ones through shelf_members_shelf and those closed after knownAt through shelf_members_shelf_closed_at
            // (shelf_id, tx_to): both keyed by Shelf, and a row closed before knownAt is passed over in the index, never read. Each behind OFFSET 0
            // so the statistics of other Shelves' rows cannot turn the read into a scan of every member row. The member rows drive: the node and
            // the Volumes under it are LATERAL steps behind OFFSET 0, so the planner cannot put the member rows on the inner side of a loop and
            // read them again for every Volume the reader reaches (leakage v7, search with shelf=: 500 closed hidden rows read 164 times, 8 ms)
            String inForce = "sm.shelf_id = " + s + " AND sm.effect = 'INCLUDE' AND sm.valid_from <= " + va + " AND (sm.valid_to IS NULL OR sm.valid_to > "
                    + va + ") AND sm.tx_from <= " + ka;
            branches.add("SELECT vol.node_id, vol.ltree_path, vol.call_number, vol.display_name FROM ((SELECT sm.node_id FROM shelf_members sm WHERE "
                    + inForce + " AND sm.tx_to IS NULL OFFSET 0) UNION ALL (SELECT sm.node_id FROM shelf_members sm WHERE " + inForce
                    + " AND sm.tx_to IS NOT NULL AND sm.tx_to > " + ka + " OFFSET 0)) m "
                    + "CROSS JOIN LATERAL (SELECT mn.ltree_path FROM library_nodes mn WHERE mn.node_id = m.node_id AND " + read.reaches("mn.ltree_path")
                    + " OFFSET 0) mn CROSS JOIN LATERAL (SELECT vol.node_id, vol.ltree_path, vol.call_number, vol.display_name FROM library_nodes vol "
                    + "WHERE vol.ltree_path <@ mn.ltree_path AND vol.node_type = 'VOLUME' AND " + read.sql("vol.ltree_path") + after + " OFFSET 0) vol");
        }
        String pin = t.includes()
                ? "(SELECT m.pinned_card FROM shelf_members m WHERE m.shelf_id = " + s + " AND m.effect = 'INCLUDE' AND m.node_id = cand.node_id "
                        + "AND m.pinned_card IS NOT NULL AND " + at("m", va, ka) + " ORDER BY m.tx_from DESC LIMIT 1)"
                : "NULL::uuid";
        List<String> cases = new ArrayList<>();
        if (t.includes()) {
            cases.add("WHEN sn.pin IS NOT NULL AND (sn.pin = sn.e OR (" + curate.sql("sn.ltree_path") + " AND edition_readable(sn.pin, " + ka
                    + ") AND EXISTS (SELECT 1 FROM catalog_cards pc WHERE pc.card_id = sn.pin AND pc.committed_at <= " + ka + "))) THEN 'PIN'");
            cases.add("WHEN sn.pin IS NULL AND EXISTS (SELECT 1 " + onPath("sn.ltree_path", "m", s, "sm.effect = 'INCLUDE' AND sm.pinned_card IS NULL", va, ka)
                    + ") THEN 'STATIC'");
        }
        if (t.matches()) {
            // OFFSET 0 keeps each EXISTS a key probe per candidate: without it PostgreSQL may turn the first into a hashed subplan over every
            // match of the Shelf version, hidden ones included, whenever the statistics say the matches are few (leakage v7, members: 50,000
            // hidden matches against none timed 1 to 1.8 ms apart as the plan changed)
            cases.add("WHEN EXISTS (SELECT 1 FROM shelf_matches sm WHERE sm.shelf_id = " + s + " AND sm.version = " + t.version() + " AND sm.card_id = sn.e "
                    + "OFFSET 0) AND EXISTS (SELECT 1 FROM shelf_rule_roots rr WHERE rr.shelf_id = " + s + " AND rr.version = " + t.version()
                    + " AND sn.ltree_path <@ rr.root_path OFFSET 0) THEN 'RULE'");
        }
        // all four MATERIALIZED: the candidates are found once, whatever the planner would push into them, and each costs exactly one
        // reader_edition probe (inlined, the probe was repeated for every member row, hidden ones included, and its time followed them); and
        // each candidate's via is worked out once (inlined, its EXISTS probes ran again in every clause that reads via)
        return "WITH cand AS MATERIALIZED (" + String.join(" UNION ", branches) + "), "
                + "seen AS MATERIALIZED (SELECT cand.*, " + ReaderSql.editionAsOf("cand.node_id", va, ka) + " AS e, " + pin + " AS pin FROM cand), "
                + "ways AS MATERIALIZED (SELECT sn.*, CASE " + String.join(" ", cases) + " END AS via FROM seen sn WHERE sn.e IS NOT NULL), "
                // EXCLUDE is looked for only on a candidate that is a member by some way: a candidate with none (a Volume whose only match is a
                // held Edition) costs no walk up its path (leakage v7 plan probe, rule D)
                + "chosen AS MATERIALIZED (SELECT vi.* FROM ways vi WHERE vi.via IS NOT NULL "
                + "AND NOT EXISTS (SELECT 1 " + onPath("vi.ltree_path", "x", s, "sm.effect = 'EXCLUDE'", va, ka) + "))";
    }

    /**
     * The Shelf's member rows (alias {@code m}) in force at (validAt, knownAt) that match {@code where} (on alias {@code sm}), at a node on the
     * path down to {@code path}, itself included: the node's ancestors found by their own paths (one ordered probe of the unique btree a level,
     * never the GiST), then this Shelf's rows at each by (shelf, node). A candidate's cost so follows the candidate's own depth, never how many members the Shelf holds
     * elsewhere (hidden ones included), how many other Shelves hold the same node, nor statistics that would choose another plan.
     *
     * <p>Each step is a LATERAL subquery behind OFFSET 0, so the planner can neither reorder them nor lift the filters out: as plain joins, a
     * Shelf with two more member rows (hidden ones) made PostgreSQL scan every library node and hash them against the member rows (leakage v7,
     * {@code facts?shelf=} timed 0.4 to 1.4 ms slower). The rows still open are found through {@code shelf_members_shelf (shelf_id, node_id)},
     * and rows closed after knownAt (an as-of read) through {@code shelf_members_shelf_closed (shelf_id, node_id, tx_to)}: both by this Shelf, so
     * such a read never passes the closed rows other Shelves hold at the node, and the node's rows of this Shelf closed before knownAt are passed
     * over in the index.
     */
    private static String onPath(String path, String m, String shelf, String where, String va, String ka) {
        String row = "sm.shelf_id = " + shelf + " AND sm.node_id = " + m + "_n.node_id AND " + where + " AND sm.valid_from <= " + va
                + " AND (sm.valid_to IS NULL OR sm.valid_to > " + va + ") AND sm.tx_from <= " + ka;
        // the ancestor by an ordered probe: the first path at or after the ancestor's, which only the unique btree (library_nodes_ltree_path_key)
        // gives in order and reads as one entry; the equality stays outside the LIMIT, or the planner sees the order as given and may take the
        // GiST again (onPath ruling, s13-batch)
        String ancestor = "subpath(" + path + ", 0, " + m + "_k)";
        return "FROM generate_series(1, nlevel(" + path + ")) " + m + "_k CROSS JOIN LATERAL (SELECT a.node_id FROM (SELECT ln.node_id, ln.ltree_path "
                + "FROM library_nodes ln WHERE ln.ltree_path >= " + ancestor + " ORDER BY ln.ltree_path LIMIT 1) a WHERE a.ltree_path = " + ancestor
                + " OFFSET 0) " + m + "_n CROSS JOIN LATERAL ((SELECT sm.member_id FROM shelf_members sm WHERE " + row
                + " AND sm.tx_to IS NULL OFFSET 0) UNION ALL (SELECT sm.member_id FROM shelf_members sm WHERE " + row + " AND sm.tx_to IS NOT NULL AND sm.tx_to > "
                + ka + " OFFSET 0)) " + m;
    }

    /** A member row in force at (validAt, knownAt). */
    static String at(String alias, String va, String ka) {
        return "(" + alias + ".valid_from <= " + va + " AND (" + alias + ".valid_to IS NULL OR " + alias + ".valid_to > " + va + ") AND " + alias
                + ".tx_from <= " + ka + " AND (" + alias + ".tx_to IS NULL OR " + alias + ".tx_to > " + ka + "))";
    }
}
