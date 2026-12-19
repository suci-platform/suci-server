// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Sūci's MCP server (F-MCP-01, skeleton): Streamable HTTP without sessions, so any node of the cluster answers any request. Every call
 * runs as the principal of the request's Library Card (a bearer token checked before the request reaches here), and is audited by the
 * catalogue behind it. Tools: {@code search_catalog} and {@code get_edition}; both only read.
 */
public final class SuciMcp {

    public static final String PRINCIPAL = "suci.principal";
    static final int MAX_LIMIT = 50;
    static final int DEFAULT_CHARS = 20_000;
    static final int MAX_CHARS = 200_000;

    private final HttpServletStatelessServerTransport transport;
    private final McpStatelessSyncServer server;

    /**
     * {@code endpoint}: the path the servlet answers; {@code principalOf}: the request's principal (null when none: refused).
     */
    public SuciMcp(McpCatalog catalog, ObjectMapper json, String endpoint, String version, Function<HttpServletRequest, String> principalOf) {
        JacksonMcpJsonMapper mapper = new JacksonMcpJsonMapper(json);
        this.transport = HttpServletStatelessServerTransport.builder().jsonMapper(mapper).messageEndpoint(endpoint)
                .contextExtractor(req -> {
                    String who = principalOf.apply(req);
                    return who == null ? McpTransportContext.EMPTY : McpTransportContext.create(Map.of(PRINCIPAL, who));
                }).build();
        this.server = McpServer.sync(transport).serverInfo("suci", version)
                .instructions("Sūci is a bank's governed knowledge library. Every answer is what your Library Card may see, as of now. "
                        + "Search with search_catalog, then read an Edition with get_edition; cite Editions by their name (<Volume>@<n>).")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .tools(search(catalog), get(catalog)).build();
    }

    /** The servlet to register at the endpoint. */
    public HttpServlet servlet() {
        return transport;
    }

    public void close() {
        server.close();
    }

    static String principal(McpTransportContext ctx) {
        Object who = ctx.get(PRINCIPAL);
        if (who == null) {
            throw new McpCatalog.Refused("this needs a Library Card");
        }
        return who.toString();
    }

    private static McpSchema.ToolAnnotations readOnly(String title) {
        return new McpSchema.ToolAnnotations(title, true, false, true, false, null);
    }

