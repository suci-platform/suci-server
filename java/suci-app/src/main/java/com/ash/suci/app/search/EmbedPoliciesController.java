// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.changes.AdminChangesController;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgStacks;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Embedding policies over HTTP (S15 §2, §6), with {@code llm.manage} at the node:
 * <ul>
 * <li>{@code GET /api/v1/embed-policies?under=DN}: the policy in force there, the node that decided it and the highest lock above.</li>
 * <li>{@code PUT /api/v1/embed-policies}: {@code {"node", "maxResidency", "locked", "reason"}}. Widening proposes {@code embed.policy.set}
 * (202); narrowing applies at once (200) and stops new sends, keeping the vectors already made.</li>
 * </ul>
 * A node the caller cannot see answers exactly as a missing one: 404, the same sentence, checked before anything else (S15 §2).
 */
@RestController
public class EmbedPoliciesController {

    private final DataSource ds;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgAdminChanges changes;
    private final PgStacks stacks;

    public EmbedPoliciesController(DataSource ds, Authority authority, Entitlements entitlements, PgAudit audit, PgAdminChanges changes, PgStacks stacks) {
        this.ds = ds;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
        this.changes = changes;
        this.stacks = stacks;
    }

    @GetMapping("/api/v1/embed-policies")
    public Map<String, Object> get(@RequestParam("under") String under, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber at = seen(who, under);
        if (!authority.holds(who, LlmGateway.MANAGE, at)) {
            throw new SuciException(ErrorCode.FORBIDDEN, "Reading an embedding policy needs " + LlmGateway.MANAGE + " over " + at + ".");
        }
        EmbedPolicies.Effective e = Jdbc.tx(ds, c -> EmbedPolicies.effective(c, at));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("node", at.toString());
        out.put("maxResidency", e.furthest());
        out.put("decidedAt", visibleOrNull(who, e.from().orElse(null)));
        out.put("lockedAt", visibleOrNull(who, e.lockedAt().orElse(null)));
        out.put("note", "sealed and personal-data passages are embedded locally whatever the policy says");
        return out;
    }

    @PutMapping("/api/v1/embed-policies")
    public ResponseEntity<Map<String, Object>> put(@RequestBody JsonNode body, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (body == null || !body.isObject()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "The body is a JSON object.");
        }
        ObjectNode payload = ((ObjectNode) body).deepCopy();
        String reason = payload.path("reason").isTextual() ? payload.get("reason").asText() : null;
        payload.remove("reason");
        // the node first, before the payload is judged: a hidden node and a missing one give the same 404 whatever else is wrong
        CallNumber at = seen(who, payload.path("node").isTextual() ? payload.get("node").asText() : null);
        EmbedPolicyChange.PolicyAt set;
        try {
            set = EmbedPolicyChange.read(payload.toString());
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, e.getMessage());
        }
        if (!authority.holds(who, LlmGateway.MANAGE, at)) {
            audit.record(who, EmbedPolicyChange.KIND, at.toString(), "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "Setting an embedding policy needs " + LlmGateway.MANAGE + " over " + at + ".");
        }
        boolean widens = Jdbc.tx(ds, c -> EmbedPolicies.widens(EmbedPolicies.effective(c, at), EmbedPolicies.own(c, at, false), set.policy()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("node", at.toString());
        out.put("maxResidency", set.policy().maxResidency());
        out.put("locked", set.policy().locked());
        if (widens) {
            UUID id = AdminChangesController.call(() -> changes.propose(EmbedPolicyChange.KIND, EmbedPolicyChange.payload(at, set.policy()), reason, who));
            out.put("changeId", id);
            out.put("state", "PROPOSED");
            out.put("note", "a second person holding change.approve over the node approves it");
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
        }
        Jdbc.tx(ds, c -> {
            EmbedPolicies.set(c, at, set.policy(), who, null);
            return null;
        });
        audit.record(who, EmbedPolicyChange.KIND, at.toString(), "ALLOWED", false);
        out.put("state", "APPLIED");
        out.put("note", "narrowing applies at once; vectors already made are kept");
        return ResponseEntity.ok(out);
    }

    /** The node if it exists and the caller may see it; otherwise one 404, the same for both. */
    private CallNumber seen(String who, String text) {
        CallNumber at;
        try {
            at = CallNumber.parse(text == null ? "" : text.strip());
        } catch (RuntimeException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "Name a Directory node by its Call Number.");
        }
        // both read before either is tested (s15-models review L9): a missing node and a hidden one take the same work
        boolean exists = stacks.exists(at), reachable = authority.reachable(who, List.of(at)).contains(at);
        if (!exists || !reachable) {
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no node " + at + ".");
        }
        return at;
    }

    /** A deciding node's Call Number only if the caller may see it (a lock above one's reach is shown as decided above, unnamed). */
    private String visibleOrNull(String who, String dn) {
        if (dn == null) {
            return null;
        }
        try {
            CallNumber n = CallNumber.parse(dn);
            return authority.reachable(who, List.of(n)).contains(n) ? dn : "above";
        } catch (RuntimeException e) {
            return null;
        }
    }
}
