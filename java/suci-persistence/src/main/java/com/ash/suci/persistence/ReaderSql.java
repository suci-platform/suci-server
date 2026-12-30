// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import java.time.Instant;

/**
 * The one publication rule in SQL (Sprint 10): which Edition a reader sees of a document, at a valid time, as known at a known time. It is
 * the schema's {@code reader_edition} and nothing else; every reader of Editions, chunks, facts, tables and graphs builds its condition here,
 * so there is never a second copy of the rule to drift (a test checks that no other Java source names {@code reader_edition}).
 *
 * <p>Instants are written into the text as ISO-8601 literals; an SQL expression ({@code now()}, {@code ?::timestamptz}) may be given instead
 * where the time is a parameter. Aliases and expressions come from the caller's own code, never from a request.
 *
 * <p>Reader doors as of a time (S14, the Time Machine) use the {@code AsOf} forms, which also require the Edition to be readable now. The
 * plain forms stay the schema's rule alone, for the feed's event history and the Access Explorer, which explain what was so then.
 */
public final class ReaderSql {

    /** The database's transaction time: the rule as readers see it now. */
    public static final String NOW = "now()";

    private ReaderSql() {
    }

    /**
     * True when the card of row {@code alias} (a column {@code card_id}) is the Edition a reader sees of its document at {@code validAt}, as
     * known at {@code knownAt}. A row with no card is never published.
     */
    public static String published(String alias, Instant validAt, Instant knownAt) {
        return published(alias, ts(validAt), ts(knownAt));
    }

    /** As {@link #published(String, Instant, Instant)}, with the times as SQL expressions. */
    public static String published(String alias, String validAtSql, String knownAtSql) {
        String card = alias + ".card_id";
        return "(" + card + " = (SELECT " + editionOf("rs_cc.volume_node_id", validAtSql, knownAtSql) + " FROM catalog_cards rs_cc WHERE rs_cc.card_id = "
                + card + "))";
    }

    /** {@link #published(String, String, String)} now. */
    public static String publishedNow(String alias) {
        return published(alias, NOW, NOW);
    }

    /** The card id a reader sees of document {@code volumeSql} (an SQL expression: a column or a parameter), or NULL when there is none. */
    public static String editionOf(String volumeSql, String validAtSql, String knownAtSql) {
        return "reader_edition(" + volumeSql + ", " + validAtSql + ", " + knownAtSql + ")";
    }

    /** {@link #editionOf} now. */
    public static String editionNow(String volumeSql) {
        return editionOf(volumeSql, NOW, NOW);
    }

    // ------------------------------------------------------------------------------------------------------------- as of (S14 §5)

    /**
     * True when card {@code cardSql} (an SQL expression) may still be read now: published or released, and neither quarantined (unreleased)
     * nor shredded by the database's clock. The Time Machine's second condition (owner decision 4): an Edition withdrawn since is hidden at
     * every instant.
     */
    public static String readableNow(String cardSql) {
        return "edition_readable(" + cardSql + ", " + NOW + ")";
    }

    /**
     * The card id a reader sees of document {@code volumeSql} as of (validAt, knownAt) by the Time Machine's rule (S14 §5): the Edition
     * {@link #editionOf} gives then, kept only while it is still readable now ({@link #readableNow}); otherwise NULL. A later quarantine or
     * shred hides that Edition at every instant and never brings back the one before it. One {@code reader_edition} probe and one
     * "readable now" probe per document: the fence ({@code OFFSET 0}) keeps the planner from repeating the first inside the second.
     */
    public static String editionAsOf(String volumeSql, String validAtSql, String knownAtSql) {
        return "(SELECT rs_e.e FROM (SELECT " + editionOf(volumeSql, validAtSql, knownAtSql) + " AS e OFFSET 0) rs_e WHERE " + readableNow("rs_e.e") + ")";
    }

    /** {@link #editionAsOf(String, String, String)} with instants. */
    public static String editionAsOf(String volumeSql, Instant validAt, Instant knownAt) {
        return editionAsOf(volumeSql, ts(validAt), ts(knownAt));
    }

    /**
     * {@link #published(String, Instant, Instant)} by the Time Machine's rule: the card of row {@code alias} is the Edition a reader saw then
     * and is still readable now. At now it says the same as {@link #publishedNow}.
     */
    public static String publishedAsOf(String alias, Instant validAt, Instant knownAt) {
        return publishedAsOf(alias, ts(validAt), ts(knownAt));
    }

    /** As {@link #publishedAsOf(String, Instant, Instant)}, with the times as SQL expressions. */
    public static String publishedAsOf(String alias, String validAtSql, String knownAtSql) {
        return "(" + published(alias, validAtSql, knownAtSql) + " AND " + readableNow(alias + ".card_id") + ")";
    }

    /** An instant as an SQL literal. */
    public static String ts(Instant t) {
        return "'" + t.toString() + "'::timestamptz";
    }
}