    static McpStatelessServerFeatures.SyncToolSpecification search(McpCatalog catalog) {
        Map<String, Object> schema = Map.of("type", "object", "required", List.of("query"), "properties", Map.of(
                "query", Map.of("type", "string", "description", "Words to find, all of them: a title, a term, an identifier (LEI, ISIN, IBAN, control id), an amount"),
                "under", Map.of("type", "string", "description", "Only under this node, by its Call Number (e.g. ou=Risk,o=Bank)"),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", MAX_LIMIT, "default", 10)));
        McpSchema.Tool tool = McpSchema.Tool.builder().name("search_catalog").title("Search the catalogue")
                .description("Finds the Editions your Library Card may read that mention every word of the query, in their Volume's name or in "
                        + "what was extracted from them (front matter, identifiers, banking terms, amounts, tables). Returns each Edition's name, "
                        + "title, and where it matched.")
                .inputSchema(schema).annotations(readOnly("Search the catalogue")).build();
        return McpStatelessServerFeatures.SyncToolSpecification.builder().tool(tool).callHandler((ctx, req) -> {
            try {
                Map<String, Object> a = req.arguments() == null ? Map.of() : req.arguments();
                String query = string(a, "query");
                if (query == null || query.isBlank()) {
                    throw new McpCatalog.Refused("give a query");
                }
                int limit = Math.max(1, Math.min(MAX_LIMIT, integer(a, "limit", 10)));
                List<McpCatalog.Hit> hits = catalog.search(principal(ctx), query, string(a, "under"), limit);
                StringBuilder text = new StringBuilder(hits.isEmpty() ? "No Edition you may read matches \"" + query + "\"."
                        : hits.size() + " Edition" + (hits.size() == 1 ? "" : "s") + " match \"" + query + "\":\n");
                List<Map<String, Object>> items = new ArrayList<>();
                int n = 0;
                for (McpCatalog.Hit h : hits) {
                    text.append('\n').append(++n).append(". ").append(h.title() == null ? h.volumeName() : h.title()).append("\n   ").append(h.edition())
                            .append(" (version ").append(h.version()).append(", published ").append(h.publishedAt()).append(", ").append(h.classification())
                            .append(")\n");
                    for (Map<String, Object> m : h.matches()) {
                        text.append("   - ").append(m.get("kind")).append(' ').append(m.get("label")).append(": ").append(m.get("value")).append('\n');
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("edition", h.edition());
                    item.put("cardId", h.cardId());
                    item.put("title", h.title());
                    item.put("volume", h.volume());
                    item.put("volumeName", h.volumeName());
                    item.put("version", h.version());
                    item.put("publishedAt", h.publishedAt());
                    item.put("classification", h.classification());
                    item.put("matches", h.matches());
                    items.add(item);
                }
                return McpSchema.CallToolResult.builder().addTextContent(text.toString().strip()).structuredContent(Map.of("results", items)).isError(false).build();
            } catch (McpCatalog.Refused e) {
                return refused(e);
            }
        }).build();
    }

    static McpStatelessServerFeatures.SyncToolSpecification get(McpCatalog catalog) {
        Map<String, Object> schema = Map.of("type", "object", "required", List.of("edition"), "properties", Map.of(
                "edition", Map.of("type", "string", "description", "The Edition's name (<Volume>@<n>, as search_catalog gives it), or a Volume's Call Number for the Edition in effect now"),
                "maxChars", Map.of("type", "integer", "minimum", 100, "maximum", MAX_CHARS, "default", DEFAULT_CHARS)));
        McpSchema.Tool tool = McpSchema.Tool.builder().name("get_edition").title("Read an Edition")
                .description("Reads an Edition your Library Card may read, after checking its signature, its catalogue card, the lake's copy and its "
                        + "hashes; an Edition failing any check is not served. Returns its text (when it is text), what was extracted from it, and "
                        + "the facts to cite it by.")
                .inputSchema(schema).annotations(readOnly("Read an Edition")).build();
        return McpStatelessServerFeatures.SyncToolSpecification.builder().tool(tool).callHandler((ctx, req) -> {
            try {
                Map<String, Object> a = req.arguments() == null ? Map.of() : req.arguments();
                String edition = string(a, "edition");
                if (edition == null || edition.isBlank()) {
                    throw new McpCatalog.Refused("name the Edition");
                }
                int max = Math.max(100, Math.min(MAX_CHARS, integer(a, "maxChars", DEFAULT_CHARS)));
                McpCatalog.Document d = catalog.get(principal(ctx), edition.strip(), max);
                StringBuilder text = new StringBuilder();
                text.append(d.title() == null ? d.edition() : d.title()).append('\n')
                        .append("Edition: ").append(d.edition()).append('\n')
                        .append("Published: ").append(d.publishedAt()).append(" · ").append(d.classification()).append(" · verified: ").append(d.verdict()).append('\n')
                        .append("SHA-256: ").append(d.sha256()).append(" · signed with ").append(d.signingKey()).append('\n');
                if (d.text() == null) {
                    text.append("\nThis Edition is ").append(d.contentType() == null ? "not text" : d.contentType()).append(" (").append(d.size())
                            .append(" bytes): its text arrives with Tier 2 extraction.");
                } else {
                    text.append("\n").append(d.text());
                    if (d.truncated()) {
                        text.append("\n\n[cut at ").append(max).append(" characters; ask with a larger maxChars for more]");
                    }
                }
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("edition", d.edition());
                s.put("cardId", d.cardId());
                s.put("volume", d.volume());
                s.put("version", d.version());
                s.put("title", d.title());
                s.put("contentType", d.contentType());
                s.put("fileName", d.fileName());
                s.put("size", d.size());
                s.put("publishedAt", d.publishedAt());
                s.put("classification", d.classification());
                s.put("sha256", d.sha256());
                s.put("signingKey", d.signingKey());
                s.put("verdict", d.verdict());
                s.put("truncated", d.truncated());
                s.put("extracts", d.extracts());
                return McpSchema.CallToolResult.builder().addTextContent(text.toString()).structuredContent(s).isError(false).build();
            } catch (McpCatalog.Refused e) {
                return refused(e);
            }
        }).build();
    }

    private static McpSchema.CallToolResult refused(McpCatalog.Refused e) {
        return McpSchema.CallToolResult.builder().addTextContent(e.getMessage()).isError(true).build();
    }

    private static String string(Map<String, Object> a, String k) {
        Object v = a.get(k);
        return v == null ? null : v.toString();
    }

    private static int integer(Map<String, Object> a, String k, int dflt) {
        Object v = a.get(k);
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? dflt : Integer.parseInt(v.toString().strip());
        } catch (NumberFormatException e) {
            throw new McpCatalog.Refused(k + " is a whole number");
        }
    }
}
