// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
/**
 * Sūci Shelves (Sprint 13): Shelves and Study Tables. A Shelf selects Volumes by hand (STATIC), by a closed JSON rule (DYNAMIC, {@link
 * com.ash.suci.shelves.ShelfRule} compiled by {@link com.ash.suci.shelves.RuleSql}) or both (HYBRID); a Study Table is a person's own static
 * Shelf that expires. A Shelf is a selector, never a grant: {@link com.ash.suci.shelves.MembershipSql} cuts every member answer to the reader's
 * own scope, and {@link com.ash.suci.shelves.PgShelves} answers one 404 for whatever the caller may not see. A rule change is built by the
 * fenced, resumable {@link com.ash.suci.shelves.ShelfBackfill} and switched on in one step; {@link com.ash.suci.shelves.ShelfMatcher} matches
 * new Editions after publication (ingest never waits on it) and proposes a new version when an ontology Edition changes a type atom's
 * subclasses; {@link com.ash.suci.shelves.ShelfExpiry} closes Study Tables that fall due. Reading Rooms and the Exam Room come later.
 */
package com.ash.suci.shelves;
