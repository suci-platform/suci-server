// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.app.api.Bodies;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The graph over HTTP (Sprint 9): SPARQL ({@code POST /api/v1/graph/query}), a node and its edges ({@code GET /api/v1/graph/node}) and
 * the Domain KGs in scope ({@code GET /api/v1/graph/kgs}), all through {@link GraphQueries}. A bound broken is a 400 with one sentence,
 * checked before anything is read from the graph. The explorer's doors ({@code node}, {@code neighbourhood}, {@code expand}) take
 * {@code shelf}, {@code validAt} and {@code knownAt} (S14 §4, §5).
 */
@RestController
public class GraphController {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> FIELDS = Set.of("query", "validAt", "knownAt", "under", "graphs", "kg", "limit", "timeoutMs", "shelf");

    private final GraphQueries queries;
    private final Entitlements entitlements;

    public GraphController(GraphQueries queries, Entitlements entitlements) {
        this.queries = queries;
        this.entitlements = entitlements;
    }

    @PostMapping("/api/v1/graph/query")
    public Map<String, Object> query(HttpServletRequest http, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        byte[] body = Bodies.read(http, GraphQueries.MAX_BODY_BYTES, "A graph query");
        JsonNode b;
        try {
            b = JSON.readTree(body);
        } catch (IOException e) {
            throw GraphQueries.bad("The request body is not JSON.");
        }
        if (b == null || !b.isObject()) {
            throw GraphQueries.bad("The request body is a JSON object with the query in query.");
        }
        for (Iterator<String> it = b.fieldNames(); it.hasNext(); ) {
            String f = it.next();
            if (!FIELDS.contains(f)) {
                throw GraphQueries.bad("A graph query has no field " + f + ".");
            }
        }
        JsonNode q = b.get("query");
        if (q == null || !q.isTextual() || q.asText().isBlank()) {
            throw GraphQueries.bad("Give the SPARQL query in query.");
        }
        if (q.asText().getBytes(StandardCharsets.UTF_8).length > GraphQueries.MAX_QUERY_BYTES) {
            throw GraphQueries.bad("A query may be up to " + GraphQueries.MAX_QUERY_BYTES + " bytes long.");
        }
        int limit = integer(b, "limit", GraphQueries.DEFAULT_LIMIT, GraphQueries.MAX_LIMIT);
        int timeoutMs = integer(b, "timeoutMs", GraphQueries.DEFAULT_TIMEOUT_MS, GraphQueries.MAX_TIMEOUT_MS);
        // graphs names the tiers, or a Shelf as urn:focus:<shelfId> (S13 Tier C), which reads every tier of its members
        String graphsText = text(b, "graphs");
        boolean focus = graphsText != null && graphsText.startsWith(com.ash.suci.graph.spi.GraphScope.Rule.Shelf.FOCUS);
        GraphQueries.Graphs graphs = focus ? null : GraphQueries.Graphs.parse(graphsText);
        java.util.UUID shelf = ShelfScopes.one(ShelfScopes.parse("shelf", text(b, "shelf")), focus ? ShelfScopes.parse("graphs", graphsText) : null);
        List<String> kg = new ArrayList<>();
        JsonNode k = b.get("kg");
        if (k != null && !k.isNull()) {
            if (!k.isArray()) {
                throw GraphQueries.bad("kg is a list of Domain KG slugs.");
            }
            for (JsonNode s : k) {
                kg.add(s.isTextual() ? s.asText() : null);
            }
        }
        return queries.query(who, new GraphQueries.Request(q.asText(), GraphQueries.instant("validAt", text(b, "validAt")),
                GraphQueries.instant("knownAt", text(b, "knownAt")), GraphQueries.callNumber("under", text(b, "under")), graphs,
                GraphQueries.slugs(kg), limit, timeoutMs, "rest", 0, shelf));
    }

