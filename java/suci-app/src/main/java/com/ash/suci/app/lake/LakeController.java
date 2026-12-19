// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.lake;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.RolesController;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgLakeProtection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Write protection of the lake (F-LAKE-03): what the store enforces, what each node requires (set by those holding retention.manage
 * there), and the lake audit (audit.read over the installation).
 */
@RestController
public class LakeController {

    private final EditionService editions;
    private final LakeAudit audit;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit log;

    public LakeController(EditionService editions, LakeAudit audit, Authority authority, Entitlements entitlements, PgAudit log) {
        this.editions = editions;
        this.audit = audit;
        this.authority = authority;
        this.entitlements = entitlements;
        this.log = log;
    }

    /** What applies at a node, its own requirement, and what the store enforces. */
    @GetMapping("/api/v1/lake/protection")
    public Map<String, Object> protection(@RequestParam("at") String at, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        entitlements.requireUser(p);
        CallNumber node = node(at);
        return view(node);
    }

    public record Change(String at, String mode, Integer retainDays) {
    }

    /** Sets a node's own requirement ({@code mode}: OBJECT_LOCK with retainDays, AUDIT_TRAIL, or INHERIT to remove it). */
    @PutMapping("/api/v1/lake/protection")
    public Map<String, Object> set(@RequestBody Change change, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = node(change.at());
        authority.require(who, "retention.manage", node);
        String m = change.mode() == null ? "" : change.mode().strip().toUpperCase();
        PgLakeProtection.Mode mode;
        switch (m) {
            case "OBJECT_LOCK", "AUDIT_TRAIL" -> mode = PgLakeProtection.Mode.valueOf(m);
            case "INHERIT" -> mode = null;
            default -> throw new SuciException(ErrorCode.BAD_REQUEST, "mode is OBJECT_LOCK, AUDIT_TRAIL or INHERIT");
        }
        if (mode == PgLakeProtection.Mode.OBJECT_LOCK && !editions.storeLock().objectLock()) {
            log.record(who, "retention.change", node + " OBJECT_LOCK", "DENIED", false);
            throw new SuciException(ErrorCode.CONFLICT, "the lake's store has no Object Lock: " + editions.storeLock().detail());
        }
        try {
            editions.protections().set(node, mode, change.retainDays(), who);
        } catch (PgLakeProtection.Refused e) {
            log.record(who, "retention.change", node + " " + m, "DENIED", false);
            throw new SuciException(e.getMessage().startsWith("there is no node") ? ErrorCode.NOT_FOUND
                    : e.getMessage().startsWith("Editions under") ? ErrorCode.CONFLICT : ErrorCode.BAD_REQUEST, e.getMessage());
        }
        log.record(who, "retention.change", node + " " + m + (change.retainDays() == null ? "" : " " + change.retainDays() + "d"), "ALLOWED",
                authority.rolesAt(who, node).contains("system-admin"));
        return view(node);
    }

    /**
     * Audits a Library's catalogue and lake. {@code files=false}: the chain only. {@code seq} and {@code hash}: a head from an earlier
     * audit, which the chain must still hold.
     */
    @GetMapping("/api/v1/lake/audit")
    public Map<String, Object> audit(@RequestParam("library") String library, @RequestParam(name = "files", defaultValue = "true") boolean files,
            @RequestParam(name = "seq", required = false) Long seq, @RequestParam(name = "hash", required = false) String hash,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        authority.require(who, "audit.read", null);
        CallNumber node = node(library);
        if (node.depth() != 1) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "name a Library (the top of a tree): " + node);
        }
        UUID id = editions.store().libraryOf(node).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "there is no Library " + node));
        if ((seq == null) != (hash == null) || (hash != null && !hash.matches("[0-9a-f]{64}"))) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "an earlier head is a seq and its 64-hex hash");
        }
        Map<String, Object> out = audit.audit(id, node.toString(), files, seq == null ? null : new LakeAudit.Head(seq, hash));
        log.record(who, "lake.audit", node + " " + out.get("verdict"), "ALLOWED", false);
        return out;
    }

    private Map<String, Object> view(CallNumber node) {
        var effective = editions.protections().at(node);
        var own = editions.protections().own(node);
        var store = editions.storeLock();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("at", node.toString());
        out.put("mode", effective.mode().name());
        out.put("retainDays", effective.retainDays());
        out.put("requiredAt", effective.requiredAt());
        out.put("own", own == null ? null : Map.of("mode", own.mode().name(), "retainDays", own.retainDays() == null ? "" : own.retainDays()));
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("objectLock", store.objectLock());
        s.put("defaultMode", store.defaultMode());
        s.put("defaultDays", store.defaultDays());
        s.put("detail", store.detail());
        out.put("store", s);
        out.put("format", editions.lake().format());
        return out;
    }

    private static CallNumber node(String at) {
        CallNumber node = RolesController.scope(at);
        if (node == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "name a node");
        }
        return node;
    }
}
