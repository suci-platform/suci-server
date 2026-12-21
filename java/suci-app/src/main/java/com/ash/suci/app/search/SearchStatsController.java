// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.changes.AdminChangesController;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgStacks;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/v1/search/stats} {@code {"under", "reason"}}: builds word statistics from the documents under a node and proposes them for
 * every search (202); they are used once a second person approves. Needs search.manage over the whole installation.
 */
@RestController
public class SearchStatsController {

    private final DataSource ds;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgAdminChanges changes;
    private final PgStacks stacks;

    public SearchStatsController(DataSource ds, Authority authority, Entitlements entitlements, PgAudit audit, PgAdminChanges changes, PgStacks stacks) {
        this.ds = ds;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
        this.changes = changes;
        this.stacks = stacks;
    }

    /** @param under  the documents to count words in: choose a part everyone may read, for its common words shape everyone's answers */
    public record Request(String under, String reason) {
    }

    @PostMapping("/api/v1/search/stats")
    public ResponseEntity<Map<String, Object>> build(@RequestBody Request r, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (r.reason() == null || r.reason().isBlank()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "The request gives under and a reason.");
        }
        CallNumber under;
        try {
            under = CallNumber.parse(r.under());
        } catch (RuntimeException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "The node is given as a Call Number.");
        }
        if (!authority.holds(who, SearchOnChange.MANAGE, null)) {
            audit.record(who, SearchStatsChange.KIND, under.toString(), "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "Word statistics need " + SearchOnChange.MANAGE + " over the whole installation.");
        }
        if (!stacks.exists(under) || !authority.reachable(who, List.of(under)).contains(under)) {
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no node " + under + ".");
        }
        LexStats.Built built;
        try {
            built = Jdbc.tx(ds, c -> LexStats.build(c, under, who));
        } catch (IllegalStateException e) {
            throw new SuciException(ErrorCode.CONFLICT, e.getMessage());
        }
        audit.record(who, "search.stats.build", built.version(), "ALLOWED", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changeId", AdminChangesController.call(() -> changes.propose(SearchStatsChange.KIND, SearchStatsChange.payload(built.version()), r.reason(), who)));
        out.put("kind", SearchStatsChange.KIND);
        out.put("state", "PROPOSED");
        out.put("version", built.version());
        out.put("passages", built.passages());
        out.put("words", built.terms());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }
}
