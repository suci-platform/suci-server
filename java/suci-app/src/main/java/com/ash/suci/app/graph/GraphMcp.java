// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.app.api.SuciException;
import com.ash.suci.mcp.McpCatalog;
import com.ash.suci.mcp.McpGraph;
import com.ash.suci.mcp.SuciMcp;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * MCP's {@code query_graph} (Sprint 9): the same door as {@code POST /api/v1/graph/query}, every tier the reader may read, at most 500 rows.
 * A refusal is the same sentence the REST API gives; a failure keeps its {@code queryId}, for the agent's human to quote.
 */
@Component
public class GraphMcp implements McpGraph {

    private static final System.Logger LOG = System.getLogger(GraphMcp.class.getName());

    private final GraphQueries queries;

    public GraphMcp(GraphQueries queries, SuciMcp mcp) {
        this.queries = queries;
        mcp.addGraph(this);
    }

    @Override
    public Map<String, Object> query(String principal, String sparql, String validAt, String under, List<String> kg, int limit, int maxChars) {
        try {
            if (sparql.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > GraphQueries.MAX_QUERY_BYTES) {
                throw GraphQueries.bad("A query may be up to " + GraphQueries.MAX_QUERY_BYTES + " bytes long.");
            }
            return queries.query(principal, new GraphQueries.Request(sparql, GraphQueries.instant("validAt", validAt), null,
                    GraphQueries.callNumber("under", under), null, GraphQueries.slugs(kg), limit, GraphQueries.DEFAULT_TIMEOUT_MS, "mcp", maxChars));
        } catch (GraphQueryException e) {
            throw new McpCatalog.Refused(e.queryId() == null ? e.getMessage() : e.getMessage() + " (queryId " + e.queryId() + ")");
        } catch (SuciException e) {
            throw new McpCatalog.Refused(e.getMessage());
        } catch (RuntimeException e) {
            // never the message: it may carry PostgreSQL's words about rows the agent may not see
            String id = UUID.randomUUID().toString();
            LOG.log(System.Logger.Level.ERROR, "Graph query " + id + " failed", e);
            throw new McpCatalog.Refused(GraphQueries.FAILED + " (queryId " + id + ")");
        }
    }
}
