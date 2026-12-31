// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.walls;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.ReviewOutcome;
import com.ash.suci.records.walls.Crossing;
import com.ash.suci.records.walls.Crossings;
import com.ash.suci.records.walls.Insider;
import com.ash.suci.records.walls.PgCrossings;
import com.ash.suci.records.walls.PgWalls;
import com.ash.suci.records.walls.Wall;
import com.ash.suci.records.walls.Walls;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Information walls and their crossings over HTTP (S17 §1, §9; the server side only, the console lane draws the screens). A caller without
 * the right gets the 404 of a missing wall or crossing, word for word, never a 403. What tightens answers with the wall; what loosens answers
 * with the id of the change a second person approves at {@code /api/v1/admin/changes/{id}/approve}.
 *
 * <ul>
 * <li>{@code GET /api/v1/walls}, {@code GET /api/v1/walls/{id}}; {@code POST /api/v1/walls} {@code {"code","nodes":[…],"reason"}} opens at once
 * with no insiders.</li>
 * <li>{@code POST /api/v1/walls/{id}/close} {@code {"reason"}} (proposed).</li>
 * <li>{@code GET /api/v1/walls/{id}/insiders} (wall.manage or audit.read); {@code POST …/insiders/first} {@code {"persons","groups","reason"}}
 * (the wall.open change); {@code POST …/insiders} {@code {"person"|"group","reason"}} (proposed); {@code POST …/insiders/remove}
 * {@code {"person"|"group"}} (at once).</li>
 * <li>{@code POST /api/v1/walls/{id}/nodes} {@code {"node"}} (at once); {@code POST …/nodes/remove} {@code {"node","reason"}} (proposed).</li>
 * <li>{@code POST /api/v1/walls/{id}/crossings} {@code {"person","days","reason"}} (proposed); {@code POST /api/v1/walls/crossings/{id}/end};
 * {@code POST /api/v1/walls/crossings/{id}/review} {@code {"outcome","note"}}; {@code GET /api/v1/walls/crossings/unreviewed};
 * {@code GET /api/v1/walls/crossings/mine}; {@code GET /api/v1/walls/crossings/{id}/reason} (a change id or a crossing id).</li>
 * </ul>
 */
@RestController
public class WallsController {

    static final String NO_CROSSING = PgCrossings.NO_CROSSING;

    private final Walls walls;
    private final Crossings crossings;
    private final Entitlements entitlements;

    public WallsController(Walls walls, Crossings crossings, Entitlements entitlements) {
        this.walls = walls;
        this.crossings = crossings;
        this.entitlements = entitlements;
    }

    public record Open(String code, List<String> nodes, String reason) {
    }

    public record Reason(String reason) {
    }

    public record Insiders(List<String> persons, List<String> groups, String reason) {
    }

    public record One(String person, String group, String reason) {
    }

    public record NodeBody(String node, String reason) {
    }

    public record Cross(String person, Integer days, Integer hours, String reason) {
    }

    public record Judge(String outcome, String note) {
    }

    @GetMapping("/api/v1/walls")
    public Map<String, Object> list(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return Map.of("items", call(() -> walls.walls(who)).stream().map(WallsController::wall).toList());
    }

    @PostMapping("/api/v1/walls")
    public Map<String, Object> open(@RequestBody(required = false) Open b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (b == null || b.nodes() == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A wall needs a code, its nodes and a reason.");
        }
        List<CallNumber> nodes = b.nodes().stream().map(WallsController::callNumber).toList();
        UUID id = call(() -> walls.open(b.code(), nodes, b.reason(), who));
        return wall(call(() -> walls.wall(id, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, PgWalls.NO_WALL)));
    }

    @GetMapping("/api/v1/walls/{id}")
    public Map<String, Object> one(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID wall = id(id, PgWalls.NO_WALL);
        return wall(call(() -> walls.wall(wall, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, PgWalls.NO_WALL)));
    }

