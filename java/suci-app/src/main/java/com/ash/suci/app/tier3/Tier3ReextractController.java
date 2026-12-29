// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier3;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgStacks;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/v1/llm/reextract} (Sprint 13; {@code suci-admin tier3 reextract [--under DN]}): queues {@code tier3.reextract} for the Editions at
 * or under a node that have no Tier 3 answer from the model and prompt now in use, with {@code llm.manage} there. Without {@code under}, every
 * Library the caller manages. A node the caller cannot see answers 404; one seen without llm.manage, 403. With no provider on this node, 409:
 * there is nothing to run them with. The audit names the node and how many were queued.
 */
@RestController
public class Tier3ReextractController {

    private final Tier3Runner runner;
    private final DataSource ds;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgStacks stacks;

    public Tier3ReextractController(Tier3Runner runner, DataSource ds, Authority authority, Entitlements entitlements, PgAudit audit, PgStacks stacks) {
        this.runner = runner;
        this.ds = ds;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
        this.stacks = stacks;
    }

    @PostMapping("/api/v1/llm/reextract")
    public Map<String, Object> reextract(@RequestBody(required = false) JsonNode body, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        String text = body == null || !body.path("under").isTextual() ? null : body.get("under").asText();
        List<CallNumber> nodes = new ArrayList<>();
        if (text == null || text.isBlank()) {
            for (CallNumber lib : libraries()) {
                if (authority.holds(who, LlmGateway.MANAGE, lib)) {
                    nodes.add(lib);
                }
            }
            if (nodes.isEmpty()) {
                audit.record(who, LlmGateway.REEXTRACT, null, "DENIED", false);
                throw new SuciException(ErrorCode.FORBIDDEN, "Queuing Tier 3 again needs " + LlmGateway.MANAGE + " over a Library.");
            }
        } else {
            CallNumber at;
            try {
                at = CallNumber.parse(text.strip());
            } catch (RuntimeException e) {
                throw new SuciException(ErrorCode.BAD_REQUEST, "Name a Directory node by its Call Number.");
            }
            if (!stacks.exists(at) || !authority.reachable(who, List.of(at)).contains(at)) {
                throw new SuciException(ErrorCode.NOT_FOUND, "There is no node " + at + ".");
            }
            if (!authority.holds(who, LlmGateway.MANAGE, at)) {
                audit.record(who, LlmGateway.REEXTRACT, at.toString(), "DENIED", false);
                throw new SuciException(ErrorCode.FORBIDDEN, "Queuing Tier 3 again needs " + LlmGateway.MANAGE + " over " + at + ".");
            }
            nodes.add(at);
        }
        if (runner.gateway().routes().isEmpty()) {
            audit.record(who, LlmGateway.REEXTRACT, String.join(";", nodes.stream().map(CallNumber::toString).toList()), "DENIED", false);
            throw new SuciException(ErrorCode.CONFLICT, "Tier 3 is off on this node: no language model is configured.");
        }
        int queued = 0;
        try {
            for (CallNumber n : nodes) {
                queued += Reextract3Job.queue(ds, runner.gateway(), n, who);
            }
        } catch (SQLException e) {
            audit.record(who, LlmGateway.REEXTRACT, String.join(";", nodes.stream().map(CallNumber::toString).toList()), "FAILED", false);
            throw new IllegalStateException("The Editions could not be queued: " + e.getMessage(), e);
        }
        audit.record(who, LlmGateway.REEXTRACT, String.join(";", nodes.stream().map(CallNumber::toString).toList()), "ALLOWED", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("under", nodes.stream().map(CallNumber::toString).toList());
        out.put("queued", queued);
        return out;
    }

    private List<CallNumber> libraries() {
        List<CallNumber> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT call_number FROM library_nodes WHERE node_type = 'LIBRARY' "
                + "ORDER BY call_number"); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(CallNumber.parse(rs.getString(1)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The Libraries could not be read: " + e.getMessage(), e);
        }
        return out;
    }
}
