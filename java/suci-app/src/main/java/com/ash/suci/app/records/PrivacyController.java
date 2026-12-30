// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.records;

import static com.ash.suci.app.records.RecordsHttp.call;
import static com.ash.suci.app.records.RecordsHttp.id;
import static com.ash.suci.app.records.RecordsHttp.run;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.records.privacy.DsarCase;
import com.ash.suci.records.privacy.DsarCases;
import com.ash.suci.records.privacy.DsarHit;
import com.ash.suci.records.privacy.ErasedEdition;
import com.ash.suci.records.privacy.ErasureBasis;
import com.ash.suci.records.privacy.ErasureRequest;
import com.ash.suci.records.privacy.HitReview;
import com.ash.suci.records.privacy.PgDsarCases;
import com.ash.suci.records.privacy.PgErasures;
import com.ash.suci.records.privacy.ReviewTask;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * DSAR cases and erasures over HTTP (S17 §6, §9). A caller without the right gets the 404 of a missing case, hit, task or erasure, never a
 * 403. A case's page shows its state and hits, never a time taken or a count of Editions read. A hit names a place (Call Number, Edition,
 * kind, reference); where the caller's own scope reads it, {@code read} names the ordinary Edition door the words come from, which applies
 * that scope again. Nothing here returns the subject, except to the reviewer of one Edition's dsar.review task.
 *
 * <ul>
 * <li>{@code GET /api/v1/dsar/cases}; {@code POST /api/v1/dsar/cases} {@code {"names":[…],"reason"?}} (dsar.manage; a second person opens it
 * at {@code /api/v1/admin/changes/{id}/approve}); {@code GET /api/v1/dsar/cases/{id}}; {@code POST …/close}.</li>
 * <li>{@code GET /api/v1/dsar/cases/{id}/subject}: a PROPOSED case's names and reason, for a holder of change.approve who is not the
 * proposer, audited, no-store; the case opens only for an approver who read it.</li>
 * <li>{@code GET /api/v1/dsar/cases/{id}/hits} (outside the caller's scope one row per Edition and kind, no reference);
 * {@code POST /api/v1/dsar/cases/{id}/hits/{hit}/review} {@code {"review":"INCLUDED"|"EXCLUDED"}}.</li>
 * <li>{@code GET /api/v1/dsar/tasks/{task}}: a dsar.review task's Edition hits and the subject's identifiers, for its reviewer only.</li>
 * <li>{@code GET /api/v1/erasures}; {@code POST /api/v1/erasures} {@code {"basis","caseId"?,"cards":[…]}} (erasure.propose; a held
 * Edition answers 409 with the hold sentence); {@code GET /api/v1/erasures/{id}}; {@code POST …/approve} (its proposer files the
 * erasure.approve change); {@code POST …/editions/{card}/destroy} (keys.manage, a third person).</li>
 * </ul>
 */
@RestController
public class PrivacyController {

    private final PgDsarCases cases;
    private final PgErasures erasures;
    private final Entitlements entitlements;

    public PrivacyController(PgDsarCases cases, PgErasures erasures, Entitlements entitlements) {
        this.cases = cases;
        this.erasures = erasures;
        this.entitlements = entitlements;
    }

    public record Propose(List<String> names, String reason) {
    }

    public record Review(String review) {
    }

    public record Erase(String basis, String caseId, List<String> cards) {
    }

    // ------------------------------------------------------------------------------------------------------------------------ cases

    @GetMapping("/api/v1/dsar/cases")
    public Map<String, Object> list(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        RecordsHttp.readable(call(() -> cases.mayRead(who)), PgDsarCases.NO_CASE);
        return Map.of("cases", call(() -> cases.cases(who)).stream().map(PrivacyController::caseOf).toList());
    }

    @PostMapping("/api/v1/dsar/cases")
    public Map<String, Object> propose(@RequestBody(required = false) Propose b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        RecordsHttp.readable(call(() -> cases.mayRead(who)), PgDsarCases.NO_CASE);
        // the store checks the right again before it judges the names (one transaction), so a malformed body tells a stranger nothing
        DsarCases.Proposal made = call(() -> cases.propose(b == null ? null : b.names(), b == null ? null : b.reason(), who));
        return Map.of("caseId", made.caseId().toString(), "changeId", made.changeId().toString(), "state", "PROPOSED");
    }

    @GetMapping("/api/v1/dsar/cases/{id}")
    public Map<String, Object> one(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID c = id(id, PgDsarCases.NO_CASE);
        return caseOf(call(() -> cases.read(c, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, PgDsarCases.NO_CASE)));
    }

    @PostMapping("/api/v1/dsar/cases/{id}/close")
    public Map<String, Object> close(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID c = id(id, PgDsarCases.NO_CASE);
        run(() -> cases.close(c, who));
        return one(id, p);
    }

    @GetMapping("/api/v1/dsar/cases/{id}/hits")
    public Map<String, Object> hits(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID c = id(id, PgDsarCases.NO_CASE);
        return Map.of("hits", call(() -> cases.hits(c, who)).stream().map(PrivacyController::hitOf).toList());
    }

    @PostMapping("/api/v1/dsar/cases/{id}/hits/{hit}/review")
    public Map<String, Object> review(@PathVariable("id") String id, @PathVariable("hit") String hit, @RequestBody(required = false) Review b,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID c = id(id, PgDsarCases.NO_HIT);
        UUID h = id(hit, PgDsarCases.NO_HIT);
        HitReview r;
        try {
            r = b == null || b.review() == null ? null : HitReview.valueOf(b.review().strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            r = null;
        }
        // a malformed review goes to the store as none: it checks the right first, so a stranger hears the missing hit (S17 review B3p)
        HitReview decided = r;
        run(() -> cases.review(c, h, decided, who));
        return Map.of("hitId", h.toString(), "review", decided.name());
    }

    @GetMapping("/api/v1/dsar/cases/{id}/subject")
    public ResponseEntity<Map<String, Object>> subject(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID c = id(id, PgDsarCases.NO_CASE);
        DsarCases.SubjectView v = call(() -> cases.subject(c, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, PgDsarCases.NO_CASE));
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("caseId", v.caseId().toString());
        o.put("names", v.names());
        o.put("reason", v.reason());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(o);
    }

    @GetMapping("/api/v1/dsar/tasks/{task}")
    public ResponseEntity<Map<String, Object>> task(@PathVariable("task") String task, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID t = id(task, "There is no such task.");
        ReviewTask r = call(() -> cases.task(t, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "There is no such task."));
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("taskId", r.taskId().toString());
        o.put("caseId", r.caseId().toString());
        o.put("cardId", r.cardId().toString());
        o.put("callNumber", r.volume().toString());
        o.put("edition", r.edition());
        o.put("identifiers", r.identifiers());
        o.put("hits", r.hits().stream().map(PrivacyController::hitOf).toList());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(o);
    }

    // ------------------------------------------------------------------------------------------------------------------------ erasures

    @GetMapping("/api/v1/erasures")
    public Map<String, Object> erasures(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        RecordsHttp.readable(call(() -> erasures.mayRead(who)), PgErasures.NO_REQUEST);
        return Map.of("erasures", call(() -> erasures.requests(who)).stream().map(r -> erasureOf(r, null)).toList());
    }

    @PostMapping("/api/v1/erasures")
    public Map<String, Object> erase(@RequestBody(required = false) Erase b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        RecordsHttp.readable(call(() -> erasures.mayPropose(who)), PgErasures.NO_REQUEST);
        // what does not parse goes to the store as none: it checks the right first, then refuses the values in one sentence
        ErasureBasis basis;
        try {
            basis = b == null || b.basis() == null ? null : ErasureBasis.valueOf(b.basis().strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            basis = null;
        }
        UUID caseId = b == null || b.caseId() == null || b.caseId().isBlank() ? null : id(b.caseId(), PgDsarCases.NO_CASE);
        List<UUID> cards = null;
        if (b != null && b.cards() != null) {
            cards = new ArrayList<>();
            for (String card : b.cards()) {
                cards.add(id(card, PgErasures.NO_EDITION));
            }
        }
        ErasureBasis given = basis;
        List<UUID> named = cards;
        UUID made = call(() -> erasures.propose(given, caseId, named, who));
        return one(made, who);
    }

    @GetMapping("/api/v1/erasures/{id}")
    public Map<String, Object> erasure(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return one(id(id, PgErasures.NO_REQUEST), who);
    }

    @PostMapping("/api/v1/erasures/{id}/approve")
    public Map<String, Object> approve(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID r = id(id, PgErasures.NO_REQUEST);
        return RecordsHttp.proposed(call(() -> erasures.proposeApproval(r, who)));
    }

    @PostMapping("/api/v1/erasures/{id}/editions/{card}/destroy")
    public Map<String, Object> destroy(@PathVariable("id") String id, @PathVariable("card") String card, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID r = id(id, PgErasures.NO_REQUEST);
        UUID c = id(card, PgErasures.NO_REQUEST);
        UUID certificate = call(() -> erasures.destroy(r, c, who));
        return Map.of("erasureId", r.toString(), "cardId", c.toString(), "state", "DESTROYED", "certificateId", certificate.toString());
    }

    // ------------------------------------------------------------------------------------------------------------------------ shapes

    private Map<String, Object> one(UUID request, String who) {
        ErasureRequest r = call(() -> erasures.read(request, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, PgErasures.NO_REQUEST));
        return erasureOf(r, call(() -> erasures.editions(request, who)));
    }

    static Map<String, Object> caseOf(DsarCase c) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("caseId", c.id().toString());
        o.put("state", c.state().name());
        o.put("openedBy", c.openedBy());
        o.put("proposedAt", RecordsHttp.text(c.proposedAt()));
        o.put("openedAt", RecordsHttp.text(c.openedAt()));
        o.put("expiresAt", RecordsHttp.text(c.expiresAt()));
        o.put("closedAt", RecordsHttp.text(c.closedAt()));
        return o;
    }

    static Map<String, Object> hitOf(DsarHit h) {
        Map<String, Object> o = new LinkedHashMap<>();
        if (!h.readable()) {
            // outside the caller's scope: one row per Edition and kind, with no id or reference (how often and where is content)
            o.put("callNumber", RecordsHttp.text(h.volume()));
            o.put("edition", h.edition());
            o.put("kind", h.kind().name());
            o.put("review", h.review().name());
            o.put("readable", false);
            return o;
        }
        o.put("hitId", h.id().toString());
        o.put("cardId", RecordsHttp.text(h.cardId()));
        o.put("callNumber", RecordsHttp.text(h.volume()));
        o.put("edition", h.edition());
        o.put("kind", h.kind().name());
        o.put("tier", h.tier());
        o.put("ordinal", h.ordinal());
        o.put("quad", h.quad() == null ? null : Arrays.stream(h.quad()).boxed().toList());
        o.put("answerId", RecordsHttp.text(h.answerId()));
        o.put("auditId", h.auditId());
        o.put("review", h.review().name());
        o.put("readable", h.readable());
        // the words come only from the ordinary Edition read, which applies the caller's scope again
        o.put("read", h.cardId() != null ? "/api/v1/editions/" + h.cardId() + "/content" : null);
        return o;
    }

    static Map<String, Object> erasureOf(ErasureRequest r, List<ErasedEdition> editions) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("erasureId", r.id().toString());
        o.put("basis", r.basis().name());
        o.put("caseId", RecordsHttp.text(r.caseId()));
        o.put("state", r.state().name());
        o.put("proposedBy", r.seats().proposer());
        o.put("approvedBy", r.seats().approver());
        o.put("cards", r.cards().stream().map(UUID::toString).toList());
        if (editions != null) {
            o.put("editions", editions.stream().map(e -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("cardId", e.cardId().toString());
                m.put("callNumber", e.volume().toString());
                m.put("edition", e.edition());
                m.put("state", e.state());
                m.put("destroyedBy", e.destroyedBy());
                m.put("certificateId", RecordsHttp.text(e.certificateId()));
                m.put("failure", e.failure());
                return m;
            }).toList());
        }
        return o;
    }
}
