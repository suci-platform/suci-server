// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.shelves;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.app.changes.AdminChangesController;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.shelves.NodeScope;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.ShelfException;
import com.ash.suci.shelves.ShelfVocabulary;
import com.ash.suci.shelves.Viewer;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Shelves over HTTP (S13 §5). Every answer is cut by {@code PgShelves} to the caller's own scope, and the audit lines are its lines; this
 * class only speaks HTTP and files the changes that need a second person. A hidden Shelf or node is 404, never 403.
 */
@RestController
public class ShelvesController {

    private final PgShelves shelves;
    private final ShelfViewers viewers;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgAdminChanges changes;
    private final DataSource ds;
    private final AsOfScope asOf;

    public ShelvesController(PgShelves shelves, ShelfViewers viewers, Entitlements entitlements, PgAudit audit, PgAdminChanges changes,
            DataSource ds, AsOfScope asOf) {
        this.asOf = asOf;
        this.shelves = shelves;
        this.viewers = viewers;
        this.entitlements = entitlements;
        this.audit = audit;
        this.changes = changes;
        this.ds = ds;
    }

    /** {@code rule} is the JSON tree itself; {@code days} is a Study Table's lifetime. */
    public record NewShelf(String kind, String home, String name, String description, String mode, JsonNode rule, Integer days) {
    }

    /** Either the name, description and expiry, or the mode and rule: not both at once. */
    public record Patch(String name, String description, String expiresAt, String mode, JsonNode rule) {
    }

    public record NewMember(String node, String effect, Integer pinnedEditionNo) {
    }

    public record Members(List<NewMember> members) {
    }

    public record Share(String principal, String role, String reason) {
    }

    public record RuleBody(JsonNode rule, Integer limit) {
    }

    /** {@code action} rehome or publish. */
    public record Proposal(String action, String home, String reason) {
    }

    @PostMapping("/api/v1/shelves")
    public ResponseEntity<PgShelves.ShelfView> create(@RequestBody NewShelf b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        PgShelves.ShelfView s = call(() -> shelves.create(v, new PgShelves.Draft(b.kind(), optionalNode(b.home()), b.name(), b.description(), b.mode(),
                rule(b.rule()), b.days())));
        return ResponseEntity.created(URI.create("/api/v1/shelves/" + s.id())).eTag(s.etag()).body(s);
    }

    @GetMapping("/api/v1/shelves")
    public PgShelves.ShelfPage list(@RequestParam(name = "kind", required = false) String kind, @RequestParam(name = "under", required = false) String under,
            @RequestParam(name = "cursor", required = false) String cursor, @RequestParam(name = "limit", required = false) String limit,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        return call(() -> shelves.list(v, kind, optionalNode(under), cursor, limit(limit)));
    }

    @GetMapping("/api/v1/shelves/{id}")
    public ResponseEntity<PgShelves.ShelfView> one(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        UUID shelf = id(v, "shelf.read", id);
        return tagged(call(() -> shelves.get(v, shelf)));
    }

