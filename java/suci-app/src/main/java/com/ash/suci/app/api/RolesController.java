// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AccessException;
import com.ash.suci.core.access.RoleAssignment;
import com.ash.suci.core.access.RoleLevel;
import com.ash.suci.app.changes.AdminChangesController;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.RoleAssignChange;
import com.ash.suci.persistence.PgRoleViews;
import java.util.LinkedHashMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Granting roles. NODE roles (reader, writer, curator, admin) at any node, by whoever holds role.assign there; PLATFORM roles
 * (system-admin, auditor, ...) only with role.manage. Every grant is a proposal (maker-checker, Sprint 9) that a second person holding
 * change.approve over the node approves; neither the proposer nor the person receiving the role may approve it. With maker-checker off
 * (development only) a grant to someone else applies at once, and only a role for yourself waits, as before Sprint 9. Ending a role
 * narrows access and applies at once.
 */
@RestController
public class RolesController {

    /** {@code scope} is a Call Number; blank for the whole installation. */
    public record Grant(String principal, String role, String scope, String reason) {
    }

    private final AccessControl access;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgRoleViews views;
    private final PgAdminChanges changes;

    public RolesController(AccessControl access, Authority authority, Entitlements entitlements, PgAudit audit, PgRoleViews views,
            PgAdminChanges changes) {
        this.changes = changes;
        this.access = access;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
        this.views = views;
    }

    /**
     * The Roles page in one answer: who holds a role at the node and why (HERE, INHERITED from an ancestor, or BELOW), the catalogue, the
     * requests waiting for a second person, and what this person may do here. Without {@code at}: the whole installation (role.manage).
     */
    @GetMapping("/api/v1/admin/roles")
    public Map<String, Object> roles(@RequestParam(name = "at", required = false) String at, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = scope(at);
        boolean platform = authority.holds(who, "role.manage", null);
        if (node == null ? !platform : !authority.holds(who, "role.assign", node)) {
            throw new SuciException(ErrorCode.FORBIDDEN, "this needs role.assign over " + (node == null ? "the installation (role.manage)" : node));
        }
        var powers = authority.profile(who).powers();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("at", node == null ? null : node.toString());
        out.put("holders", views.holders(node == null ? "" : node.ltree()));
        out.put("roles", views.roles());
        out.put("requests", views.requests(node == null ? "" : node.ltree()));
        out.put("you", Map.of("user", who, "grantPlatform", platform, "approve", powers.contains("change.approve") || powers.contains("*")));
        return out;
    }

    /** Ends an assignment now, by whoever could have granted it (not by its holder: no one removes their own oversight quietly either). */
    @PostMapping("/api/v1/admin/roles/assignments/{id}/end")
    public Map<String, Object> end(@PathVariable("id") UUID id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        String[] a = views.assignment(id).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "no current role assignment " + id));
        if (call(() -> access.roleLevel(a[0])) == RoleLevel.PLATFORM || a[1].isEmpty()) {
            authority.require(who, "role.manage", null);
        } else {
            authority.require(who, "role.assign", CallNumber.parse(a[1]));
        }
        call(() -> {
            access.endRole(id, Instant.now(), who);
            return null;
        });
        audit.record(who, "role.ended", id.toString(), "ALLOWED", false);
        return Map.of("assignmentId", id, "state", "ENDED");
    }


    @PostMapping("/api/v1/admin/roles/assignments")
    public ResponseEntity<Map<String, Object>> grant(@RequestBody Grant g, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (g.principal() == null || g.principal().isBlank() || g.role() == null || g.role().isBlank()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "principal and role are required");
        }
        CallNumber scope = scope(g.scope());
        RoleLevel level = call(() -> access.roleLevel(g.role()));
        if (level == RoleLevel.PLATFORM) {
            authority.require(who, "role.manage", null);
        } else if (scope == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, g.role() + " is a node role: name the node (scope)");
        } else {
            authority.require(who, "role.assign", scope);
        }
        if (changes.enabled() || changes.samePerson(who, g.principal())) {
            UUID id = AdminChangesController.call(() -> changes.propose(RoleAssignChange.KIND, RoleAssignChange.payload(g.principal(), g.role(), scope),
                    g.reason(), who));
            audit.record(who, "role.proposed", g.principal() + ": " + g.role() + " @ " + (scope == null ? "installation" : scope), "ALLOWED", false);
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("changeId", id, "state", "PROPOSED",
                    "note", "a grant needs a second person: someone holding change.approve over " + (scope == null ? "the installation" : scope) + " approves it"));
        }
        RoleAssignment r = call(() -> access.assignRole(g.principal(), g.role(), scope, Instant.now(), who));
        audit.record(who, "role.assigned", g.principal() + ": " + g.role() + " @ " + (scope == null ? "installation" : scope), "ALLOWED", false);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("assignmentId", r.id(), "state", "ASSIGNED"));
    }

    /** Kept for one sprint (Sprint 9) beside {@code POST /api/v1/admin/changes/{id}/approve}, which it now is, for role grants only. */
    @PostMapping("/api/v1/admin/roles/changes/{id}/approve")
    public Map<String, Object> approve(@PathVariable("id") UUID id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (!authority.profile(who).powers().contains("change.approve") && !authority.profile(who).powers().contains("*")) {
            throw new SuciException(ErrorCode.FORBIDDEN, "approving a change needs change.approve");
        }
        var done = AdminChangesController.call(() -> changes.approve(id, who, null, RoleAssignChange.KIND));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changeId", id);
        out.put("state", done.change().state());
        views.assignmentOf(id).ifPresent(a -> out.put("assignmentId", a));
        return out;
    }

    public static CallNumber scope(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return CallNumber.parse(s);
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "not a Call Number: " + s);
        }
    }

    static <T> T call(java.util.function.Supplier<T> work) {
        try {
            return work.get();
        } catch (AccessException e) {
            String m = String.valueOf(e.getMessage());
            throw new SuciException(m.startsWith("four eyes") ? ErrorCode.FORBIDDEN : m.startsWith("no ") ? ErrorCode.NOT_FOUND : ErrorCode.CONFLICT, m);
        }
    }
}
