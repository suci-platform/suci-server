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

    /** An instant as an SQL literal. */
    public static String ts(Instant t) {
        return "'" + t.toString() + "'::timestamptz";
    }
}