    @GetMapping("/api/v1/graph/node")
    public Map<String, Object> node(@RequestParam(name = "iri", required = false) String iri, @RequestParam(name = "dir", defaultValue = "both") String dir,
            @RequestParam(name = "validAt", required = false) String validAt, @RequestParam(name = "under", required = false) String under,
            @RequestParam(name = "limit", required = false) String limit, @RequestParam(name = "cursor", required = false) String cursor,
            @RequestParam(name = "knownAt", required = false) String knownAt, @RequestParam(name = "shelf", required = false) String shelf,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        int n = GraphQueries.NODE_DEFAULT_LIMIT;
        if (limit != null) {
            try {
                n = Integer.parseInt(limit.strip());
            } catch (NumberFormatException e) {
                throw GraphQueries.bad("limit is between 1 and " + GraphQueries.NODE_MAX_LIMIT + ".");
            }
        }
        return queries.node(who, iri, dir, GraphQueries.instant("validAt", validAt), GraphQueries.instant("knownAt", knownAt),
                GraphQueries.callNumber("under", under), ShelfScopes.parse("shelf", shelf), n, cursor);
    }

    /** The explorer's picture of a node: what lies within {@code hops} of it, leaves grouped by type when it is crowded. */
    @GetMapping("/api/v1/graph/neighbourhood")
    public Map<String, Object> neighbourhood(@RequestParam(name = "iri", required = false) String iri, @RequestParam(name = "hops", required = false) String hops,
            @RequestParam(name = "limit", required = false) String limit, @RequestParam(name = "under", required = false) String under,
            @RequestParam(name = "shelf", required = false) String shelf, @RequestParam(name = "validAt", required = false) String validAt,
            @RequestParam(name = "knownAt", required = false) String knownAt, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return queries.neighbourhood(who, iri, hops, limit, GraphQueries.callNumber("under", under), ShelfScopes.parse("shelf", shelf),
                GraphQueries.instant("validAt", validAt), GraphQueries.instant("knownAt", knownAt));
    }

    /** One group of a node's leaves, a page at a time. */
    @GetMapping("/api/v1/graph/expand")
    public Map<String, Object> expand(@RequestParam(name = "iri", required = false) String iri, @RequestParam(name = "group", required = false) String group,
            @RequestParam(name = "cursor", required = false) String cursor, @RequestParam(name = "limit", required = false) String limit,
            @RequestParam(name = "under", required = false) String under, @RequestParam(name = "shelf", required = false) String shelf,
            @RequestParam(name = "validAt", required = false) String validAt, @RequestParam(name = "knownAt", required = false) String knownAt,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return queries.expand(who, iri, group, cursor, limit, GraphQueries.callNumber("under", under), ShelfScopes.parse("shelf", shelf),
                GraphQueries.instant("validAt", validAt), GraphQueries.instant("knownAt", knownAt));
    }

    @GetMapping("/api/v1/graph/kgs")
    public Map<String, Object> kgs(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return queries.kgs(entitlements.requireUser(p));
    }

    /** The error envelope: {@code code} and {@code detail}, and {@code queryId} beside them when the server log holds more. */
    @ExceptionHandler(GraphQueryException.class)
    ResponseEntity<ProblemDetail> refused(GraphQueryException e) {
        ProblemDetail d = ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(e.status()), e.getMessage());
        d.setProperty("code", e.code());
        if (e.queryId() != null) {
            d.setProperty("queryId", e.queryId());
        }
        return ResponseEntity.status(e.status()).body(d);
    }

    private static String text(JsonNode b, String field) {
        JsonNode v = b.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isTextual()) {
            throw GraphQueries.bad(field + " is text.");
        }
        return v.asText();
    }

    private static int integer(JsonNode b, String field, int dflt, int max) {
        JsonNode v = b.get(field);
        if (v == null || v.isNull()) {
            return dflt;
        }
        if (!v.canConvertToInt() || !v.isIntegralNumber() || v.asInt() < 1 || v.asInt() > max) {
            throw GraphQueries.bad(field + " is between 1 and " + max + ".");
        }
        return v.asInt();
    }
}
