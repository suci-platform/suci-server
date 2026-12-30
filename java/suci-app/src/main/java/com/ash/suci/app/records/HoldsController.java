// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.records;

import static com.ash.suci.app.records.RecordsHttp.call;
import static com.ash.suci.app.records.RecordsHttp.id;
import static com.ash.suci.app.records.RecordsHttp.run;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.records.holds.Matter;
import com.ash.suci.records.holds.MatterScope;
import com.ash.suci.records.holds.PgMatters;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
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
 * Legal holds over HTTP (S17 §3, §9; the server side, the console lane draws the screens). Matters are read with hold.manage or audit.read and
 * changed with hold.manage; anyone else gets the 404 of a missing matter, word for word, never a 403. Opening and adding a scope apply at
 * once; a release answers with the id of the {@code matter.release} change a second person approves at
 * {@code /api/v1/admin/changes/{id}/approve}.
 *
 * <ul>
 * <li>{@code GET /api/v1/holds}; {@code POST /api/v1/holds} {@code {"code","title","scopes":[{"kind","node"|"card"|"person"}],"custodians":[…]}}.</li>
 * <li>{@code GET /api/v1/holds/{id}}; {@code GET …/title} (hold.manage); {@code GET …/custodians}; {@code POST …/scopes} {@code {"kind",…}};
 * {@code POST …/release} {@code {"reason"}}.</li>
 * <li>{@code GET /api/v1/holds/notices}: the caller's own unacknowledged notices (a code each, never a document);
 * {@code POST /api/v1/holds/{id}/acknowledge}.</li>
 * </ul>
 */
@RestController
public class HoldsController {

    private final PgMatters matters;
    private final Entitlements entitlements;

    public HoldsController(PgMatters matters, Entitlements entitlements) {
        this.matters = matters;
        this.entitlements = entitlements;
    }

    public record Scope(String kind, String node, String card, String person) {
    }

    public record Open(String code, String title, List<Scope> scopes, List<String> custodians) {
    }

    public record Reason(String reason) {
    }

    @GetMapping("/api/v1/holds")
    public Map<String, Object> list(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        RecordsHttp.readable(call(() -> matters.mayRead(who)), PgMatters.NO_MATTER);
        return Map.of("items", call(() -> matters.matters(who)).stream().map(HoldsController::matter).toList());
    }

    @PostMapping("/api/v1/holds")
    public Map<String, Object> open(@RequestBody(required = false) Open b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (b == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A matter needs a code, a title and what it holds.");
        }
        List<MatterScope> scopes = new ArrayList<>();
        for (Scope s : b.scopes() == null ? List.<Scope>of() : b.scopes()) {
            scopes.add(parse(s));
        }
        UUID id = call(() -> matters.open(b.code(), b.title(), scopes, b.custodians() == null ? List.of() : b.custodians(), who));
        return matter(call(() -> matters.matter(id, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, PgMatters.NO_MATTER)));
    }

    @GetMapping("/api/v1/holds/notices")
    public Map<String, Object> notices(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return Map.of("items", call(() -> matters.notices(who)).stream().map(n -> Map.of("matterId", n[0], "code", n[1],
                "instruction", "Keep everything this matter holds until it is released.")).toList());
    }

    @GetMapping("/api/v1/holds/{id}")
    public Map<String, Object> one(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID m = id(id, PgMatters.NO_MATTER);
        return matter(call(() -> matters.matter(m, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, PgMatters.NO_MATTER)));
    }

    @GetMapping("/api/v1/holds/{id}/title")
    public Map<String, Object> title(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID m = id(id, PgMatters.NO_MATTER);
        return Collections.singletonMap("title", call(() -> matters.title(m, who)));
    }

    @GetMapping("/api/v1/holds/{id}/custodians")
    public Map<String, Object> custodians(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID m = id(id, PgMatters.NO_MATTER);
        return Map.of("items", call(() -> matters.custodians(m, who)).stream().map(x -> {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("person", x.principalId());
            o.put("notifiedAt", RecordsHttp.text(x.notifiedAt()));
            o.put("acknowledgedAt", RecordsHttp.text(x.acknowledgedAt()));
            return o;
        }).toList());
    }

    @PostMapping("/api/v1/holds/{id}/scopes")
    public Map<String, Object> addScope(@PathVariable("id") String id, @RequestBody(required = false) Scope b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID m = id(id, PgMatters.NO_MATTER);
        MatterScope s = parse(b);
        run(() -> matters.addScope(m, s, who));
        return matter(call(() -> matters.matter(m, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, PgMatters.NO_MATTER)));
    }

    @PostMapping("/api/v1/holds/{id}/release")
    public Map<String, Object> release(@PathVariable("id") String id, @RequestBody(required = false) Reason b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID m = id(id, PgMatters.NO_MATTER);
        return RecordsHttp.proposed(call(() -> matters.proposeRelease(m, b == null ? null : b.reason(), who)));
    }

    @PostMapping("/api/v1/holds/{id}/acknowledge")
    public Map<String, Object> acknowledge(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID m = id(id, PgMatters.NO_MATTER);
        run(() -> matters.acknowledge(m, who));
        return Map.of("matterId", m.toString(), "acknowledged", true);
    }

    // ------------------------------------------------------------------------------------------------------------------------------ helpers

    static Map<String, Object> matter(Matter m) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("matterId", m.id().toString());
        o.put("code", m.code());
        o.put("state", m.state().name());
        o.put("openedBy", m.openedBy());
        o.put("openedAt", RecordsHttp.text(m.openedAt()));
        o.put("releasedAt", RecordsHttp.text(m.releasedAt()));
        o.put("scopes", m.scopes().stream().map(HoldsController::scope).toList());
        return o;
    }

    static Map<String, Object> scope(MatterScope s) {
        Map<String, Object> o = new LinkedHashMap<>();
        switch (s) {
            case MatterScope.Node x -> {
                o.put("kind", "NODE");
                o.put("node", x.node().toString());
            }
            case MatterScope.Volume x -> {
                o.put("kind", "VOLUME");
                o.put("node", x.volume().toString());
            }
            case MatterScope.Card x -> {
                o.put("kind", "CARD");
                o.put("card", x.cardId().toString());
            }
            case MatterScope.Custodian x -> {
                o.put("kind", "CUSTODIAN");
                o.put("person", x.principalId());
            }
        }
        return o;
    }

    static MatterScope parse(Scope s) {
        if (s == null || s.kind() == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A scope is NODE, VOLUME, CARD or CUSTODIAN, with what it names.");
        }
        return switch (s.kind().strip().toUpperCase(Locale.ROOT)) {
            case "NODE" -> new MatterScope.Node(RecordsHttp.node(s.node(), PgMatters.NO_NODE));
            case "VOLUME" -> new MatterScope.Volume(RecordsHttp.node(s.node(), PgMatters.NO_NODE));
            case "CARD" -> new MatterScope.Card(id(s.card(), "There is no such Edition."));
            case "CUSTODIAN" -> {
                if (s.person() == null || s.person().isBlank()) {
                    throw new SuciException(ErrorCode.BAD_REQUEST, "A custodian scope names a person.");
                }
                yield new MatterScope.Custodian(s.person().strip());
            }
            default -> throw new SuciException(ErrorCode.BAD_REQUEST, "A scope is NODE, VOLUME, CARD or CUSTODIAN, with what it names.");
        };
    }
}
