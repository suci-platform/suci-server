// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.domain;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.changes.AdminChangesController;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgStacks;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The door for proposing Domain KG changes (Sprint 9 gate): {@code POST /api/v1/graph/kgs} defines a KG, {@code PUT
 * /api/v1/graph/kgs/{slug}/routes} sets its routes. Neither changes anything at once: each is a maker-checker change, answered 202 with its
 * id, that a second person holding change.approve over the node approves ({@code POST /api/v1/admin/changes/{id}/approve}). A node the
 * caller cannot see, and a KG at one, answer 404 as if they did not exist; a visible node without graph.manage answers 403.
 */
@RestController
public class DomainKgController {

    /** A node no installation holds: what a missing Domain KG is probed against. */
    static final CallNumber ABSENT = CallNumber.parse("o=suci-no-such-domain-kg");

    private final PgAdminChanges changes;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgStacks stacks;
    private final DataSource ds;

    public DomainKgController(PgAdminChanges changes, Authority authority, Entitlements entitlements, PgStacks stacks, DataSource ds) {
        this.changes = changes;
        this.authority = authority;
        this.entitlements = entitlements;
        this.stacks = stacks;
        this.ds = ds;
    }

    @PostMapping("/api/v1/graph/kgs")
    public ResponseEntity<Map<String, Object>> create(@RequestBody JsonNode body, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        object(body);
        CallNumber node = node(text(body, "node"));
        seen(who, node, "There is no node " + node + ".");
        authority.require(who, DomainChanges.PERMISSION, node);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("slug", text(body, "slug"));
        payload.put("displayName", text(body, "displayName"));
        payload.put("node", node.toString());
        if (body.has("routes") && !body.get("routes").isNull()) {
            payload.put("routes", body.get("routes"));
        }
        return proposed(DomainCreateHandler.KIND, payload, text(body, "reason"), who);
    }

    @PutMapping("/api/v1/graph/kgs/{slug}/routes")
    public ResponseEntity<Map<String, Object>> routes(@PathVariable("slug") String slug, @RequestBody JsonNode body,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        object(body);
        String missing = "There is no Domain KG " + slug + ".";
        Optional<CallNumber> found = kgNode(slug);
        if (found.isEmpty()) {
            // the same probes a hidden KG's node runs, so a missing slug does not answer faster than one the caller may not see
            seen(who, ABSENT, missing);
            throw new SuciException(ErrorCode.NOT_FOUND, missing);
        }
        CallNumber node = found.get();
        seen(who, node, missing);
        authority.require(who, DomainChanges.PERMISSION, node);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("slug", slug);
        payload.put("node", node.toString());
        payload.put("routes", body.get("routes"));
        return proposed(DomainRouteHandler.KIND, payload, text(body, "reason"), who);
    }

    private ResponseEntity<Map<String, Object>> proposed(String kind, Map<String, Object> payload, String reason, String who) {
        UUID id = AdminChangesController.call(() -> changes.propose(kind, DomainChanges.json(payload), reason, who));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changeId", id);
        out.put("kind", kind);
        out.put("state", "PROPOSED");
        out.put("note", "a second person holding change.approve over the node approves it");
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    /** A node that exists and that the caller (an agent: and everyone behind it) may see; otherwise the same 404 either way. */
    private void seen(String who, CallNumber node, String sentence) {
        boolean exists = stacks.exists(node);
        boolean reached = authority.reachable(who, List.of(node)).contains(node);
        if (!exists || !reached) {
            throw new SuciException(ErrorCode.NOT_FOUND, sentence);
        }
    }

    private Optional<CallNumber> kgNode(String slug) {
        // a malformed slug still runs the lookup (it finds nothing), so it costs what a well-formed one does
        boolean wellFormed = slug != null && DomainChanges.SLUG.matcher(slug).matches();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT n.call_number FROM domain_kgs k "
                + "JOIN library_nodes n ON n.node_id = k.node_id WHERE k.slug = ? AND k.tx_to IS NULL")) {
            ps.setString(1, slug == null ? "" : slug);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && wellFormed ? Optional.of(CallNumber.parse(rs.getString(1))) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the Domain KGs could not be read", e);
        }
    }

    private static void object(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "The request body is a JSON object.");
        }
    }

    private static CallNumber node(String text) {
        try {
            if (text != null && !text.isBlank()) {
                return CallNumber.parse(text.strip());
            }
        } catch (IllegalArgumentException e) {
            // the same sentence as no node at all
        }
        throw new SuciException(ErrorCode.BAD_REQUEST, "A Domain KG is defined at a Directory node, named by its Call Number.");
    }

    private static String text(JsonNode b, String field) {
        JsonNode v = b.get(field);
        return v != null && v.isTextual() ? v.asText() : null;
    }
}
