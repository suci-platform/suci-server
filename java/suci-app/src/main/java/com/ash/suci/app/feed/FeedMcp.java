// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import com.ash.suci.app.api.SuciException;
import com.ash.suci.mcp.McpCatalog;
import com.ash.suci.mcp.McpEvents;
import com.ash.suci.mcp.SuciMcp;
import java.util.Map;
import org.springframework.stereotype.Component;

/** MCP's {@code events} resource (S12 §1): the same door as {@code GET /api/v1/feed}, with its refusals in the same sentences. */
@Component
public class FeedMcp implements McpEvents {

    private final FeedService feed;

    public FeedMcp(FeedService feed, SuciMcp mcp) {
        this.feed = feed;
        mcp.addEvents(this);
    }

    @Override
    public Map<String, Object> page(String principal, String cursor) {
        try {
            return feed.pull(principal, cursor, null, null, null, null, "MCP");
        } catch (SuciException e) {
            throw new McpCatalog.Refused(e.getMessage());
        }
    }
}
