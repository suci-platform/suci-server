// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier3;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.changes.AdminChangesController;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.llm.Gateway;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.change.Payloads;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.llm.store.LlmBudgets;
import com.ash.suci.llm.store.LlmPolicies;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgStacks;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tier 3's doors (Sprint 10).
 * <ul>
 * <li>{@code POST /api/v1/editions/{id}/extract3}: runs Tier 3 on one Edition now, with llm.use over its Volume. An Edition the caller cannot
 * read answers 404 as if it did not exist; a readable one without llm.use, 403; Tier 3 off there, 409; a budget spent, 429 with
 * Retry-After and {@code retryAt}; a provider failing, 503.</li>
 * <li>{@code GET /api/v1/llm/policy?node=}: the policy in force at a node (llm.use or llm.manage there).</li>
 * <li>{@code PUT /api/v1/llm/policies}: sets a node's policy (llm.manage). Narrowing applies at once (200); widening is a maker-checker
 * change (202) that a second person approves.</li>
 * <li>{@code PUT /api/v1/llm/budgets}: proposes a node's budget for a period, or its removal (llm.manage; always 202).</li>
 * <li>{@code GET /api/v1/llm/budgets?node=}: the budgets covering a node and what they have used (llm.manage).</li>
 * </ul>
 * A node the caller cannot see answers 404 in every case. The audit log names the Edition or node and the outcome, never a passage.
 */
@RestController
public class Tier3Controller {

    private final Tier3Runner runner;
    private final Gateway gateway;
    private final EditionService editions;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgAdminChanges changes;
    private final PgStacks stacks;

    public Tier3Controller(Tier3Runner runner, EditionService editions, Authority authority, Entitlements entitlements, PgAudit audit,
            PgAdminChanges changes, PgStacks stacks) {
        this.runner = runner;
        this.gateway = runner.gateway();
        this.editions = editions;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
        this.changes = changes;
        this.stacks = stacks;
    }

    @PostMapping("/api/v1/editions/{card}/extract3")
    public ResponseEntity<?> extract3(@PathVariable("card") String cardId, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        PgEditions.Card card = visible(who, cardId);
        if (!authority.holds(who, LlmGateway.USE, card.volume())) {
            audit.record(who, "llm.extract3", card.editionDn(), "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "Running Tier 3 needs " + LlmGateway.USE + " over " + card.volume() + ".");
        }
        if (!runner.enabledFor(card)) {
            audit.record(who, "llm.extract3", card.editionDn(), "DENIED", false);
            throw new SuciException(ErrorCode.CONFLICT, "Tier 3 is off for this Edition's subtree.");
        }
        EditionService.Opened opened;
        try {
            opened = editions.open(card);
        } catch (SuciException e) {
            audit.record(who, "llm.extract3", card.editionDn(), "FAILED", false);
            throw e;
        }
        Tier3Runner.Outcome o = runner.run(card, opened, who);
        switch (o.status()) {
            case POLICY -> {
                audit.record(who, "llm.extract3", card.editionDn(), "DENIED", false);
                throw new SuciException(ErrorCode.CONFLICT, o.reason() == null ? "Tier 3 is off for this Edition's subtree." : o.reason());
            }
            case OVER_BUDGET -> {
                audit.record(who, "llm.extract3", card.editionDn(), "DENIED", false);
                Instant at = o.retryAt().orElse(Instant.now().plusSeconds(60));
                long seconds = Math.max(1, Duration.between(Instant.now(), at).toSeconds() + 1);
                ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, "A language-model budget covering this Edition is spent.");
                pd.setProperty("code", ErrorCode.TOO_MANY.code());
                pd.setProperty("retryAt", at.toString());
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header(HttpHeaders.RETRY_AFTER, String.valueOf(seconds)).body(pd);
            }
            case TIMEOUT, PROVIDER_ERROR -> {
                audit.record(who, "llm.extract3", card.editionDn(), "FAILED", false);
                throw new SuciException(ErrorCode.UNAVAILABLE, "The language model did not answer; try again later.");
            }
            default -> {
            }
        }
        boolean written = false;
        if (o.results() != null) {
            try {
                Jdbc.tx(gateway.dataSource(), c -> {
                    keyActive(c, card);
                    o.results().write(c);
                    return null;
                });
                written = true;
            } catch (RuntimeException e) {
                audit.record(who, "llm.extract3", card.editionDn(), "FAILED", false);
                throw e;
            }
        }
        audit.record(who, "llm.extract3", card.editionDn(), "ALLOWED", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cardId", card.cardId());
        out.put("edition", card.editionDn());
        out.put("generation", o.generation());
        out.put("passages", o.passages());
        out.put("truncated", o.truncated());
        out.put("calls", o.calls());
        out.put("replayed", o.replayed());
        out.put("items", o.items());
        out.put("dropped", o.dropped());
        out.put("invalid", o.invalid());
        out.put("written", written);
        out.put("graph", "urn:kg:tier3/" + card.cardId());
        if (o.reason() != null) {
            out.put("note", o.reason());
        }
        return ResponseEntity.ok(out);
    }

    /** A shredded Edition gets nothing written, even if it was shredded while its calls ran. */
    private static void keyActive(Connection c, PgEditions.Card card) throws SQLException {
        if (card.keyId() == null) {
            return;
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT state FROM edition_keys WHERE key_id = ? FOR SHARE")) {
            ps.setString(1, card.keyId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !"ACTIVE".equals(rs.getString(1))) {
                    throw new SuciException(ErrorCode.GONE, card.editionDn() + " was crypto-shredded while Tier 3 ran, so nothing was kept.");
                }
            }
        }
    }

