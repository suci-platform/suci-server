// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.scim;

import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.app.changes.AdminChangesController;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgScim;
import com.ash.suci.persistence.ScimMemberAddChange;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/**
 * The second person's side of SCIM: a membership into a group that holds a PLATFORM role waits here until someone holding
 * change.approve decides. People reach it with their console token; the SCIM key never does (the token filter refuses it). Kept for one
 * sprint (Sprint 9) beside {@code /api/v1/admin/changes}, which its decisions now are, for SCIM memberships only.
 */
@RestController
public class ScimApprovalController {

    private final PgScim scim;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAdminChanges changes;

    public ScimApprovalController(PgScim scim, Authority authority, Entitlements entitlements, PgAdminChanges changes) {
        this.changes = changes;
        this.scim = scim;
        this.authority = authority;
        this.entitlements = entitlements;
    }

    @GetMapping("/api/v1/admin/scim/changes")
    public List<Map<String, Object>> pending(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        authority.require(entitlements.requireUser(p), "change.approve", null);
        return scim.pending().stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("changeId", c.changeId());
            m.put("group", c.group());
            m.put("member", c.member());
            m.put("proposedAt", c.proposedAt());
            return m;
        }).toList();
    }

    @PostMapping("/api/v1/admin/scim/changes/{id}/approve")
    public Map<String, Object> approve(@PathVariable("id") UUID id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return decide(id, p, true);
    }

    @PostMapping("/api/v1/admin/scim/changes/{id}/reject")
    public Map<String, Object> reject(@PathVariable("id") UUID id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return decide(id, p, false);
    }

    private Map<String, Object> decide(UUID id, Principal p, boolean approve) {
        String who = entitlements.requireUser(p);
        authority.require(who, "change.approve", null);
        // the old URL took no reason; a rejection here records one, as the store needs
        var done = AdminChangesController.call(() -> approve ? changes.approve(id, who, null, ScimMemberAddChange.KIND)
                : changes.reject(id, who, "rejected through the SCIM approvals page", ScimMemberAddChange.KIND));
        return Map.of("changeId", id, "state", done.change().state());
    }
}
