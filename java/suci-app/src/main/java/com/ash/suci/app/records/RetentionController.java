// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.records;

import static com.ash.suci.app.records.RecordsHttp.call;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.records.retention.DueDates;
import com.ash.suci.records.retention.PgRetention;
import com.ash.suci.records.retention.RetentionAction;
import com.ash.suci.records.retention.RetentionSchedule;
import com.ash.suci.records.retention.RetentionTrigger;
import java.time.Period;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Retention over HTTP (S17 §4, §9). Schedules and bindings are read with retention.manage or audit.read; proposing one needs retention.manage
 * (a binding, over its node) and answers with the change a second person approves. An event is recorded at once by retention.manage over the
 * Volume. Anyone else, and anyone naming a node they may not manage, gets the 404 of a missing thing, never a 403.
 *
 * <ul>
 * <li>{@code GET /api/v1/retention/schedules}; {@code POST} {@code {"schedule"?,"code","recordClass"?,"period","trigger","eventConcept"?,"action","citation","reason"}}.</li>
 * <li>{@code GET /api/v1/retention/bindings}; {@code POST} {@code {"node","schedule","reason"}}.</li>
 * <li>{@code GET /api/v1/retention/events?volume=…}; {@code POST} {@code {"volume","concept","occurredOn"}}.</li>
 * </ul>
 */
@RestController
public class RetentionController {

    private final PgRetention retention;
    private final Entitlements entitlements;

    public RetentionController(PgRetention retention, Entitlements entitlements) {
        this.retention = retention;
        this.entitlements = entitlements;
    }

    public record ScheduleBody(String schedule, String code, String recordClass, String period, String trigger, String eventConcept, String action,
            String citation, String reason) {
    }

    public record BindingBody(String node, String schedule, String reason) {
    }

    public record EventBody(String volume, String concept, String occurredOn) {
    }

    @GetMapping("/api/v1/retention/schedules")
    public Map<String, Object> schedules(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        RecordsHttp.readable(call(() -> retention.mayRead(who)), PgRetention.NO_SCHEDULE);
        return Map.of("items", call(() -> retention.schedules(who)).stream().map(RetentionController::schedule).toList());
    }

    @PostMapping("/api/v1/retention/schedules")
    public Map<String, Object> proposeSchedule(@RequestBody(required = false) ScheduleBody b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        RecordsHttp.readable(call(() -> retention.manages(who)), PgRetention.NO_SCHEDULE);      // the right before the value (B2)
        if (b == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A schedule needs a code, a period, a trigger, an action and a citation.");
        }
        RetentionSchedule s;
        try {
            Period period = DueDates.period(b.period());
            s = new RetentionSchedule(b.schedule() == null || b.schedule().isBlank() ? null : RecordsHttp.id(b.schedule(), PgRetention.NO_SCHEDULE), 0, b.code(),
                    b.recordClass(), period, RetentionTrigger.valueOf(upper(b.trigger())), b.eventConcept(), RetentionAction.valueOf(upper(b.action())), b.citation());
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, e.getMessage() != null && e.getMessage().startsWith("A ") ? e.getMessage()
                    : "A schedule's trigger is PUBLISHED, SUPERSEDED or EVENT, and its action REVIEW or DESTROY.");
        }
        return RecordsHttp.proposed(call(() -> retention.proposeSchedule(s, b.reason(), who)));
    }

    @GetMapping("/api/v1/retention/bindings")
    public Map<String, Object> bindings(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        RecordsHttp.readable(call(() -> retention.mayRead(who)), PgRetention.NO_SCHEDULE);
        return Map.of("items", call(() -> retention.bindings(who)).stream().map(x -> {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("node", x.node().toString());
            o.put("scheduleId", x.scheduleId().toString());
            o.put("setBy", x.setBy());
            o.put("since", RecordsHttp.text(x.since()));
            return o;
        }).toList());
    }

    @PostMapping("/api/v1/retention/bindings")
    public Map<String, Object> bind(@RequestBody(required = false) BindingBody b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = RecordsHttp.node(b == null ? null : b.node(), PgRetention.NO_NODE);
        UUID schedule = RecordsHttp.id(b.schedule(), PgRetention.NO_SCHEDULE);
        return RecordsHttp.proposed(call(() -> retention.proposeBinding(node, schedule, b.reason(), who)));
    }

    @GetMapping("/api/v1/retention/events")
    public Map<String, Object> events(@RequestParam(name = "volume", required = false) String volume, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber v = RecordsHttp.node(volume, PgRetention.NO_NODE);
        return Map.of("items", call(() -> retention.events(v, who)).stream().map(e -> {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("eventId", e.id().toString());
            o.put("volume", e.volume().toString());
            o.put("concept", e.eventConcept());
            o.put("occurredOn", e.occurredOn().toString());
            o.put("recordedBy", e.recordedBy());
            return o;
        }).toList());
    }

    @PostMapping("/api/v1/retention/events")
    public Map<String, Object> record(@RequestBody(required = false) EventBody b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber v = RecordsHttp.node(b == null ? null : b.volume(), PgRetention.NO_NODE);
        UUID id = call(() -> retention.recordEvent(v, b.concept(), RecordsHttp.dayOrNull(b.occurredOn()), who));
        return Map.of("eventId", id.toString());
    }

    static Map<String, Object> schedule(RetentionSchedule s) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("scheduleId", s.id().toString());
        o.put("version", s.version());
        o.put("code", s.code());
        o.put("recordClass", s.recordClassIri());
        o.put("period", s.period().toString());
        o.put("trigger", s.trigger().name());
        o.put("eventConcept", s.eventConcept());
        o.put("action", s.action().name());
        o.put("citation", s.citation());
        return o;
    }

    private static String upper(String s) {
        return s == null ? "" : s.strip().toUpperCase(Locale.ROOT);
    }
}
