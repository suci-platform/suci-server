// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.mcp;

import java.util.List;
import java.util.Map;

/**
 * What the {@code query_graph} tool asks of the graph (Sprint 9): a SPARQL query run as one principal, through the same door as the REST API,
 * so an agent sees exactly what its Library Card (intersected with its sponsor's) may see. A refusal is an {@link McpCatalog.Refused} with
 * one plain sentence.
 */
public interface McpGraph {

    /**
     * The answer as W3C SPARQL JSON results, with {@code truncated}, {@code truncatedBy}, {@code validAt}, {@code knownAt} and {@code queryId},
     * cut to at most {@code maxChars} characters of JSON (rows dropped from the end, and then marked truncated by rows). {@code kg} names
     * Domain KGs by slug, or the built-in slices ({@code facts}, {@code mentions}); empty reads what the default selection does.
     */
    Map<String, Object> query(String principal, String sparql, String validAt, String under, List<String> kg, int limit, int maxChars);
}