    @PostMapping("/api/v1/walls/{id}/close")
    public Map<String, Object> close(@PathVariable("id") String id, @RequestBody(required = false) Reason b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID wall = id(id, PgWalls.NO_WALL);
        return proposed(call(() -> walls.proposeClose(wall, b == null ? null : b.reason(), who)));
    }

    @GetMapping("/api/v1/walls/{id}/insiders")
    public Map<String, Object> insiders(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID wall = id(id, PgWalls.NO_WALL);
        return Map.of("items", call(() -> walls.insiders(wall, who)).stream().map(i -> {
            Map<String, Object> m = new LinkedHashMap<>();
            switch (i) {
                case Insider.Person x -> m.put("person", x.principalId());
                case Insider.Group x -> m.put("group", x.groupId());
            }
            return m;
        }).toList());
    }

    @PostMapping("/api/v1/walls/{id}/insiders/first")
    public Map<String, Object> first(@PathVariable("id") String id, @RequestBody(required = false) Insiders b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID wall = id(id, PgWalls.NO_WALL);
        List<Insider> all = new ArrayList<>();
        if (b != null && b.persons() != null) {
            b.persons().forEach(x -> all.add(new Insider.Person(x)));
        }
        if (b != null && b.groups() != null) {
            b.groups().forEach(x -> all.add(new Insider.Group(x)));
        }
        return proposed(call(() -> walls.proposeInsiders(wall, all, b == null ? null : b.reason(), who)));
    }

    @PostMapping("/api/v1/walls/{id}/insiders")
    public Map<String, Object> addInsider(@PathVariable("id") String id, @RequestBody(required = false) One b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID wall = id(id, PgWalls.NO_WALL);
        Insider i = insider(b);
        return proposed(call(() -> walls.proposeAddInsider(wall, i, b.reason(), who)));
    }

    @PostMapping("/api/v1/walls/{id}/insiders/remove")
    public Map<String, Object> removeInsider(@PathVariable("id") String id, @RequestBody(required = false) One b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID wall = id(id, PgWalls.NO_WALL);
        Insider i = insider(b);
        call(() -> {
            walls.removeInsider(wall, i, who);
            return null;
        });
        return Map.of("wallId", wall.toString(), "removed", true);
    }

