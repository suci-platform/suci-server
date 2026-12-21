// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.changes.AdminChangesController;
import com.ash.suci.app.dock.DockService;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgReindex;
import com.ash.suci.persistence.PgStacks;
import com.ash.suci.persistence.SearchSwitch;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Whether a part of the Library is searchable at all (Sprint 11), e.g. never a Wing that holds inside information.
 * <ul>
 * <li>{@code GET /api/v1/search/indexing?node=}: whether documents at the node are indexed (search.manage there).</li>
 * <li>{@code PUT /api/v1/search/indexing} {@code {"node", "indexed", "reason"}}: {@code indexed: false} applies at once and deletes the
 * passages there (200); {@code true} is a maker-checker change a second person approves (202).</li>
 * <li>{@code POST /api/v1/search/reindex} {@code {"node", "reason"}}: the Editions there are indexed again in the background (202), e.g. after
 * the default language changed.</li>
 * </ul>
 * A node the caller cannot see answers 404.
 */
@RestController
public class SearchIndexingController {

    private final DataSource ds;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgAdminChanges changes;
    private final PgStacks stacks;
    private final DockService dock;

    public SearchIndexingController(DataSource ds, Authority authority, Entitlements entitlements, PgAudit audit, PgAdminChanges changes, PgStacks stacks,
            DockService dock) {
        this.dock = dock;
        this.ds = ds;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
        this.changes = changes;
        this.stacks = stacks;
    }

    /** @param indexed false to turn search off at the node  @param reason why, for the approver or the record */
    public record Request(String node, Boolean indexed, String reason) {
    }

    @GetMapping("/api/v1/search/indexing")
    public Map<String, Object> indexing(@RequestParam("node") String node, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        CallNumber at = managed(entitlements.requireUser(p), node);
        Optional<CallNumber> off = Jdbc.tx(ds, c -> SearchSwitch.offAt(c, at));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("node", at.toString());
        out.put("indexed", off.isEmpty());
        out.put("offHere", off.isPresent() && off.get().equals(at));      // false with indexed false: turned off higher up, which is not named
        return out;
    }

    @PutMapping("/api/v1/search/indexing")
    public ResponseEntity<Map<String, Object>> set(@RequestBody Request r, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (r.indexed() == null || r.reason() == null || r.reason().isBlank()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "The request gives node, indexed (true or false) and a reason.");
        }
        CallNumber at = managed(who, r.node());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("node", at.toString());
        if (r.indexed()) {
            UUID id = AdminChangesController.call(() -> changes.propose(SearchOnChange.KIND, SearchOnChange.payload(at), r.reason(), who));
            out.put("changeId", id);
            out.put("kind", SearchOnChange.KIND);
            out.put("state", "PROPOSED");
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
        }
        try {
            Jdbc.tx(ds, c -> {
                SearchSwitch.off(c, at, who, r.reason().strip());
                return null;
            });
        } catch (RuntimeException e) {
            audit.record(who, "search.index.off", at.toString(), "FAILED", false);
            throw e;
        }
        audit.record(who, "search.index.off", at.toString(), "ALLOWED", false);
        out.put("indexed", false);
        out.put("state", "APPLIED");
        return ResponseEntity.ok(out);
    }

    /** @param reason why, for the record */
    public record Reindex(String node, String reason) {
    }

    /** How many Editions were queued is not said: some may be ones the caller cannot see. */
    @PostMapping("/api/v1/search/reindex")
    public ResponseEntity<Map<String, Object>> reindex(@RequestBody Reindex r, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (r.reason() == null || r.reason().isBlank()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "The request gives node and a reason.");
        }
        CallNumber at = managed(who, r.node());
        if (Jdbc.tx(ds, c -> SearchSwitch.offAt(c, at)).isPresent()) {
            throw new SuciException(ErrorCode.CONFLICT, "Search is turned off at " + at + ", so nothing there is indexed.");
        }
        try {
            Jdbc.tx(ds, c -> PgReindex.request(c, at, who, r.reason().strip()));
        } catch (RuntimeException e) {
            audit.record(who, "search.reindex", at.toString(), "FAILED", false);
            throw e;
        }
        audit.record(who, "search.reindex", at.toString(), "ALLOWED", false);
        dock.wake();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("node", at.toString());
        out.put("state", "QUEUED");
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    /** The node, if the caller sees it and may manage search there. */
    private CallNumber managed(String who, String node) {
        CallNumber at;
        try {
            at = CallNumber.parse(node);
        } catch (RuntimeException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "The node is given as a Call Number.");
        }
        if (!stacks.exists(at) || !authority.reachable(who, List.of(at)).contains(at)) {
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no node " + at + ".");
        }
        if (!authority.holds(who, SearchOnChange.MANAGE, at)) {
            audit.record(who, "search.manage", at.toString(), "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "Managing what is indexed needs " + SearchOnChange.MANAGE + " over " + at + ".");
        }
        return at;
    }
}