    @GetMapping("/api/v1/llm/policy")
    public Map<String, Object> policy(@RequestParam("node") String node, @RequestParam(name = "purpose", required = false) String purpose,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber at = node(node);
        LlmGateway.Purpose of = purpose(purpose);
        seen(who, at);
        if (!authority.holds(who, LlmGateway.USE, at) && !authority.holds(who, LlmGateway.MANAGE, at)) {
            throw new SuciException(ErrorCode.FORBIDDEN, "Reading the Tier 3 policy needs " + LlmGateway.USE + " or " + LlmGateway.MANAGE + " over " + at + ".");
        }
        LlmPolicies.Effective e = gateway.policies().effective(at, of);
        Map<String, Object> out = view(e.policy());
        out.put("node", at.toString());
        out.put("purpose", of.name());
        out.put("decidedAt", e.from().orElse(null));
        out.put("lockedAt", e.lockedAt().orElse(null));
        out.put("providers", gateway.settings().within(e.policy().maxResidency()).stream().map(x -> x.name() + " (" + x.residency().wire() + ")").toList());
        return out;
    }

    @PutMapping("/api/v1/llm/policies")
    public ResponseEntity<Map<String, Object>> setPolicy(@RequestBody JsonNode body, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        ObjectNode payload = object(body);
        String reason = take(payload, "reason");
        Payloads.PolicySet set = Payloads.policy(payload.toString());
        seen(who, set.node());
        if (!authority.holds(who, LlmGateway.MANAGE, set.node())) {
            audit.record(who, "llm.policy.set", set.node().toString(), "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "Setting a Tier 3 policy needs " + LlmGateway.MANAGE + " over " + set.node() + ".");
        }
        boolean widens = Jdbc.tx(gateway.dataSource(), c -> LlmPolicies.widens(LlmPolicies.effective(c, set.node(), set.purpose()),
                LlmPolicies.own(c, set.node(), false, set.purpose()), set.policy()));
        if (widens) {
            return proposed(LlmGateway.POLICY_SET, set.json(), reason, who);
        }
        try {
            Jdbc.tx(gateway.dataSource(), c -> {
                LlmPolicies.set(c, set.node(), set.policy(), who, null, set.purpose());
                return null;
            });
        } catch (IllegalStateException e) {
            audit.record(who, "llm.policy.set", set.node().toString(), "DENIED", false);
            throw new SuciException(ErrorCode.CONFLICT, e.getMessage());
        }
        audit.record(who, "llm.policy.set", set.node().toString(), "ALLOWED", false);
        Map<String, Object> out = view(set.policy());
        out.put("node", set.node().toString());
        out.put("purpose", set.purpose().name());
        out.put("state", "APPLIED");
        out.put("note", "narrowing applies at once");
        return ResponseEntity.ok(out);
    }

    @PutMapping("/api/v1/llm/budgets")
    public ResponseEntity<Map<String, Object>> setBudget(@RequestBody JsonNode body, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        ObjectNode payload = object(body);
        String reason = take(payload, "reason");
        Payloads.BudgetSet set = Payloads.budget(payload.toString());
        if (set.node() != null) {
            seen(who, set.node());
        }
        // no node: the Librarian's installation budget (S14), proposed by someone holding llm.manage over the whole installation (the store checks)
        return proposed(LlmGateway.BUDGET_SET, set.json(), reason, who);
    }

    @GetMapping("/api/v1/llm/budgets")
    public Map<String, Object> budgets(@RequestParam("node") String node, @RequestParam(name = "purpose", required = false) String purpose,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber at = node(node);
        LlmGateway.Purpose of = purpose(purpose);
        seen(who, at);
        authority.require(who, LlmGateway.MANAGE, at);
        List<Map<String, Object>> rows = Jdbc.tx(gateway.dataSource(), c -> {
            List<Map<String, Object>> out = new ArrayList<>();
            for (LlmBudgets.Budget b : LlmBudgets.covering(c, at, of)) {
                CallNumber where = callNumber(b.node());
                if (where != null && !authority.reachable(who, List.of(where)).contains(where)) {
                    continue;                                 // a budget set at a node the caller cannot see is neither shown nor counted
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("budgetId", b.budgetId());
                m.put("node", where == null ? null : where.toString());
                m.put("period", b.period());
                m.put("maxTokens", b.maxTokens());
                m.put("maxCost", b.maxCost());
                m.put("currency", b.currency());
                Optional<Object[]> u = LlmBudgets.usage(c, b.budgetId());
                m.put("usedTokens", u.map(x -> x[0]).orElse(0L));
                m.put("reservedTokens", u.map(x -> x[1]).orElse(0L));
                m.put("usedCost", u.map(x -> x[2]).orElse(null));
                m.put("resetsAt", u.map(x -> x[4].toString()).orElse(null));
                out.add(m);
            }
            return out;
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("node", at.toString());
        out.put("purpose", of.name());
        out.put("budgets", rows);
        return out;
    }

    private ResponseEntity<Map<String, Object>> proposed(String kind, String payload, String reason, String who) {
        UUID id = AdminChangesController.call(() -> changes.propose(kind, payload, reason, who));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changeId", id);
        out.put("kind", kind);
        out.put("state", "PROPOSED");
        out.put("note", "a second person holding change.approve over the node approves it");
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    /** The card if this person may read the Edition: unknown and hidden Editions look the same. */
    private PgEditions.Card visible(String who, String cardId) {
        UUID id;
        try {
            id = UUID.fromString(cardId);
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no such Edition.");
        }
        PgEditions.Card card = editions.card(id).orElse(null);
        boolean reads = card != null && authority.holds(who, "content.read", card.volume())
                && (editions.readerSees(card.cardId()) || authority.holds(who, "content.curate", card.volume()));
        if (!reads) {
            if (card != null) {
                audit.record(who, "llm.extract3", card.editionDn(), "DENIED", false);
            }
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no such Edition.");
        }
        return card;
    }

    /** A node that exists and that the caller may see; otherwise the same 404 either way. */
    private void seen(String who, CallNumber node) {
        boolean exists = stacks.exists(node);
        boolean reached = authority.reachable(who, List.of(node)).contains(node);
        if (!exists || !reached) {
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no node " + node + ".");
        }
    }

    /** EXTRACT (Tier 3) when absent, or ANSWER (the Librarian, S14). */
    private static LlmGateway.Purpose purpose(String text) {
        if (text == null || text.isBlank() || text.strip().equals("EXTRACT")) {
            return LlmGateway.Purpose.EXTRACT;
        }
        if (text.strip().equals("ANSWER")) {
            return LlmGateway.Purpose.ANSWER;
        }
        throw new SuciException(ErrorCode.BAD_REQUEST, "purpose is EXTRACT or ANSWER.");
    }

    private static CallNumber callNumber(String text) {
        try {
            return text == null || text.isEmpty() ? null : CallNumber.parse(text);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Map<String, Object> view(LlmPolicies.Policy p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", p.enabled());
        m.put("maxResidency", p.maxResidency().wire());
        m.put("locked", p.locked());
        m.put("queueAfterPublish", p.queueAfterPublish());
        return m;
    }

    private static ObjectNode object(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "The request body is a JSON object.");
        }
        return ((ObjectNode) body).deepCopy();
    }

    private static String take(ObjectNode n, String field) {
        JsonNode v = n.remove(field);
        return v != null && v.isTextual() ? v.asText() : null;
    }

    private static CallNumber node(String text) {
        try {
            if (text != null && !text.isBlank()) {
                return CallNumber.parse(text.strip());
            }
        } catch (RuntimeException e) {
            // the same sentence as no node at all
        }
        throw new SuciException(ErrorCode.BAD_REQUEST, "Name a Directory node by its Call Number.");
    }
}
