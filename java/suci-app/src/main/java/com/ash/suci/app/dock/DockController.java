// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.RolesController;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.PgDock;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * The Receiving Dock's view: acquisitions and their progress. One may follow an acquisition one made, or any into a Volume where one
 * holds content.write; auditors (audit.read) see all. Others get "no such acquisition". Progress is a list of stored events, or the same
 * events live as Server-Sent Events, resumed from {@code Last-Event-ID} on any node.
 */
@RestController
public class DockController {

    private final DockService dock;
    private final EditionService editions;
    private final Authority authority;
    private final Entitlements entitlements;

    public DockController(DockService dock, EditionService editions, Authority authority, Entitlements entitlements) {
        this.dock = dock;
        this.editions = editions;
        this.authority = authority;
        this.entitlements = entitlements;
    }

    @GetMapping("/api/v1/acquisitions")
    public List<Map<String, Object>> recent(@RequestParam(name = "volume", required = false) String volume,
            @RequestParam(name = "limit", defaultValue = "50") int limit, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        int n = Math.max(1, Math.min(limit, 200));
        if (volume == null || volume.isBlank()) {
            return dock.store().recent(who, null, n).stream().map(dock::view).toList();
        }
        CallNumber at = RolesController.scope(volume);
        if (at == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "name the Volume");
        }
        if (!authority.holds(who, "content.write", at) && !authority.holds(who, "audit.read", null)) {
            throw new SuciException(ErrorCode.FORBIDDEN, "the Dock of " + at + " needs content.write there");
        }
        return dock.store().recent(null, editions.volume(at).nodeId(), n).stream().map(dock::view).toList();
    }

    @GetMapping("/api/v1/acquisitions/{id}")
    public Map<String, Object> one(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return dock.view(mine(entitlements.requireUser(p), id));
    }

    @GetMapping(path = "/api/v1/acquisitions/{id}/events", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<Map<String, Object>> events(@PathVariable("id") String id, @RequestParam(name = "after", defaultValue = "0") long after,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        PgDock.Acquisition a = mine(entitlements.requireUser(p), id);
        return dock.store().events(a.id(), after, 1000).stream().map(DockController::event).toList();
    }

    @GetMapping(path = "/api/v1/acquisitions/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable("id") String id, @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId,
            @RequestParam(name = "after", defaultValue = "0") long after, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        PgDock.Acquisition a = mine(entitlements.requireUser(p), id);
        long from = lastEventId != null && lastEventId.matches("\\d{1,18}") ? Long.parseLong(lastEventId) : after;
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(10).toMillis());
        Thread.ofVirtual().name("suci-dock-sse").start(() -> {
            long last = from;
            Instant until = Instant.now().plus(Duration.ofMinutes(10));
            try {
                while (Instant.now().isBefore(until)) {
                    boolean finished = false;
                    for (PgDock.Event e : dock.store().events(a.id(), last, 500)) {
                        emitter.send(SseEmitter.event().id(String.valueOf(e.id())).name("progress").data(DockService.parse(e.bodyJson()),
                                MediaType.APPLICATION_JSON));
                        last = e.id();
                        var body = DockService.parse(e.bodyJson());
                        finished |= !body.has("step") && ("DONE".equals(body.path("state").asText()) || "FAILED".equals(body.path("state").asText()));
                    }
                    if (finished) {
                        break;
                    }
                    Thread.sleep(250);
                }
                emitter.complete();
            } catch (IOException | IllegalStateException e) {
                emitter.completeWithError(e);            // the client went away
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                emitter.complete();
            }
        });
        return emitter;
    }

    private static Map<String, Object> event(PgDock.Event e) {
        return Map.of("id", e.id(), "at", e.at(), "body", DockService.parse(e.bodyJson()));
    }

    private PgDock.Acquisition mine(String who, String id) {
        UUID uuid;
        try {
            uuid = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no such acquisition");
        }
        PgDock.Acquisition a = dock.store().acquisition(uuid).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "there is no such acquisition"));
        if (!who.equals(a.acquiredBy()) && !authority.holds(who, "content.write", a.volume()) && !authority.holds(who, "audit.read", null)) {
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no such acquisition");
        }
        return a;
    }
}
