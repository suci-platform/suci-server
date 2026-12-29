// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.mcp;

import java.util.List;
import java.util.Map;

/**
 * What the Shelf tools ask of the Library (Sprint 13), through the same doors as the REST API: an agent sees what its Library Card (met with
 * its sponsor's) may see, and fills only its own Study Tables. There is no tool to write a rule, share or publish. A refusal is an
 * {@link McpCatalog.Refused} with one plain sentence.
 */
public interface McpShelves {

    /** {@code {shelves, cursor}}: the Shelves and Study Tables the principal sees. */
    Map<String, Object> list(String principal, String kind, String under, String cursor, int limit);

    /** {@code {shelf, members, cursor}}: one Shelf and a page of the members the principal sees. */
    Map<String, Object> get(String principal, String shelf, String cursor, int limit, String validAt);

    /**
     * Adds Volumes, Stacks or Wings to the principal's own Study Table; with no {@code shelf}, makes one called {@code name} first.
     * Answers {@code {shelfId, name}}.
     */
    Map<String, Object> studyTableAdd(String principal, String shelf, String name, List<String> members);
}
