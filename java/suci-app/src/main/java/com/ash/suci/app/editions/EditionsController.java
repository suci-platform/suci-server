// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.editions;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.RolesController;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgEditions;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Editions: publish the next Edition of a Volume (content.write there), read one (content.read, and a reader sees only the Edition in
 * effect; curators see every one), and verify one (content.read, or audit.read: an auditor's check never opens the document). Every
 * call is in the audit log; a read through system-admin is flagged.
 *
 * <p>Reads take {@code validAt} and {@code knownAt} (S14 §5, the Time Machine): a reader then sees the Edition in effect at that pair, by the
 * as-of rule (still readable now), where their scope then and their scope now both reach. A superseded Edition so opens from the scrubber or
 * an as-of citation; one quarantined or shredded since never does. Curators see what they see now.
 */
@RestController
public class EditionsController {

    private final EditionService editions;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final com.ash.suci.app.dock.DockService dock;
    private final com.ash.suci.app.graph.GraphShreds shreds;
    private final AsOfScope asOf;

    public EditionsController(EditionService editions, Authority authority, Entitlements entitlements, PgAudit audit,
            com.ash.suci.app.dock.DockService dock, com.ash.suci.app.graph.GraphShreds shreds, AsOfScope asOf) {
        this.asOf = asOf;
        this.dock = dock;
        this.shreds = shreds;
        this.editions = editions;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
    }

    /**
     * The request body is the document itself; its Content-Type is kept with it. Every Edition arrives through the Receiving Dock: it is
     * committed now and its later steps (extraction, publication) follow; the answer names the acquisition and its progress stream.
     */
    @PostMapping(path = {"/api/v1/editions", "/api/v1/acquisitions"}, consumes = MediaType.ALL_VALUE)
    public ResponseEntity<Map<String, Object>> publish(@RequestParam("volume") String volume,
            @RequestParam(name = "fileName", required = false) String fileName,
            @RequestParam(name = "effectiveAt", required = false) String effectiveAt,
            @RequestParam(name = "expiresAt", required = false) String expiresAt,
            @RequestParam(name = "encrypt", defaultValue = "true") boolean encrypt,
            @RequestParam(name = "personalData", defaultValue = "false") boolean personalData,
            @RequestParam(name = "subject", required = false) String subject,
            @RequestParam(name = "classification", required = false) String classification,
            @RequestHeader(name = HttpHeaders.CONTENT_TYPE, required = false) String contentType,
            jakarta.servlet.http.HttpServletRequest request, @RequestAttribute(Principal.ATTRIBUTE) Principal p,
            @RequestHeader(name = "Idempotency-Key", required = false) String idemKey) {
        String who = entitlements.requireUser(p);
        CallNumber at = node(volume);
        if (!authority.holds(who, "content.write", at)) {
            audit.record(who, "edition.publish", at.toString(), "DENIED", false);
            // a Volume the caller cannot read (behind a wall, or outside their card) is the missing Volume, word for word (S17 review B2)
            if (!authority.holds(who, "content.read", at) || !authority.exists(at)) {
                throw new SuciException(ErrorCode.NOT_FOUND, missingVolume(at));
            }
            throw new SuciException(ErrorCode.FORBIDDEN, "your Library Card does not let you add Editions to " + at);
        }
        PgEditions.Volume v = editions.volume(at);
        // read only now, after the right was checked, and never more than an Edition may hold (Spring would buffer any size first)
        byte[] body = com.ash.suci.app.api.Bodies.read(request, editions.maxBytes(), "an Edition");
        var acquired = dock.acquire(who, v, new EditionService.Upload(body, contentType, fileName, instant("effectiveAt", effectiveAt),
                instant("expiresAt", expiresAt), encrypt, personalData, subject, classification), idemKey);
        PgEditions.Card card = acquired.card();
        if (!acquired.again()) {
            audit.record(who, "edition.publish", card.editionDn(), "ALLOWED", false);
        }
        Map<String, Object> out = view(card);
        out.put("acquisition", Map.of("acquisitionId", acquired.acquisition(), "state", "RUNNING",
                "status", "/api/v1/acquisitions/" + acquired.acquisition(), "stream", "/api/v1/acquisitions/" + acquired.acquisition() + "/events"));
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    /** A Volume's Editions as cards (no content): readers get the one in effect; curators every one. */
    @GetMapping("/api/v1/editions")
    public List<Map<String, Object>> list(@RequestParam("volume") String volume, @RequestParam(name = "validAt", required = false) String validAt,
            @RequestParam(name = "knownAt", required = false) String knownAt, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber at = node(volume);
        AsOfScope.Pair when = pair(validAt, knownAt);
        // a Volume the caller cannot read answers as one that is not there (S17 review B2)
        if (!authority.holds(who, "content.read", at)) {
            throw new SuciException(ErrorCode.NOT_FOUND, missingVolume(at));
        }
        boolean curator = authority.holds(who, "content.curate", at);
        PgEditions.Volume v = editions.volume(at);
        if (!when.asOf()) {
            return editionsOf(v).stream().filter(c -> curator || editions.readerSees(c.cardId())).map(EditionsController::view).toList();
        }
        try (AsOfScope.Permit permit = place(who, when, at.toString())) {
            Optional<UUID> seen = asOf.covers(who, at, when) ? editions.readerEditionAt(v.nodeId(), when.validAt(), when.knownAt()) : Optional.empty();
            return editionsOf(v).stream().filter(c -> curator || seen.map(c.cardId()::equals).orElse(false)).map(EditionsController::view).toList();
        }
    }

    @GetMapping("/api/v1/editions/{card}/content")
    public ResponseEntity<byte[]> content(@PathVariable("card") String cardId, @RequestParam(name = "validAt", required = false) String validAt,
            @RequestParam(name = "knownAt", required = false) String knownAt, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        AsOfScope.Pair when = pair(validAt, knownAt);
        // the place is taken first, before anything is looked up, and held while the content is read (S14 §5)
        try (AsOfScope.Permit place = place(who, when, cardId)) {
            return content(who, cardId, when);
        }
    }

    private ResponseEntity<byte[]> content(String who, String cardId, AsOfScope.Pair when) {
        PgEditions.Card card = visible(who, cardId, when);
        boolean privileged = authority.rolesAt(who, card.volume()).contains("system-admin");
        EditionService.Opened opened;
        try {
            opened = editions.open(card);
        } catch (SuciException e) {
            audit.record(who, "content.read", card.editionDn(), "FAILED", privileged);
            throw e;
        }
        audit.record(who, "content.read", card.editionDn(), "ALLOWED", privileged);
        MediaType type;
        try {
            type = opened.contentType() == null ? MediaType.APPLICATION_OCTET_STREAM : MediaType.parseMediaType(opened.contentType());
        } catch (RuntimeException e) {
            type = MediaType.APPLICATION_OCTET_STREAM;
        }
        String name = opened.fileName() == null ? "edition-" + card.version() : opened.fileName();
        return ResponseEntity.ok().contentType(type)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString())
                .header("Suci-Edition", card.editionDn()).header("Suci-Sha256", card.sha256()).header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "no-store").body(opened.content());
    }

    /** What extraction found in an Edition (Tier 1 now): the same reach as its content. */
    @GetMapping("/api/v1/editions/{card}/extracts")
    public Map<String, Object> extracts(@PathVariable("card") String cardId, @RequestParam(name = "validAt", required = false) String validAt,
            @RequestParam(name = "knownAt", required = false) String knownAt, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        AsOfScope.Pair when = pair(validAt, knownAt);
        try (AsOfScope.Permit place = place(who, when, cardId)) {
            return extracts(who, cardId, when);
        }
    }

    private Map<String, Object> extracts(String who, String cardId, AsOfScope.Pair when) {
        PgEditions.Card card = visible(who, cardId, when);
        boolean privileged = authority.rolesAt(who, card.volume()).contains("system-admin");
        audit.record(who, "content.read", card.editionDn() + " extracts", "ALLOWED", privileged);
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (var e : dock.store().extractions(card.cardId())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tier", e.tier());
            m.put("kind", e.kind());
            m.put("label", e.label());
            m.put("value", com.ash.suci.app.dock.DockJson.parse(e.valueJson()));
            m.put("span", e.spanRef());
            rows.add(m);
        }
        Map<String, Object> out = view(card);
        out.put("extracts", rows);
        return out;
    }

    @GetMapping("/api/v1/editions/{card}/verify")
    public Map<String, Object> verify(@PathVariable("card") String cardId, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        PgEditions.Card card = editions.card(uuid(cardId)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "there is no such Edition"));
        boolean reader = authority.holds(who, "content.read", card.volume());
        boolean auditor = authority.holds(who, "audit.read", null);
        // a reader verifies what they may read (the Edition in effect; a curator, every one); an auditor verifies any, without opening it
        boolean open = reader && (editions.readerSees(card.cardId()) || authority.holds(who, "content.curate", card.volume()));
        if (!open && !auditor) {
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no such Edition");
        }
        List<EditionService.Check> checks = editions.verify(card, open);
        boolean ok = checks.stream().allMatch(EditionService.Check::ok);
        boolean shredded = checks.stream().anyMatch(c -> c.name().equals("shredded"));
        audit.record(who, "edition.verify", card.editionDn(), ok ? "ALLOWED" : "FAILED", false);
        Map<String, Object> out = view(card);
        out.put("verdict", ok ? (open ? "VERIFIED" : "VERIFIED_WITHOUT_OPENING") : shredded ? "SHREDDED" : "FAILED");
        out.put("checks", checks);
        // a shredded Edition's graphs: gone from the graph store only once the store has applied the shred's DropGraphs (Sprint 12 gate)
        shreds.of(card.keyId()).ifPresent(c -> out.put("graphStore", c.confirmed() ? "SHRED_CONFIRMED" : "SHRED_PENDING"));
        out.put("manifest", card.signedManifest());
        return out;
    }

    /** The instants a read names (either missing: now); neither may be later than now. */
    private static AsOfScope.Pair pair(String validAt, String knownAt) {
        Instant now = Instant.now();
        AsOfScope.Pair at = AsOfScope.Pair.of(instant("validAt", validAt), instant("knownAt", knownAt), now);
        at.notLater(now);
        return at;
    }

    /**
     * The card if this person may read its content at {@code when}: unknown and hidden Editions look the same. As of a time, a reader reads the
     * Edition the as-of rule gives of its document at that pair, where their scope then and now both reach.
     */
    private PgEditions.Card visible(String who, String cardId, AsOfScope.Pair when) {
        PgEditions.Card card = editions.card(uuid(cardId)).orElse(null);
        if (card == null || !authority.holds(who, "content.read", card.volume())) {
            if (card != null) {
                audit.record(who, "content.read", card.editionDn(), "DENIED", false);
            }
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no such Edition");
        }
        boolean readerSees;
        if (when.asOf()) {
            // the caller holds the reader's as-of place
            readerSees = asOf.covers(who, card.volume(), when)
                    && editions.readerEditionAt(card.volumeId(), when.validAt(), when.knownAt()).map(card.cardId()::equals).orElse(false);
        } else {
            readerSees = editions.readerSees(card.cardId());
        }
        if (!readerSees && !authority.holds(who, "content.curate", card.volume())) {
            audit.record(who, "content.read", card.editionDn(), "DENIED", false);
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no such Edition");
        }
        return card;
    }

    /** The reader's as-of place (none for a read of now); a refusal is audited DENIED, as on the graph's doors. */
    private AsOfScope.Permit place(String who, AsOfScope.Pair when, String target) {
        try {
            return asOf.permit(who, when);
        } catch (SuciException e) {
            audit.record(who, "content.read", target, "DENIED", false);
            throw e;
        }
    }

    private List<PgEditions.Card> editionsOf(PgEditions.Volume v) {
        return editions.cards(v.nodeId());
    }

    static Map<String, Object> view(PgEditions.Card c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cardId", c.cardId());
        m.put("edition", c.editionDn());
        m.put("volume", c.volume().toString());
        m.put("version", c.version());
        m.put("committedAt", c.committedAt());
        m.put("effectiveAt", c.effectiveAt());
        m.put("expiresAt", c.expiresAt());
        m.put("sha256", c.sha256());
        m.put("protection", c.protection());
        m.put("keyId", c.keyId());
        m.put("classification", c.classification());
        m.put("signingKey", c.signingKeyId());
        m.put("lake", Map.of("format", c.lakeFormat(), "ref", c.lakeSnapshotRef()));
        m.put("graph", c.editionGraphUri());
        return m;
    }

    /** The sentence of a missing Volume, the same as {@link EditionService#volume} gives. */
    static String missingVolume(CallNumber at) {
        return "there is no Volume " + at;
    }

    private static CallNumber node(String text) {
        CallNumber at = RolesController.scope(text);
        if (at == null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "name the Volume");
        }
        return at;
    }

    private static UUID uuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no such Edition");
        }
    }

    private static Instant instant(String name, String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text.strip());
        } catch (DateTimeParseException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, name + " is an ISO-8601 instant (2027-01-01T00:00:00Z): " + text);
        }
    }
}
