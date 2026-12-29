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
 * catalogue behind it. Tools: {@code search_catalog} and {@code get_edition}; both only read. {@code query_graph} (Sprint 9) is added by the
 * server once its graph door is ready ({@link #addGraph}), and the Shelf tools (Sprint 13) likewise ({@link #addShelves}).
 */
public final class SuciMcp {

    public static final String PRINCIPAL = "suci.principal";
    static final int MAX_LIMIT = 50;
    static final int DEFAULT_CHARS = 20_000;
    static final int MAX_CHARS = 200_000;
    static final int GRAPH_MAX_LIMIT = 500;
    static final int GRAPH_DEFAULT_LIMIT = 100;
    /** About what an agent's context can take in one answer; rows past it are dropped and the answer is marked truncated. */
    /** The most characters a {@code query_graph} answer takes, as the JSON text sent: the door cuts rows to fit, and audits what is sent. */
    public static final int GRAPH_MAX_CHARS = 64_000;

    private final HttpServletStatelessServerTransport transport;
    private final McpStatelessSyncServer server;
    private final ObjectMapper json;

    /**
     * {@code endpoint}: the path the servlet answers; {@code principalOf}: the request's principal (null when none: refused).
     */
    public SuciMcp(McpCatalog catalog, ObjectMapper json, String endpoint, String version, Function<HttpServletRequest, String> principalOf) {
        this.json = json;
        JacksonMcpJsonMapper mapper = new JacksonMcpJsonMapper(json);
        this.transport = HttpServletStatelessServerTransport.builder().jsonMapper(mapper).messageEndpoint(endpoint)
                .contextExtractor(req -> {
                    String who = principalOf.apply(req);
                    return who == null ? McpTransportContext.EMPTY : McpTransportContext.create(Map.of(PRINCIPAL, who));
                }).build();
        this.server = McpServer.sync(transport).serverInfo("suci", version)
                .instructions("Sūci is a bank's governed knowledge library. Every answer is what your Library Card may see, as of now. "
                        + "Search with search_catalog, then read an Edition with get_edition; cite Editions by their name (<Volume>@<n>).")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).resources(false, false).build())
                .tools(search(catalog), get(catalog)).build();
    }

    /** The servlet to register at the endpoint. */
    public HttpServlet servlet() {
        return transport;
    }

    public void close() {
        server.close();
    }

    /** Adds {@code query_graph}, answered by {@code graph}. */
    public void addGraph(McpGraph graph) {
        server.addTool(queryGraph(graph, json));
    }

    /** Adds {@code list_shelves}, {@code get_shelf} and {@code study_table_add} (Sprint 13), answered by {@code shelves}. */
    public void addShelves(McpShelves shelves) {
        server.addTool(listShelves(shelves, json));
        server.addTool(getShelf(shelves, json));
        server.addTool(studyTableAdd(shelves, json));
    }

    /** The change feed's base address: {@code suci://events} starts a feed, {@code suci://events/<cursor>} continues one. */
    public static final String EVENTS = "suci://events";

    /** Adds the {@code events} resource (Sprint 12), answered by {@code events}. */
    public void addEvents(McpEvents events) {
        McpSchema.Resource start = McpSchema.Resource.builder().uri(EVENTS).name("events").title("Change feed")
                .description("What changed in what your Library Card may read, from now on: {events, cursor}. Read " + EVENTS + "/<cursor> for the next page.")
                .mimeType("application/json").build();
        server.addResource(new McpStatelessServerFeatures.SyncResourceSpecification(start, (ctx, req) -> readEvents(events, ctx, req)));
        McpSchema.ResourceTemplate next = McpSchema.ResourceTemplate.builder().uriTemplate(EVENTS + "/{cursor}").name("events-after")
                .title("Change feed, after a cursor").description("The next page of a change feed: {events, cursor}.").mimeType("application/json").build();
        server.addResourceTemplate(new McpStatelessServerFeatures.SyncResourceTemplateSpecification(next, (ctx, req) -> readEvents(events, ctx, req)));
    }

    private McpSchema.ReadResourceResult readEvents(McpEvents events, McpTransportContext ctx, McpSchema.ReadResourceRequest req) {
        String uri = req.uri();
        String cursor = uri.equals(EVENTS) ? null : uri.startsWith(EVENTS + "/") ? uri.substring(EVENTS.length() + 1) : null;
        if (cursor == null && !uri.equals(EVENTS)) {
            throw new McpCatalog.Refused("There is no such feed.");
        }
        try {
            String text = json.writeValueAsString(events.page(principal(ctx), cursor));
            return new McpSchema.ReadResourceResult(List.of(new McpSchema.TextResourceContents(uri, "application/json", text)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new McpCatalog.Refused("The page could not be written.");
        }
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
                "query", Map.of("type", "string", "description", "Words to find, best matches first: a title, a term, an identifier (LEI, ISIN, IBAN, control id), an amount"),
                "under", Map.of("type", "string", "description", "Only under this node, by its Call Number (e.g. ou=Risk,o=Bank)"),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", MAX_LIMIT, "default", 10),
                "validAt", Map.of("type", "string", "description", "Search as of this time (ISO-8601, e.g. 2026-06-30T00:00:00Z): what you could have found then"),
                "mode", Map.of("type", "array", "items", Map.of("type", "string", "enum", List.of("lexical", "vector", "graph")),
                        "description", "How to match: by words, by meaning, by banking concept; all by default")));
        McpSchema.Tool tool = McpSchema.Tool.builder().name("search_catalog").title("Search the catalogue")
                .description("Finds the Editions your Library Card may read whose text, headings, title or Volume name best match the query. Returns each "
                        + "Edition's name and title, and the passages that matched, each with a snippet and its place in the text.")
                .inputSchema(schema).annotations(readOnly("Search the catalogue")).build();
        return McpStatelessServerFeatures.SyncToolSpecification.builder().tool(tool).callHandler((ctx, req) -> {
            try {
                Map<String, Object> a = req.arguments() == null ? Map.of() : req.arguments();
                String query = string(a, "query");
                if (query == null || query.isBlank()) {
                    throw new McpCatalog.Refused("give a query");
                }
                int limit = Math.max(1, Math.min(MAX_LIMIT, integer(a, "limit", 10)));
                List<McpCatalog.Hit> hits = catalog.search(principal(ctx), query, string(a, "under"), limit, string(a, "validAt"), strings(a, "mode"));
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

    static McpStatelessServerFeatures.SyncToolSpecification queryGraph(McpGraph graph, ObjectMapper json) {
        Map<String, Object> schema = Map.of("type", "object", "required", List.of("sparql"), "properties", Map.of(
                "sparql", Map.of("type", "string", "description", "A SPARQL 1.1 SELECT or ASK query"),
                "validAt", Map.of("type", "string", "description", "Answer as of this time (ISO-8601); now when left out"),
                "under", Map.of("type", "string", "description", "Only graphs under this node, by its Call Number (e.g. ou=Risk,o=Bank)"),
                "kg", Map.of("type", "array", "items", Map.of("type", "string"), "description", "Only these Domain KGs, by slug (e.g. risk); "
                        + "facts and mentions name the graphs of extracted facts and mentions, which are read only when named"),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", GRAPH_MAX_LIMIT, "default", GRAPH_DEFAULT_LIMIT)));
        McpSchema.Tool tool = McpSchema.Tool.builder().name("query_graph").title("Query the knowledge graph")
                .description("Runs a SPARQL SELECT or ASK over the graphs your Library Card may read: the graphs of the Editions in effect and "
                        + "the Domain KG slices taken from them. Returns W3C SPARQL JSON results; a long answer is cut and marked truncated.")
                .inputSchema(schema).annotations(readOnly("Query the knowledge graph")).build();
        return McpStatelessServerFeatures.SyncToolSpecification.builder().tool(tool).callHandler((ctx, req) -> {
            try {
                Map<String, Object> a = req.arguments() == null ? Map.of() : req.arguments();
                String sparql = string(a, "sparql");
                if (sparql == null || sparql.isBlank()) {
                    throw new McpCatalog.Refused("give a SPARQL query");
                }
                int limit = integer(a, "limit", GRAPH_DEFAULT_LIMIT);
                if (limit < 1 || limit > GRAPH_MAX_LIMIT) {
                    throw new McpCatalog.Refused("limit is between 1 and " + GRAPH_MAX_LIMIT + ".");
                }
                Map<String, Object> answer = graph.query(principal(ctx), sparql, string(a, "validAt"), string(a, "under"), strings(a, "kg"), limit,
                        GRAPH_MAX_CHARS);
                // the JSON once, as text: the same payload again as structured content would double what is sent past the cap
                return McpSchema.CallToolResult.builder().addTextContent(json.writeValueAsString(answer)).isError(false).build();
            } catch (McpCatalog.Refused e) {
                return refused(e);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                return refused(new McpCatalog.Refused("the answer could not be written."));
            }
        }).build();
    }

    static McpStatelessServerFeatures.SyncToolSpecification listShelves(McpShelves shelves, ObjectMapper json) {
        Map<String, Object> schema = Map.of("type", "object", "properties", Map.of(
                "kind", Map.of("type", "string", "enum", List.of("SHELF", "STUDY_TABLE")),
                "under", Map.of("type", "string", "description", "Only Shelves homed under this node, by its Call Number"),
                "cursor", Map.of("type", "string", "description", "The cursor of the page before"),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", MAX_LIMIT, "default", 20)));
        McpSchema.Tool tool = McpSchema.Tool.builder().name("list_shelves").title("List Shelves")
                .description("Lists the Shelves and Study Tables your Library Card may see. A Shelf selects Volumes; it grants nothing.")
                .inputSchema(schema).annotations(readOnly("List Shelves")).build();
        return shelfTool(tool, json, (who, a) -> shelves.list(who, string(a, "kind"), string(a, "under"), string(a, "cursor"), page(a, 20)));
    }

    static McpStatelessServerFeatures.SyncToolSpecification getShelf(McpShelves shelves, ObjectMapper json) {
        Map<String, Object> schema = Map.of("type", "object", "required", List.of("shelf"), "properties", Map.of(
                "shelf", Map.of("type", "string", "description", "The Shelf's id, as list_shelves gives it"),
                "cursor", Map.of("type", "string", "description", "The cursor of the page before"),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", MAX_LIMIT, "default", 20),
                "validAt", Map.of("type", "string", "description", "Members as of this time (ISO-8601); now when left out")));
        McpSchema.Tool tool = McpSchema.Tool.builder().name("get_shelf").title("Read a Shelf")
                .description("Reads a Shelf and a page of the members your Library Card may see. There is no total.")
                .inputSchema(schema).annotations(readOnly("Read a Shelf")).build();
        return shelfTool(tool, json, (who, a) -> {
            String shelf = string(a, "shelf");
            if (shelf == null || shelf.isBlank()) {
                throw new McpCatalog.Refused("name the shelf");
            }
            return shelves.get(who, shelf.strip(), string(a, "cursor"), page(a, 20), string(a, "validAt"));
        });
    }

    static McpStatelessServerFeatures.SyncToolSpecification studyTableAdd(McpShelves shelves, ObjectMapper json) {
        Map<String, Object> schema = Map.of("type", "object", "required", List.of("members"), "properties", Map.of(
                "shelf", Map.of("type", "string", "description", "Your Study Table's id; left out, a new one is made"),
                "name", Map.of("type", "string", "description", "The name of the new Study Table"),
                "members", Map.of("type", "array", "items", Map.of("type", "string"), "description", "Volumes, Stacks or Wings, by Call Number")));
        McpSchema.Tool tool = McpSchema.Tool.builder().name("study_table_add").title("Add to a Study Table")
                .description("Adds documents to your own Study Table, a private list that expires, making one when you name none.")
                .inputSchema(schema).annotations(new McpSchema.ToolAnnotations("Add to a Study Table", false, false, false, false, null)).build();
        return shelfTool(tool, json, (who, a) -> {
            List<String> members = strings(a, "members");
            if (members.isEmpty()) {
                throw new McpCatalog.Refused("give the members to add");
            }
            return shelves.studyTableAdd(who, string(a, "shelf"), string(a, "name"), members);
        });
    }

    private static int page(Map<String, Object> a, int dflt) {
        return Math.max(1, Math.min(MAX_LIMIT, integer(a, "limit", dflt)));
    }

    private static McpStatelessServerFeatures.SyncToolSpecification shelfTool(McpSchema.Tool tool, ObjectMapper json,
            java.util.function.BiFunction<String, Map<String, Object>, Map<String, Object>> work) {
        return McpStatelessServerFeatures.SyncToolSpecification.builder().tool(tool).callHandler((ctx, req) -> {
            try {
                Map<String, Object> a = req.arguments() == null ? Map.of() : req.arguments();
                Map<String, Object> answer = work.apply(principal(ctx), a);
                return McpSchema.CallToolResult.builder().addTextContent(json.writeValueAsString(answer)).isError(false).build();
            } catch (McpCatalog.Refused e) {
                return refused(e);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                return refused(new McpCatalog.Refused("the answer could not be written."));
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

    private static List<String> strings(Map<String, Object> a, String k) {
        Object v = a.get(k);
        if (v == null) {
            return List.of();
        }
        if (v instanceof List<?> l && l.stream().allMatch(String.class::isInstance)) {
            return l.stream().map(String.class::cast).toList();
        }
        throw new McpCatalog.Refused(k + " is a list of texts.");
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
