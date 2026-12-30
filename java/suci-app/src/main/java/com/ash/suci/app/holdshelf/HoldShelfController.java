// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.holdshelf;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.RolesController;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.dock.DockService;
import com.ash.suci.app.dock.Gate;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgHoldShelf;
import com.ash.suci.persistence.PgPeople;
import com.ash.suci.persistence.PgStacks;
import com.ash.suci.records.workflow.PgWorkflows;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Hold Shelf (Sprint 8): Editions the Dock's SHACL gate refused, with the report that says why. Reviewing (the list, a hold, validating
 * it again) needs holdshelf.review at the Edition's Volume; releasing it to readers or withdrawing it needs holdshelf.release there, and
 * the person releasing must not be the one who acquired it (four eyes: an agent and its sponsor count as one person). A hold the caller may not review answers 404, as a node they cannot
 * see does, so its existence does not leak; lists and counts include only holds the caller may review. Every change, and every refusal, is
 * audited ALLOWED, DENIED or FAILED. A resolved hold is evidence and still answers, with nothing left to do.
 */
@RestController
public class HoldShelfController {

    static final String REVIEW = "holdshelf.review", RELEASE = "holdshelf.release";
    /** hold_shelf.reason of an Edition waiting for its review workflow. */
    static final String REVIEW_HOLD = "REVIEW";
    /** What releasing or revalidating a REVIEW hold answers: only its workflow releases it (S17 §7). */
    static final String WAITS_FOR_REVIEW = "this Edition waits for its review workflow.";
    /** The shortest reason a release or a withdrawal may give. */
    static final int MIN_REASON = 10;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PgHoldShelf shelf;
    private final DockService dock;
    private final EditionService editions;
    private final PgStacks stacks;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgPeople people;
    private final PgWorkflows workflows;

    public HoldShelfController(PgHoldShelf shelf, DockService dock, EditionService editions, PgStacks stacks, Authority authority,
            Entitlements entitlements, PgAudit audit, PgPeople people, PgWorkflows workflows) {
        this.shelf = shelf;
        this.dock = dock;
        this.editions = editions;
        this.stacks = stacks;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
        this.people = people;
        this.workflows = workflows;
    }

