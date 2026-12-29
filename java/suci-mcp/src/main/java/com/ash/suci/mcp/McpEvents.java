// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.mcp;

import java.util.Map;

/**
 * What the {@code events} resource asks of the change feed (Sprint 12): a page of the feed read as one principal, through the same door as
 * {@code GET /api/v1/feed}, so an agent hears exactly what its Library Card (met with its sponsor's) may read. A refusal is an
 * {@link McpCatalog.Refused} with one plain sentence.
 */
public interface McpEvents {

    /** The page after {@code cursor} (null: a new feed from now) as {@code {events, cursor}}. */
    Map<String, Object> page(String principal, String cursor);
}
