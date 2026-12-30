// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.walls;

import static com.ash.suci.app.walls.WallsController.call;
import static com.ash.suci.app.walls.WallsController.id;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.records.ReviewOutcome;
import com.ash.suci.records.walls.BreakGlass;
import com.ash.suci.records.walls.BreakGlassGrant;
import com.ash.suci.records.walls.BreakGlassMode;
import com.ash.suci.records.walls.PgBreakGlass;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Break-glass over HTTP (S17 §2, §9; the server side only). A grant is READ at one node for a time, opened by a second person; it reads
 * through the ordinary doors and never crosses a wall. A caller without the right gets the 404 of a missing grant or node, never a 403.
 *
 * <ul>
 * <li>{@code POST /api/v1/break-glass} {@code {"node","reason","mode"}}: the id of the proposed {@code breakglass.open} change (approved at
 * {@code /api/v1/admin/changes/{id}/approve} by a holder of breakglass.approve), or, in EMERGENCY mode when it is on, the open grant's id.</li>
 * <li>{@code POST /api/v1/break-glass/{id}/close}; {@code POST /api/v1/break-glass/{id}/review} {@code {"outcome","note"}}.</li>
 * <li>{@code GET /api/v1/break-glass/{id}/reads} (the Call Numbers read under it, for its reviewer); {@code GET /api/v1/break-glass/{id}/reason}
 * (a change id for its approver, a grant id for its reviewer).</li>
 * <li>{@code GET /api/v1/break-glass/unreviewed}; {@code GET /api/v1/break-glass/mine} (the console's banner).</li>
 * </ul>
 */
@RestController
public class BreakGlassController {

    private final BreakGlass breakGlass;
    private final Entitlements entitlements;

    public BreakGlassController(BreakGlass breakGlass, Entitlements entitlements) {
        this.breakGlass = breakGlass;
        this.entitlements = entitlements;
    }

    public record Request(String node, String reason, String mode) {
    }

    public record Judge(String outcome, String note) {
    }

    @PostMapping("/api/v1/break-glass")
    public Map<String, Object> request(@RequestBody(required = false) Request b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (b == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A break-glass request names a node and a reason.");
        }
        CallNumber node = WallsController.callNumber(b.node());
        BreakGlassMode mode;
        try {
            mode = b.mode() == null || b.mode().isBlank() ? BreakGlassMode.APPROVED : BreakGlassMode.valueOf(b.mode().strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "The mode is APPROVED or EMERGENCY.");
        }
        UUID id = call(() -> breakGlass.request(node, b.reason(), mode, who));
        return mode == BreakGlassMode.EMERGENCY ? Map.of("grantId", id.toString(), "state", "OPEN") : WallsController.proposed(id);
    }

    @PostMapping("/api/v1/break-glass/{id}/close")
    public Map<String, Object> close(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID grant = id(id, PgBreakGlass.NO_GRANT);
        call(() -> {
            breakGlass.close(grant, who);
            return null;
        });
        return Map.of("grantId", grant.toString(), "closed", true);
    }

    @PostMapping("/api/v1/break-glass/{id}/review")
    public Map<String, Object> review(@PathVariable("id") String id, @RequestBody(required = false) Judge b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID grant = id(id, PgBreakGlass.NO_GRANT);
        ReviewOutcome o = WallsController.outcome(b == null ? null : b.outcome());
        call(() -> {
            breakGlass.review(grant, o, b.note(), who);
            return null;
        });
        return Map.of("grantId", grant.toString(), "outcome", o.name());
    }

    @GetMapping("/api/v1/break-glass/{id}/reads")
    public Map<String, Object> reads(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID grant = id(id, PgBreakGlass.NO_GRANT);
        return Map.of("items", call(() -> breakGlass.readUnder(grant, who)).stream().map(CallNumber::toString).toList());
    }

    @GetMapping("/api/v1/break-glass/{id}/reason")
    public Map<String, Object> reason(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID x = id(id, PgBreakGlass.NO_GRANT);
        return java.util.Collections.singletonMap("reason", call(() -> breakGlass.reason(x, who)));
    }

    @GetMapping("/api/v1/break-glass/unreviewed")
    public Map<String, Object> unreviewed(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return Map.of("items", call(() -> breakGlass.unreviewed(who)).stream().map(BreakGlassController::grant).toList());
    }

    @GetMapping("/api/v1/break-glass/mine")
    public Map<String, Object> mine(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return Map.of("items", call(() -> breakGlass.mine(who)).stream().map(BreakGlassController::grant).toList());
    }

    static Map<String, Object> grant(BreakGlassGrant g) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("grantId", g.id().toString());
        m.put("person", g.principalId());
        m.put("node", g.node().toString());
        m.put("mode", g.mode().name());
        m.put("openedAt", g.openedAt().toString());
        m.put("expiresAt", g.expiresAt().toString());
        m.put("ends", g.ends().toString());
        m.put("closedBy", g.closedBy());
        m.put("reviewedBy", g.reviewedBy());
        m.put("outcome", g.outcome() == null ? null : g.outcome().name());
        return m;
    }
}
