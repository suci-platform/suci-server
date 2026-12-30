// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgCatalog;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Need-to-know, as the owner decided. Administrators manage the Directory through {@code /api/v1/admin/directory}, which shows what a node
 * holds and never what a document says. Content ({@code /api/v1/catalog/editions}) needs the Library Card; every read is in the audit log,
 * and a read by a system-admin is flagged (privileged) for compliance officers and auditors ({@code /api/v1/admin/audit/privileged}).
 */
@RestController
public class CatalogController {

    private final PgCatalog catalog;
    private final PgAudit audit;
    private final Authority authority;
    private final Entitlements entitlements;

    public CatalogController(PgCatalog catalog, PgAudit audit, Authority authority, Entitlements entitlements) {
        this.catalog = catalog;
        this.audit = audit;
        this.authority = authority;
        this.entitlements = entitlements;
    }

    /** The management view: under a node, or every Library the person manages. */
    @GetMapping("/api/v1/admin/directory")
    public List<PgCatalog.ManagedNode> directory(@RequestParam(name = "under", required = false) String under,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = RolesController.scope(under);
        if (node != null) {
            authority.require(who, "directory.manage", node);
            return seen(who, catalog.manage(node));
        }
        List<PgCatalog.ManagedNode> out = new ArrayList<>();
        for (CallNumber lib : catalog.libraries()) {
            if (authority.holds(who, "directory.manage", lib)) {
                out.addAll(seen(who, catalog.manage(lib).subList(0, 1)));
            }
        }
        return out;
    }

    /**
     * Of these rows, those the person may see in the Stacks, each with a child count that never includes a node hidden from them (S17
     * review B4: a node behind a wall the person is outside of is not listed, nor counted, nor are its Editions described).
     */
    private List<PgCatalog.ManagedNode> seen(String who, List<PgCatalog.ManagedNode> rows) {
        List<CallNumber> nodes = rows.stream().map(r -> CallNumber.parse(r.callNumber())).toList();
        java.util.Set<CallNumber> visible = authority.reachable(who, nodes);
        List<PgCatalog.ManagedNode> out = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            PgCatalog.ManagedNode r = rows.get(i);
            if (visible.contains(nodes.get(i))) {
                out.add(new PgCatalog.ManagedNode(r.callNumber(), r.type(), r.name(), authority.reachableChildren(who, nodes.get(i), r.children()),
                        r.editions(), r.latestVersion(), r.latestCommittedAt(), r.effectiveAt(), r.expiresAt(), r.protection(), r.classification()));
            }
        }
        return out;
    }

    /** A Volume's editions and what was extracted from them: content. */
    @GetMapping("/api/v1/catalog/editions")
    public List<PgCatalog.Edition> editions(@RequestParam("volume") String volume, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = RolesController.scope(volume);
        if (node == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "name the Volume");
        }
        // through Authority, so an agent reads only where every person behind it may (its own card alone could be wider)
        // a Volume the caller cannot read, or one that is not there, is the same 404 (S17 review B2)
        if (!authority.holds(who, "content.read", node) || !authority.exists(node)) {
            audit.record(who, "content.read", node.toString(), "DENIED", false);
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no Volume " + node);
        }
        boolean privileged = authority.rolesAt(who, node).contains("system-admin");
        audit.record(who, "content.read", node.toString(), "ALLOWED", privileged);
        return catalog.editions(node, authority.holds(who, "content.curate", node));
    }

    /** The audit log, newest first: everything, or only the privileged reads. */
    @GetMapping("/api/v1/admin/audit")
    public Map<String, Object> audit(@RequestParam(name = "days", defaultValue = "7") int days,
            @RequestParam(name = "privileged", defaultValue = "false") boolean privileged, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (!authority.power(who, "audit.read")) {
            throw new SuciException(ErrorCode.FORBIDDEN, "this needs audit.read");
        }
        Instant since = Instant.now().minusSeconds(86_400L * Math.max(1, Math.min(days, 3650)));
        return Map.of("since", since, "privilegedOnly", privileged, "lines", audit.lines(since, privileged, 500),
                "privilegedCount", audit.privileged(since, 500).size());
    }

    /** Every content read through system-admin, for compliance officers and auditors. */
    @GetMapping("/api/v1/admin/audit/privileged")
    public Map<String, Object> privileged(@RequestParam(name = "days", defaultValue = "30") int days, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (!authority.power(who, "audit.read")) {
            throw new SuciException(ErrorCode.FORBIDDEN, "this needs audit.read");
        }
        return Map.of("since", Instant.now().minusSeconds(86_400L * Math.max(1, Math.min(days, 3650))),
                "reads", audit.privileged(Instant.now().minusSeconds(86_400L * Math.max(1, Math.min(days, 3650))), 500));
    }
}
