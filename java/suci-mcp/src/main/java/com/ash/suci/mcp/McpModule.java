// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.mcp;

/** The module's identity, read by the server's wiring check. */
public final class McpModule {
    /** The Maven artifact of this module. */
    public static final String ARTIFACT = "suci-mcp";

    /** What the module is responsible for. */
    public static final String RESPONSIBILITY = "The MCP server (official MCP Java SDK): Sūci's tools for agents, under the reader's Library Card.";

    private McpModule() {
    }
}