    @PatchMapping("/api/v1/shelves/{id}")
    public ResponseEntity<PgShelves.ShelfView> update(@PathVariable("id") String id, @RequestBody Patch b,
            @RequestHeader(name = "If-Match", required = false) String ifMatch, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        UUID shelf = id(v, "shelf.update", id);
        boolean words = b.name() != null || b.description() != null || b.expiresAt() != null;
        boolean rule = b.mode() != null || b.rule() != null;
        if (words == rule) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "Change either the name, description and expiry, or the mode and rule, in one request.");
        }
        if (ifMatch == null || ifMatch.isBlank()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "Send If-Match with the ETag of the shelf you read.");
        }
        return tagged(call(() -> rule ? shelves.changeRule(v, shelf, b.mode(), rule(b.rule()), ifMatch)
                : shelves.update(v, shelf, b.name(), b.description(), instant("expiresAt", b.expiresAt()), ifMatch)));
    }

    @DeleteMapping("/api/v1/shelves/{id}")
    public ResponseEntity<Void> retire(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        UUID shelf = id(v, "shelf.retire", id);
        call(() -> {
            shelves.retire(v, shelf);
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/v1/shelves/{id}/members")
    public ResponseEntity<Void> add(@PathVariable("id") String id, @RequestBody Members b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        UUID shelf = id(v, "shelf.members.add", id);
        call(() -> {
            shelves.addMembers(v, shelf, b.members() == null ? null : b.members().stream()
                    .map(m -> new PgShelves.MemberSpec(node(m.node()), m.effect(), m.pinnedEditionNo())).toList());
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/api/v1/shelves/{id}/members")
    public ResponseEntity<Void> remove(@PathVariable("id") String id, @RequestParam(name = "node") String node,
            @RequestParam(name = "effect", required = false) String effect, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        UUID shelf = id(v, "shelf.members.remove", id);
        call(() -> {
            shelves.removeMember(v, shelf, node(node), effect);
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/v1/shelves/{id}/members")
    public PgShelves.MemberPage members(@PathVariable("id") String id, @RequestParam(name = "validAt", required = false) String validAt,
            @RequestParam(name = "knownAt", required = false) String knownAt, @RequestParam(name = "cursor", required = false) String cursor,
            @RequestParam(name = "limit", required = false) String limit, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        UUID shelf = id(v, "shelf.members.read", id);
        // S14 §5: as of a time, the members are cut to the reader's scope then met with their scope now; the Shelf must be visible now
        Instant now = Instant.now();
        Instant va = instant("validAt", validAt), ka = instant("knownAt", knownAt);
        AsOfScope.Pair at = AsOfScope.Pair.of(va, ka, now);
        at.notLater(now);
        AsOfScope.Permit place;
        try {
            place = asOf.permit(v.principal(), at);
        } catch (SuciException e) {
            audit.record(v.principal(), "shelf.members.read", shelf.toString(), "DENIED", false);
            throw e;
        }
        try (AsOfScope.Permit permit = place) {
            NodeScope members = viewers.memberScope(v, at);
            return call(() -> shelves.members(v, members, shelf, va, ka, cursor, limit(limit)));
        }
    }

    @PostMapping("/api/v1/shelves/{id}/shares")
    public ResponseEntity<Map<String, Object>> share(@PathVariable("id") String id, @RequestBody Share b,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        UUID shelf = id(v, "shelf.share", id);
        if (b.principal() == null || b.principal().isBlank()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "Name the principal to share with.");
        }
        PgShelves.ShareOutcome out = call(() -> shelves.share(v, shelf, viewers.grantee(b.principal()), b.role()));
        if (out.direct()) {
            return ResponseEntity.ok(Map.of("state", "SHARED"));
        }
        UUID change = file(ShelfVocabulary.SHARE_CHANGE, shelf, b.principal(), b.reason(), v,
                c -> ShelfShareChange.payload(shelf, b.principal(), b.role(), facts(c, shelf).home()));
        return pending(change, out.reason());
    }

    @DeleteMapping("/api/v1/shelves/{id}/shares/{principal}")
    public ResponseEntity<Void> revoke(@PathVariable("id") String id, @PathVariable("principal") String principal,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        UUID shelf = id(v, "shelf.share.revoke", id);
        call(() -> {
            shelves.revoke(v, shelf, principal);
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/v1/shelves/{id}/proposals")
    public ResponseEntity<Map<String, Object>> propose(@PathVariable("id") String id, @RequestBody Proposal b,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        UUID shelf = id(v, "shelf.proposal", id);
        boolean publish = "publish".equals(b.action());
        if (!publish && !"rehome".equals(b.action())) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "An action is rehome or publish.");
        }
        CallNumber home = node(b.home());
        call(() -> {
            shelves.checkMove(v, shelf, publish, home);
            return null;
        });
        UUID change = file(publish ? ShelfVocabulary.PUBLISH_CHANGE : ShelfVocabulary.REHOME_CHANGE, shelf, null, b.reason(), v,
                c -> ShelfMoveChange.payload(shelf, home));
        return pending(change, publish ? "Publishing a Study Table needs approval." : "Re-homing a Shelf needs approval.");
    }

    @PostMapping("/api/v1/shelves/rules/validate")
    public Map<String, Object> validate(@RequestBody RuleBody b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        String rule = required(b.rule());
        return Map.of("rule", call(() -> shelves.validateRule(v, rule)));
    }

    @PostMapping("/api/v1/shelves/rules/preview")
    public Map<String, Object> preview(@RequestBody RuleBody b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Viewer v = viewer(p);
        String rule = required(b.rule());
        return Map.of("members", call(() -> shelves.preview(v, rule, b.limit() == null ? 50 : b.limit())));
    }

    // ---- maker-checker -------------------------------------------------------------------------------------------------------------

    @FunctionalInterface
    private interface Payload {
        String of(Connection c) throws SQLException;
    }

    /** Files one change, unless the same one is already waiting. */
    private UUID file(String kind, UUID shelf, String principal, String reason, Viewer v, Payload payload) {
        return AdminChangesController.call(() -> {
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                try {
                    // two requests for one shelf file one after the other, so the check below holds
                    try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))")) {
                        ps.setString(1, "suci-shelf-change:" + shelf);
                        ps.executeQuery().close();
                    }
                    try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM admin_changes WHERE kind = ? AND state = 'PROPOSED' AND expires_at > now() "
                            + "AND payload->>'shelf' = ? AND (?::text IS NULL OR payload->>'principal' = ?)")) {
                        ps.setString(1, kind);
                        ps.setString(2, shelf.toString());
                        ps.setString(3, principal);
                        ps.setString(4, principal);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                throw new SuciException(ErrorCode.CONFLICT, "A change like this is already waiting for approval.");
                            }
                        }
                    }
                    UUID id = changes.propose(c, kind, payload.of(c), reason, v.principal());
                    c.commit();
                    return id;
                } catch (SQLException | RuntimeException e) {
                    c.rollback();
                    throw e;
                } finally {
                    c.setAutoCommit(true);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("the change could not be filed", e);
            }
        });
    }

    private PgShelves.Facts facts(Connection c, UUID shelf) throws SQLException {
        PgShelves.Facts f = shelves.facts(c, shelf);
        if (f == null) {
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no shelf " + shelf + ".");
        }
        return f;
    }

    private static ResponseEntity<Map<String, Object>> pending(UUID change, String why) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changeId", change);
        out.put("state", "PROPOSED");
        out.put("reason", why);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    // ---- requests ------------------------------------------------------------------------------------------------------------------

    private Viewer viewer(Principal p) {
        return viewers.viewer(entitlements.requireUser(p));
    }

    /** A malformed id is the same 404 as a missing one, and audited as it. */
    private UUID id(Viewer v, String action, String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            audit.record(v.principal(), action, text.length() > 200 ? text.substring(0, 200) : text, "DENIED", false);
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no shelf " + text + ".");
        }
    }

    private static <T> T call(Supplier<T> work) {
        try {
            return work.get();
        } catch (ShelfException e) {
            throw new SuciException(switch (e.kind()) {
                case NOT_FOUND -> ErrorCode.NOT_FOUND;
                case FORBIDDEN -> ErrorCode.FORBIDDEN;
                case INVALID -> ErrorCode.BAD_REQUEST;
                case CONFLICT -> ErrorCode.CONFLICT;
            }, e.getMessage());
        }
    }

    private static ResponseEntity<PgShelves.ShelfView> tagged(PgShelves.ShelfView s) {
        return ResponseEntity.ok().eTag(s.etag()).body(s);
    }

    private static CallNumber node(String text) {
        if (text == null || text.isBlank()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A node is named by its Call Number.");
        }
        try {
            return CallNumber.parse(text);
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "That is not a Call Number.");
        }
    }

    private static CallNumber optionalNode(String text) {
        return text == null || text.isBlank() ? null : node(text);
    }

    private static String rule(JsonNode rule) {
        return rule == null || rule.isNull() ? null : rule.isTextual() ? rule.asText() : rule.toString();
    }

    private static String required(JsonNode rule) {
        String r = rule(rule);
        if (r == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "Give the rule.");
        }
        return r;
    }

    private static Instant instant(String name, String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text.strip());
        } catch (DateTimeParseException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, name + " is an ISO-8601 time such as 2026-06-30T00:00:00Z.");
        }
    }

    private static int limit(String text) {
        if (text == null || text.isBlank()) {
            return 50;
        }
        try {
            return Integer.parseInt(text.strip());
        } catch (NumberFormatException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "limit is a whole number.");
        }
    }
}
