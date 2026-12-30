// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.shelves;

/**
 * The names Shelves share with the schema and with each other (S13 §0), in one place so the lanes that fill this module, the API and the
 * jobs spell them the same way. The schema (db/suci-schema.sql, "Shelves") holds the tables and the CHECKs these values must pass.
 */
public final class ShelfVocabulary {

    /** Permissions: make Shelves and Study Tables (reader, writer, curator, agent); share them (curator). */
    public static final String CREATE = "shelf.create", SHARE = "shelf.share";

    /** Maker-checker kinds ({@code admin_changes.kind}): a share that widens, a new home, a Study Table made a homed Shelf. */
    public static final String SHARE_CHANGE = "shelf.share", REHOME_CHANGE = "shelf.rehome", PUBLISH_CHANGE = "shelf.publish";

    /** {@code work_queue} kinds: a rule version's backfill; a Study Table's expiry; a recompile that failed and is tried again. */
    public static final String BACKFILL_WORK = "shelf.backfill", EXPIRE_WORK = "shelf.expire", RECOMPILE_WORK = "shelf.recompile";

    /** The cache epoch that follows shelves, shelf_versions, shelf_members and shelf_shares ({@code Epochs.SHELVES}). */
    public static final String EPOCH = "shelves";

    /** The lease the matcher runs under. */
    public static final String MATCHER_LEASE = "shelf-matcher";

    /** Audit actions start so ({@code shelf.create}, {@code shelf.members.add}, ...), with ALLOWED, DENIED or FAILED. */
    public static final String AUDIT_PREFIX = "shelf.";

    /** A Study Table's lifetime: by default and at most (owner decision 4). */
    public static final int STUDY_TABLE_DAYS = 30, STUDY_TABLE_MAX_DAYS = 90;

    private ShelfVocabulary() {
    }
}