    @PostMapping("/api/v1/walls/{id}/nodes")
    public Map<String, Object> addNode(@PathVariable("id") String id, @RequestBody(required = false) NodeBody b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID wall = id(id, PgWalls.NO_WALL);
        if (b == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "Name the node.");
        }
        CallNumber node = callNumber(b.node());
        call(() -> {
            walls.addNode(wall, node, who);
            return null;
        });
        return wall(call(() -> walls.wall(wall, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, PgWalls.NO_WALL)));
    }

    @PostMapping("/api/v1/walls/{id}/nodes/remove")
    public Map<String, Object> removeNode(@PathVariable("id") String id, @RequestBody(required = false) NodeBody b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID wall = id(id, PgWalls.NO_WALL);
        if (b == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "Name the node.");
        }
        CallNumber node = callNumber(b.node());
        return proposed(call(() -> walls.proposeRemoveNode(wall, node, b.reason(), who)));
    }

    @PostMapping("/api/v1/walls/{id}/crossings")
    public Map<String, Object> cross(@PathVariable("id") String id, @RequestBody(required = false) Cross b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID wall = id(id, PgWalls.NO_WALL);
        if (b == null || (b.days() == null) == (b.hours() == null)) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A crossing needs a person, a length in days or hours, and a reason.");
        }
        Duration length = b.days() != null ? Duration.ofDays(b.days()) : Duration.ofHours(b.hours());
        return proposed(call(() -> crossings.propose(wall, b.person(), length, b.reason(), who)));
    }

    @PostMapping("/api/v1/walls/crossings/{id}/end")
    public Map<String, Object> end(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID crossing = id(id, NO_CROSSING);
        call(() -> {
            crossings.end(crossing, who);
            return null;
        });
        return Map.of("crossingId", crossing.toString(), "ended", true);
    }

    @PostMapping("/api/v1/walls/crossings/{id}/review")
    public Map<String, Object> review(@PathVariable("id") String id, @RequestBody(required = false) Judge b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID crossing = id(id, NO_CROSSING);
        ReviewOutcome o = outcome(b == null ? null : b.outcome());
        call(() -> {
            crossings.review(crossing, o, b.note(), who);
            return null;
        });
        return Map.of("crossingId", crossing.toString(), "outcome", o.name());
    }

    @GetMapping("/api/v1/walls/crossings/unreviewed")
    public Map<String, Object> unreviewed(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return Map.of("items", call(() -> crossings.unreviewed(who)).stream().map(WallsController::crossing).toList());
    }

    @GetMapping("/api/v1/walls/crossings/mine")
    public Map<String, Object> mine(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return Map.of("items", call(() -> crossings.mine(who)).stream().map(WallsController::crossing).toList());
    }

    @GetMapping("/api/v1/walls/crossings/{id}/reason")
    public Map<String, Object> reason(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID x = id(id, NO_CROSSING);
        return java.util.Collections.singletonMap("reason", call(() -> crossings.reason(x, who)));
    }

    // ------------------------------------------------------------------------------------------------------------------------------ helpers

    static Map<String, Object> wall(Wall w) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("wallId", w.id().toString());
        m.put("code", w.code());
        m.put("state", w.state().name());
        m.put("nodes", w.nodes().stream().map(CallNumber::toString).toList());
        m.put("createdBy", w.createdBy());
        m.put("createdAt", w.createdAt() == null ? null : w.createdAt().toString());
        return m;
    }

    static Map<String, Object> crossing(Crossing x) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("crossingId", x.id().toString());
        m.put("wallId", x.wallId().toString());
        m.put("person", x.principalId());
        m.put("validFrom", x.validFrom().toString());
        m.put("expiresAt", x.expiresAt().toString());
        m.put("ends", x.ends().toString());
        m.put("endedBy", x.endedBy());
        m.put("reviewedBy", x.reviewedBy());
        m.put("outcome", x.outcome() == null ? null : x.outcome().name());
        return m;
    }

    static Map<String, Object> proposed(UUID change) {
        return Map.of("changeId", change.toString(), "state", "PROPOSED");
    }

    private static Insider insider(One b) {
        if (b == null || (b.person() == null) == (b.group() == null)) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "An insider is a person or a group, not both.");
        }
        return b.person() != null ? new Insider.Person(b.person().strip()) : new Insider.Group(b.group().strip());
    }

    static ReviewOutcome outcome(String given) {
        try {
            return ReviewOutcome.valueOf(given == null ? "" : given.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "The outcome is JUSTIFIED or NOT_JUSTIFIED.");
        }
    }

    /** A node not named is a bad request (400); a Call Number that does not parse names no node: the 404 of a missing one. */
    static CallNumber callNumber(String given) {
        if (given == null || given.isBlank()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "Name the node.");
        }
        try {
            return CallNumber.parse(given.strip());
        } catch (RuntimeException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, PgWalls.NO_NODE);
        }
    }

    /** An id that is not a UUID names nothing: the same 404 as one that is not there. */
    static UUID id(String given, String missing) {
        try {
            return UUID.fromString(given == null ? "" : given.strip());
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, missing);
        }
    }

    /** The records' refusals as the API's: missing 404, a rule 409, a bad value 400, a failure 500. */
    static <T> T call(Supplier<T> body) {
        try {
            return body.get();
        } catch (RecordsException e) {
            throw new SuciException(switch (e.kind()) {
                case MISSING -> ErrorCode.NOT_FOUND;
                case REFUSED -> ErrorCode.CONFLICT;
                case INVALID -> ErrorCode.BAD_REQUEST;
                case FAILED -> ErrorCode.FAILED;
            }, e.getMessage());
        }
    }
}
