// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
/**
 * Sūci Shelves (Sprint 13): Shelves and Study Tables. A Shelf selects Volumes by hand (STATIC), by a closed JSON rule (DYNAMIC, {@link
 * com.ash.suci.shelves.ShelfRule} compiled by {@link com.ash.suci.shelves.RuleSql}) or both (HYBRID); a Study Table is a person's own static
 * Shelf that expires. A Shelf is a selector, never a grant: {@link com.ash.suci.shelves.MembershipSql} cuts every member answer to the reader's
 * own scope, and {@link com.ash.suci.shelves.PgShelves} answers one 404 for whatever the caller may not see. Reading Rooms and the Exam Room
 * come later.
 */
package com.ash.suci.shelves;
