// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.records;

import static com.ash.suci.app.records.RecordsHttp.call;
import static com.ash.suci.app.records.RecordsHttp.id;
import static com.ash.suci.app.records.RecordsHttp.run;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.records.certificates.Certificate;
import com.ash.suci.records.certificates.PgCertificates;
import com.ash.suci.records.disposition.Decision;
import com.ash.suci.records.disposition.DispositionItem;
import com.ash.suci.records.disposition.DispositionState;
import com.ash.suci.records.disposition.PgDisposition;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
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
 * Disposition and certificates of destruction over HTTP (S17 §4, §5, §9). Items are read with retention.manage, audit.read, keys.manage or
 * disposition.decide; certificates with retention.manage or audit.read. Anyone else gets the 404 of a missing item or certificate, never a
 * 403. Three different people: one decides here, a second approves the {@code disposition.approve} change at
 * {@code /api/v1/admin/changes/{id}/approve}, and a key custodian who is neither destroys here. Nothing is destroyed automatically.
 *
 * <ul>
 * <li>{@code GET /api/v1/dispositions?state=…}; {@code GET /api/v1/dispositions/{id}}.</li>
 * <li>{@code POST /api/v1/dispositions/{id}/decide} {@code {"decision":"DESTROY"|"KEEP","keepUntil"?,"reason"}};
 * {@code POST …/approve} {@code {"reason"}} (proposes the approval); {@code POST …/destroy} (keys.manage).</li>
 * <li>{@code GET /api/v1/certificates/{id}}: what it certifies, its signed body, the signature and the signing key's public halves, so it
 * can be checked offline ({@code suci-admin certificate verify}).</li>
 * </ul>
 */
@RestController
public class DispositionController {

    private final PgDisposition disposition;
    private final PgCertificates certificates;
    private final Entitlements entitlements;

    public DispositionController(PgDisposition disposition, PgCertificates certificates, Entitlements entitlements) {
        this.disposition = disposition;
        this.certificates = certificates;
        this.entitlements = entitlements;
    }

    public record Decide(String decision, String keepUntil, String reason) {
    }

    public record Reason(String reason) {
    }

    @GetMapping("/api/v1/dispositions")
    public Map<String, Object> list(@RequestParam(name = "state", required = false) String state, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        RecordsHttp.readable(call(() -> disposition.mayRead(who)), PgDisposition.NO_ITEM);
        DispositionState s;
        try {
            s = state == null || state.isBlank() ? null : DispositionState.valueOf(state.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A state is DUE, HELD, APPROVED, KEPT, DESTROYED or FAILED.");
        }
        return Map.of("items", call(() -> disposition.items(s, who)).stream().map(DispositionController::item).toList());
    }

    @GetMapping("/api/v1/dispositions/{id}")
    public Map<String, Object> one(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID item = id(id, PgDisposition.NO_ITEM);
        return item(call(() -> disposition.item(item, who)));
    }

    @PostMapping("/api/v1/dispositions/{id}/decide")
    public Map<String, Object> decide(@PathVariable("id") String id, @RequestBody(required = false) Decide b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID item = id(id, PgDisposition.NO_ITEM);
        if (b == null || b.decision() == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A decision is DESTROY or KEEP, with one sentence why.");
        }
        Decision d;
        try {
            d = Decision.valueOf(b.decision().strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A decision is DESTROY or KEEP, with one sentence why.");
        }
        run(() -> disposition.decide(item, d, RecordsHttp.day(b.keepUntil(), "The next review"), b.reason(), who));
        return item(call(() -> disposition.item(item, who)));
    }

    @PostMapping("/api/v1/dispositions/{id}/approve")
    public Map<String, Object> approve(@PathVariable("id") String id, @RequestBody(required = false) Reason b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID item = id(id, PgDisposition.NO_ITEM);
        return RecordsHttp.proposed(call(() -> disposition.proposeApproval(item, b == null ? null : b.reason(), who)));
    }

    @PostMapping("/api/v1/dispositions/{id}/destroy")
    public Map<String, Object> destroy(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID item = id(id, PgDisposition.NO_ITEM);
        UUID certificate = call(() -> disposition.destroy(item, who));
        return Map.of("itemId", item.toString(), "state", "DESTROYED", "certificateId", certificate.toString());
    }

    @GetMapping("/api/v1/certificates/{id}")
    public Map<String, Object> certificate(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID c = id(id, PgCertificates.NO_CERTIFICATE);
        Certificate cert = call(() -> certificates.read(c, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, PgCertificates.NO_CERTIFICATE));
        PgCertificates.Signed signed = call(() -> certificates.signed(c, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, PgCertificates.NO_CERTIFICATE));
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("certificateId", cert.id().toString());
        o.put("cardId", cert.cardId().toString());
        o.put("callNumber", cert.callNumber().toString());
        o.put("edition", cert.edition());
        o.put("keyId", cert.keyId());
        o.put("keyWipedAt", RecordsHttp.text(cert.keyWipedAt()));
        o.put("basis", cert.basis());
        o.put("detail", cert.detail());
        o.put("decidedBy", cert.decidedBy());
        o.put("approvedBy", cert.approvedBy());
        o.put("destroyedBy", cert.destroyedBy());
        o.put("removed", cert.removed());
        o.put("at", RecordsHttp.text(cert.at()));
        o.put("body", new String(signed.body(), StandardCharsets.UTF_8));
        o.put("signature", Base64.getEncoder().encodeToString(signed.signature()));
        o.put("signingKeyId", signed.signingKeyId());
        o.put("mlDsaPublic", Base64.getEncoder().encodeToString(signed.mlDsaPublic()));
        o.put("ed25519Public", Base64.getEncoder().encodeToString(signed.ed25519Public()));
        o.put("verified", certificates.verify(signed.body(), signed.signature(), signed.mlDsaPublic(), signed.ed25519Public()));
        return o;
    }

    static Map<String, Object> item(DispositionItem i) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("itemId", i.id().toString());
        o.put("cardId", i.cardId().toString());
        o.put("scheduleId", i.scheduleId().toString());
        o.put("scheduleVersion", i.scheduleVersion());
        o.put("dueOn", i.dueOn().toString());
        o.put("state", i.state().name());
        o.put("decision", i.decision() == null ? null : i.decision().name());
        o.put("keepUntil", RecordsHttp.text(i.keepUntil()));
        o.put("decidedBy", i.seats().proposer());
        o.put("approvedBy", i.seats().approver());
        o.put("destroyedBy", i.seats().executor());
        o.put("certificateId", RecordsHttp.text(i.certificateId()));
        return o;
    }
}