    /** The open holds at or under a node that the caller may review, newest first. */
    @GetMapping("/api/v1/holdshelf")
    public Map<String, Object> list(@RequestParam(name = "under", required = false) String under, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = RolesController.scope(under);
        if (node == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "give under as a Call Number.");
        }
        if (!visible(who, node)) {
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no node " + node);
        }
        List<Map<String, Object>> holds = new ArrayList<>();
        for (PgHoldShelf.Hold h : shelf.open(node)) {
            if (authority.holds(who, REVIEW, h.volume())) {                 // a count never includes a hold the caller may not review
                Map<String, Object> m = item(h);
                run(m, h, who);
                holds.add(m);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("under", node.toString());
        out.put("holds", holds);
        out.put("count", holds.size());
        out.put("you", Map.of("revalidate", authority.holds(who, REVIEW, node), "release", authority.holds(who, RELEASE, node)));
        return out;
    }

    /**
     * One hold: its report, the bindings it was validated against, and how it was resolved (if it was). The report quotes the held Edition's
     * content, which no reader may see, so reading it is audited as reading the Edition would be.
     */
    @GetMapping("/api/v1/holdshelf/{holdId}")
    public Map<String, Object> one(@PathVariable("holdId") String holdId, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        PgHoldShelf.Hold h = reviewable(who, holdId, null);
        Map<String, Object> out = full(h, who);
        audit.record(who, "holdshelf.read", h.editionDn() + " (hold " + h.holdId() + ")" + (h.reportTtl() == null ? "" : ": report read"), "ALLOWED",
                false);
        return out;
    }

    /** Validates the Edition again against the bindings in force now: a pass resolves the hold REVALIDATED and the Dock goes on. */
    @PostMapping("/api/v1/holdshelf/{holdId}/revalidate")
    public Map<String, Object> revalidate(@PathVariable("holdId") String holdId, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        String action = "holdshelf.revalidate";
        PgHoldShelf.Hold h = reviewable(who, holdId, action);
        String target = h.editionDn() + " (hold " + h.holdId() + ")";
        refuseReview(who, action, target, h);
        stillOpen(who, action, target, h);
        Gate gate = dock.gate();
        Gate.Checked k;
        try {
            PgEditions.Card card = editions.card(h.cardId()).orElseThrow();
            k = gate.check(card, gate.resolve(h.volume(), null));
            if (k.passed() && !shelf.revalidated(h.holdId(), who, Gate.validateDetail(k))) {
                audit.record(who, action, target + ": resolved already", "FAILED", false);
                throw new SuciException(ErrorCode.CONFLICT, "the hold was resolved already.");
            }
        } catch (SuciException e) {
            throw e;
        } catch (RuntimeException e) {
            audit.record(who, action, target + ": " + e.getClass().getSimpleName(), "FAILED", false);
            throw e;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("holdId", h.holdId());
        if (k.passed()) {
            dock.wake();
            audit.record(who, action, target + ": passed", "ALLOWED", false);
            out.put("resolution", "REVALIDATED");
            out.put("you", you(false, false));
        } else {
            audit.record(who, action, target + ": still fails (" + k.failure() + ", " + k.result().violations() + ")", "ALLOWED", false);
            out.put("resolution", null);
            out.put("reason", k.failure());
            out.put("violations", k.result().violations());
            out.put("reportSha256", k.result().reportSha256());
            out.put("bindings", k.bindings().stream().map(b -> binding(b.ontologyIri(), b.versionIri(), b.version())).toList());
            out.put("you", you(true, mayRelease(who, h)));
        }
        return out;
    }

    public record Reason(String reason) {
    }

    /** Releases the Edition to readers as it is: holdshelf.release, a reason, and someone other than its acquirer. */
    @PostMapping("/api/v1/holdshelf/{holdId}/release")
    public Map<String, Object> release(@PathVariable("holdId") String holdId, @RequestBody(required = false) Reason body,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return resolve(p, holdId, body, "holdshelf.release", "RELEASED");
    }

    /** Withdraws the Edition: it is never shown. */
    @PostMapping("/api/v1/holdshelf/{holdId}/withdraw")
    public Map<String, Object> withdraw(@PathVariable("holdId") String holdId, @RequestBody(required = false) Reason body,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return resolve(p, holdId, body, "holdshelf.withdraw", "WITHDRAWN");
    }

    private Map<String, Object> resolve(Principal p, String holdId, Reason body, String action, String resolution) {
        String who = entitlements.requireUser(p);
        PgHoldShelf.Hold h = find(holdId).filter(x -> authority.holds(who, REVIEW, x.volume()) || authority.holds(who, RELEASE, x.volume()))
                .orElseGet(() -> {
                    audit.record(who, action, "hold " + holdId, "DENIED", false);
                    throw new SuciException(ErrorCode.NOT_FOUND, "there is no hold " + holdId + ".");
                });
        String target = h.editionDn() + " (hold " + h.holdId() + ")";
        if (!authority.holds(who, RELEASE, h.volume())) {
            audit.record(who, action, target, "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "this needs " + RELEASE + " over " + h.volume() + ".");
        }
        if (resolution.equals("RELEASED")) {
            refuseReview(who, action, target, h);
        }
        if (resolution.equals("RELEASED") && samePerson(who, h)) {
            audit.record(who, action, target + ": the acquirer may not release their own Edition", "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "the person who acquired an Edition may not release it; another curator must.");
        }
        String reason = body == null || body.reason() == null ? "" : body.reason().strip();
        if (reason.length() < MIN_REASON) {
            audit.record(who, action, target + ": no reason given", "FAILED", false);
            throw new SuciException(ErrorCode.BAD_REQUEST, "give a reason of at least " + MIN_REASON + " characters.");
        }
        stillOpen(who, action, target, h);
        boolean done;
        try {
            done = resolution.equals("RELEASED") ? shelf.released(h.holdId(), who, reason)
                    : shelf.withdrawn(h.holdId(), who, reason, c -> workflows.withdrawn(c, h.cardId(), who));
        } catch (RuntimeException e) {
            audit.record(who, action, target + ": " + e.getClass().getSimpleName(), "FAILED", false);
            throw e;
        }
        if (!done) {
            audit.record(who, action, target + ": resolved already", "FAILED", false);
            throw new SuciException(ErrorCode.CONFLICT, "the hold was resolved already.");
        }
        if (resolution.equals("RELEASED")) {
            dock.wake();
        }
        audit.record(who, action, target + ": " + reason, "ALLOWED", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("holdId", h.holdId());
        out.put("resolution", resolution);
        out.put("you", you(false, false));
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------------------ helpers

    /** The hold, if the caller may review it; otherwise 404 (audited DENIED when {@code action} is a change). */
    private PgHoldShelf.Hold reviewable(String who, String holdId, String action) {
        return find(holdId).filter(h -> authority.holds(who, REVIEW, h.volume())).orElseGet(() -> {
            if (action != null) {
                audit.record(who, action, "hold " + holdId, "DENIED", false);
            }
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no hold " + holdId + ".");
        });
    }

    private java.util.Optional<PgHoldShelf.Hold> find(String holdId) {
        UUID id;
        try {
            id = UUID.fromString(holdId);
        } catch (IllegalArgumentException e) {
            return java.util.Optional.empty();
        }
        return shelf.get(id);
    }

    private void stillOpen(String who, String action, String target, PgHoldShelf.Hold h) {
        if (!h.open()) {
            audit.record(who, action, target + ": resolved already (" + h.resolution() + ")", "FAILED", false);
            throw new SuciException(ErrorCode.CONFLICT, "the hold was resolved already (" + h.resolution() + ").");
        }
    }

    private void refuseReview(String who, String action, String target, PgHoldShelf.Hold h) {
        if (REVIEW_HOLD.equals(h.reason())) {
            audit.record(who, action, target + ": held for its review workflow", "DENIED", false);
            throw new SuciException(ErrorCode.CONFLICT, WAITS_FOR_REVIEW);
        }
    }

    private boolean mayRelease(String who, PgHoldShelf.Hold h) {
        return h.open() && !REVIEW_HOLD.equals(h.reason()) && authority.holds(who, RELEASE, h.volume()) && !samePerson(who, h);
    }

    /** Whether the caller is the Edition's acquirer, or one of them is an agent the other sponsors or issued a key to. */
    private boolean samePerson(String who, PgHoldShelf.Hold h) {
        return who.equals(h.acquiredBy()) || people.samePerson(who, h.acquiredBy());
    }

    private Map<String, Object> full(PgHoldShelf.Hold h, String who) {
        Map<String, Object> m = item(h);
        run(m, h, who);
        m.put("report", h.reportTtl());
        m.put("reportSha256", h.reportSha256());
        m.put("resolution", h.resolution());
        m.put("resolvedAt", h.resolvedAt());
        m.put("resolvedBy", h.resolvedBy());
        m.put("note", h.note());
        m.put("acquiredBy", h.acquiredBy());
        m.put("acquisitionId", h.acquisitionId());
        m.put("you", you(h.open() && !REVIEW_HOLD.equals(h.reason()) && authority.holds(who, REVIEW, h.volume()), mayRelease(who, h)));
        return m;
    }

    /** A REVIEW hold names its run to whoever sees the run. */
    private void run(Map<String, Object> m, PgHoldShelf.Hold h, String who) {
        if (REVIEW_HOLD.equals(h.reason())) {
            workflows.runOf(h.cardId(), who).ifPresent(id -> m.put("runId", id.toString()));
        }
    }

    private static Map<String, Object> item(PgHoldShelf.Hold h) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("holdId", h.holdId());
        m.put("volume", h.volume().toString());
        m.put("volumeName", h.volumeName());
        m.put("edition", h.editionDn());
        m.put("cardId", h.cardId());
        m.put("reason", h.reason());
        m.put("violations", h.violations());
        m.put("heldAt", h.heldAt());
        List<Map<String, Object>> bindings = new ArrayList<>();
        for (JsonNode b : parse(h.bindingsJson())) {
            bindings.add(binding(b.path("ontologyIri").asText(), b.path("versionIri").asText(), b.path("version").isNull() ? null : b.path("version").asText(null)));
        }
        m.put("bindings", bindings);
        return m;
    }

    private static Map<String, Object> binding(String ontologyIri, String versionIri, String version) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ontologyIri", ontologyIri);
        m.put("versionIri", versionIri);
        m.put("version", version);
        return m;
    }

    private static Map<String, Object> you(boolean revalidate, boolean release) {
        return Map.of("revalidate", revalidate, "release", release);
    }

    private static JsonNode parse(String json) {
        try {
            return JSON.readTree(json);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The node exists and the caller may see it, as browsing the Stacks decides. Both probes always run, so a missing node answers no
     * faster than a hidden one.
     */
    private boolean visible(String who, CallNumber node) {
        boolean exists = stacks.exists(node);
        boolean reached = authority.reachable(who, List.of(node)).contains(node);
        return exists && reached;
    }
}
