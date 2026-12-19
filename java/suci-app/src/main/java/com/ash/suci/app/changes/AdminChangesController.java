// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.changes;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAdminChanges.Viewed;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Administrative changes waiting for, or decided by, a second person (Sprint 9; the console's Admin > Approvals). A change exists for its
 * proposer and for those who could approve it; anyone else gets 404, as for a change that does not exist. Who may do what is the change
 * store's rule ({@link PgAdminChanges}); this class only speaks HTTP.
 */
@RestController
public class AdminChangesController {

    public record Decision(String note, String reason) {
    }

    private final PgAdminChanges changes;
    private final Entitlements entitlements;
    private final ObjectMapper json;

    public AdminChangesController(PgAdminChanges changes, Entitlements entitlements, ObjectMapper json) {
        this.changes = changes;
        this.entitlements = entitlements;
        this.json = json;
    }

    @GetMapping("/api/v1/admin/changes")
    public Map<String, Object> list(@RequestParam(name = "state", required = false) String state, @RequestParam(name = "kind", required = false) String kind,
            @RequestParam(name = "mine", required = false) Boolean mine, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        List<Map<String, Object>> out = call(() -> changes.list(who, blank(state), blank(kind), Boolean.TRUE.equals(mine))).stream()
                .map(v -> view(v, false)).toList();
        return Map.of("changes", out);
    }

    @GetMapping("/api/v1/admin/changes/{id}")
    public Map<String, Object> one(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID change = id(id);
        return view(changes.view(change, who).orElseThrow(() -> notFound(change)), true);
    }

    @PostMapping("/api/v1/admin/changes/{id}/approve")
    public Map<String, Object> approve(@PathVariable("id") String id, @RequestBody(required = false) Decision body,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return view(call(() -> changes.approve(id(id), who, body == null ? null : body.note(), null)), true);
    }

    @PostMapping("/api/v1/admin/changes/{id}/reject")
    public Map<String, Object> reject(@PathVariable("id") String id, @RequestBody(required = false) Decision body,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return view(call(() -> changes.reject(id(id), who, body == null ? null : body.reason(), null)), true);
    }

    @PostMapping("/api/v1/admin/changes/{id}/withdraw")
    public Map<String, Object> withdraw(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return view(call(() -> changes.withdraw(id(id), who)), true);
    }

    /** The change as the console reads it: C, and for the detail its diff; {@code you} on both. */
    private Map<String, Object> view(Viewed v, boolean detail) {
        PgAdminChanges.Change c = v.change();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("changeId", c.changeId());
        m.put("kind", c.kind());
        m.put("state", c.state());
        m.put("summary", c.summary() == null ? c.kind() : c.summary());
        m.put("proposer", c.proposer());
        m.put("subject", c.subject());
        m.put("scope", c.scope());
        m.put("proposedAt", c.proposedAt());
        m.put("expiresAt", c.expiresAt());
        m.put("reason", c.reason());
        if (c.decidedBy() != null) {
            m.put("decidedBy", c.decidedBy());
        }
        if (c.decidedAt() != null) {
            m.put("decidedAt", c.decidedAt());
        }
        if (c.decisionNote() != null) {
            m.put("decisionNote", c.decisionNote());
        }
        if (c.failure() != null) {
            m.put("failure", c.failure());
        }
        if (detail) {
            m.put("diff", diff(c.diffJson()));
        }
        m.put("you", Map.of("approve", v.you().approve(), "reject", v.you().reject(), "withdraw", v.you().withdraw()));
        return m;
    }

    private Object diff(String text) {
        if (text == null) {
            return Map.of("before", Map.of(), "after", Map.of());   // proposed before Sprint 9: nothing was recorded
        }
        try {
            return json.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a stored diff is not JSON", e);
        }
    }

    private static UUID id(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no change " + s);
        }
    }

    private static SuciException notFound(UUID id) {
        return new SuciException(ErrorCode.NOT_FOUND, "there is no change " + id);
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    /** The store's refusals as the API's error envelope; STALE keeps its word at the start of the sentence for the console. */
    public static <T> T call(Supplier<T> work) {
        try {
            return work.get();
        } catch (PgAdminChanges.Refusal e) {
            throw new SuciException(switch (e.status()) {
                case 403 -> ErrorCode.FORBIDDEN;
                case 404 -> ErrorCode.NOT_FOUND;
                case 409 -> ErrorCode.CONFLICT;
                default -> ErrorCode.BAD_REQUEST;
            }, e.getMessage());
        }
    }
}
