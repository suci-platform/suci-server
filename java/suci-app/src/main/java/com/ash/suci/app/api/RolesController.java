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
import com.ash.suci.persistence.PgAudit;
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
 * (system-admin, auditor, ...) only with role.manage. Asking for a role for yourself records a proposal that a second person holding
 * change.approve approves (four eyes); neither the proposer nor the person receiving the role may approve it.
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

    public RolesController(AccessControl access, Authority authority, Entitlements entitlements, PgAudit audit) {
        this.access = access;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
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
        if (who.equals(g.principal())) {
            UUID id = call(() -> access.proposeRole(g.principal(), g.role(), scope, g.reason(), who));
            audit.record(who, "role.proposed", g.role() + " @ " + (scope == null ? "installation" : scope), "ALLOWED", false);
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("changeId", id, "state", "PROPOSED",
                    "note", "a role for yourself needs a second person: someone holding change.approve approves it"));
        }
        RoleAssignment r = call(() -> access.assignRole(g.principal(), g.role(), scope, Instant.now(), who));
        audit.record(who, "role.assigned", g.principal() + ": " + g.role() + " @ " + (scope == null ? "installation" : scope), "ALLOWED", false);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("assignmentId", r.id(), "state", "ASSIGNED"));
    }

    @PostMapping("/api/v1/admin/roles/changes/{id}/approve")
    public Map<String, Object> approve(@PathVariable("id") UUID id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (!authority.profile(who).powers().contains("change.approve") && !authority.profile(who).powers().contains("*")) {
            throw new SuciException(ErrorCode.FORBIDDEN, "approving a change needs change.approve");
        }
        RoleAssignment r = call(() -> access.approveRole(id, who));
        audit.record(who, "role.approved", r.principalId() + ": " + r.roleId(), "ALLOWED", false);
        return Map.of("changeId", id, "state", "APPLIED", "assignmentId", r.id());
    }

    static CallNumber scope(String s) {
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
