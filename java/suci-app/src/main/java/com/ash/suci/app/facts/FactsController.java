// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.facts;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.graph.GraphScopes;
import com.ash.suci.app.graph.ShelfScopes;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.persistence.PgAudit;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgFacts;
import com.ash.suci.persistence.PgStacks;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Facts as data and the tables of an Edition (Sprint 10).
 *
 * <ul>
 * <li>{@code GET /api/v1/facts}: the facts under the reader's Library Card, of the Edition the reader sees of each document (the one
 * publication rule, {@code ReaderSql.published}) at {@code validAt} as known at {@code knownAt}, recorded by {@code knownAt}; narrowed by
 * {@code concept}, {@code currency}, {@code kind}, {@code min}, {@code max} and {@code under}. A hidden {@code under} answers 404, as one
 * that does not exist. The count is of the rows answered, so it never includes a row the reader cannot see. {@code shelf} (S13, an id
 * or {@code urn:focus:<shelfId>}) narrows to the facts of the Shelf's member Editions the reader sees; a Shelf they cannot see answers the
 * one 404 of a Shelf that does not exist.</li>
 * <li>{@code GET /api/v1/editions/{id}/tables[/{n}]?format=json|csv}: the Markdown tables Tier 1 found, under the Edition's own read rules
 * (content.read where it lives; the Edition in effect, or any Edition for a curator); a hidden Edition answers 404.</li>
 * </ul>
 * Every answer is in the audit log ({@code facts.query}, {@code content.read}); a read through system-admin is flagged.
 */
@RestController
public class FactsController {

    public static final int DEFAULT_LIMIT = 100, MAX_LIMIT = 1000;
    static final Set<String> KINDS = Set.of("AMOUNT", "RATIO", "PERCENT", "THRESHOLD", "LIMIT", "DATE", "DURATION", "COUNT", "QUANTITY");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    private static final Pattern CURSOR = Pattern.compile("([0-9a-f-]{36}):([123]):(0|[1-9][0-9]{0,8})");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final PgFacts facts;
    private final GraphScopes scopes;
    private final PgStacks stacks;
    private final Authority authority;
    private final Entitlements entitlements;
    private final EditionService editions;
    private final PgAudit audit;
    private final DataSource ds;
    private final String nodeId;
    private final ShelfScopes shelfScopes;
    private final AsOfScope asOf;

    public FactsController(PgFacts facts, GraphScopes scopes, PgStacks stacks, Authority authority, Entitlements entitlements,
            EditionService editions, PgAudit audit, DataSource ds, SuciConfig config, ShelfScopes shelfScopes, AsOfScope asOf) {
        this.shelfScopes = shelfScopes;
        this.asOf = asOf;
        this.facts = facts;
        this.scopes = scopes;
        this.stacks = stacks;
        this.authority = authority;
        this.entitlements = entitlements;
        this.editions = editions;
        this.audit = audit;
        this.ds = ds;
        this.nodeId = config.node().id();
    }

    // -------------------------------------------------------------------------------------------------------------------------- facts

    @GetMapping("/api/v1/facts")
    public Map<String, Object> facts(@RequestParam(name = "concept", required = false) String concept,
            @RequestParam(name = "currency", required = false) String currency, @RequestParam(name = "kind", required = false) String kind,
            @RequestParam(name = "min", required = false) String min, @RequestParam(name = "max", required = false) String max,
            @RequestParam(name = "under", required = false) String under, @RequestParam(name = "validAt", required = false) String validAtText,
            @RequestParam(name = "knownAt", required = false) String knownAtText, @RequestParam(name = "limit", required = false) String limitText,
            @RequestParam(name = "cursor", required = false) String cursor, @RequestParam(name = "shelf", required = false) String shelfText,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID shelf = ShelfScopes.parse("shelf", shelfText);
        Instant now = Instant.now();
        Instant validAt = instant("validAt", validAtText, now), knownAt = instant("knownAt", knownAtText, now);
        if (validAt.isAfter(now) || knownAt.isAfter(now)) {
            // a reader sees the Editions already in effect; asking as of a later time would show those that are not yet
            throw bad((validAt.isAfter(now) ? "validAt" : "knownAt") + " may not be later than now.");
        }
        if (currency != null && !CURRENCY.matcher(currency).matches()) {
            throw bad("currency is a three-letter code, such as EUR.");
        }
        if (kind != null && !KINDS.contains(kind)) {
            throw bad("kind is one of " + String.join(", ", new java.util.TreeSet<>(KINDS)) + ".");
        }
        if (concept != null && (concept.isBlank() || concept.length() > 2048)) {
            throw bad("concept is an IRI.");
        }
        BigDecimal lo = decimal("min", min), hi = decimal("max", max);
        int limit = DEFAULT_LIMIT;
        if (limitText != null) {
            try {
                limit = Integer.parseInt(limitText.strip());
            } catch (NumberFormatException e) {
                limit = -1;
            }
            if (limit < 1 || limit > MAX_LIMIT) {
                throw bad("limit is between 1 and " + MAX_LIMIT + ".");
            }
        }
        Object[] after = null;
        if (cursor != null && !cursor.isEmpty()) {
            Matcher m = CURSOR.matcher(cursor);
            if (!m.matches()) {
                throw bad("cursor is not one this server gave.");
            }
            try {
                after = new Object[] {UUID.fromString(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))};
            } catch (IllegalArgumentException e) {
                throw bad("cursor is not one this server gave.");
            }
        }
        CallNumber at = callNumber(under);
        String target = "sha256:" + sha256(String.join("\n", String.valueOf(concept), String.valueOf(currency), String.valueOf(kind),
                String.valueOf(min), String.valueOf(max), String.valueOf(under)) + (shelf == null ? "" : "\n" + shelf));
        // as of a time (S14 §5): the reader's card now met with their card then
        boolean named = validAtText != null && !validAtText.isBlank() || knownAtText != null && !knownAtText.isBlank();
        AsOfScope.Pair pair = new AsOfScope.Pair(validAt, knownAt, named, named && knownAt.isBefore(now));
        GraphScopes.Reader reader = scopes.forReader(who, pair);
        AsOfScope.Permit place;
        try {
            place = asOf.permit(who, pair);
        } catch (SuciException e) {
            write(who, reader, target, "DENIED", Map.of("validAt", validAt.toString(), "knownAt", knownAt.toString()));
            throw e;
        }
        try (AsOfScope.Permit held = place) {
            return answer(who, reader, target, at, shelf, concept, currency, kind, lo, hi, validAt, knownAt, after, limit);
        }
    }

    /** The facts read itself, inside the reader's as-of place (if it is as of a time). */
    private Map<String, Object> answer(String who, GraphScopes.Reader reader, String target, CallNumber at, UUID shelf, String concept,
            String currency, String kind, BigDecimal lo, BigDecimal hi, Instant validAt, Instant knownAt, Object[] after, int limit) {
        if (at != null && !visible(who, reader, at)) {
            write(who, reader, target, "DENIED", Map.of("validAt", validAt.toString(), "knownAt", knownAt.toString()));
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no node " + at);
        }
        String members = null;
        if (shelf != null) {
            // resolved whatever the reader's scope holds: a hidden Shelf and a missing one give the same 404, in the same steps
            GraphScope.Rule.Shelf selector;
            try {
                selector = shelfScopes.selector(who, reader, shelf, validAt, knownAt);
            } catch (SuciException e) {
                write(who, reader, target, "DENIED", Map.of("validAt", validAt.toString(), "knownAt", knownAt.toString()));
                throw e;
            }
            members = selector.memberCards() == null ? PgFacts.NO_MEMBERS : selector.memberCards();
        }
        List<PgFacts.Found> rows = List.of();
        Optional<SubtreeScope> scope = reader.blocked() ? Optional.empty()
                : reader.rule().map(r -> new SubtreeScope(r.allowed(), r.denied())).map(s -> at == null ? s : s.under(at));
        if (scope.isPresent() && !scope.get().allowed().isEmpty()) {
            rows = facts.query(new PgFacts.Query(scope.get().allowed(), scope.get().denied(), concept, currency, kind, lo, hi, validAt, knownAt, after,
                    limit + 1, members));
        }
        boolean truncated = rows.size() > limit;
        if (truncated) {
            rows = rows.subList(0, limit);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (PgFacts.Found f : rows) {
            out.add(view(f));
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("facts", out);
        answer.put("count", out.size());
        answer.put("truncated", truncated);
        PgFacts.Found last = rows.isEmpty() ? null : rows.getLast();
        answer.put("next", truncated ? last.cardId() + ":" + last.row().tier() + ":" + last.row().ordinal() : null);
        answer.put("validAt", validAt.toString());
        answer.put("knownAt", knownAt.toString());
        Map<String, Object> detail = new TreeMap<>();
        detail.put("validAt", validAt.toString());
        detail.put("knownAt", knownAt.toString());
        detail.put("rows", out.size());
        detail.put("truncated", truncated);
        if (shelf != null) {
            detail.put("shelf", shelf.toString());
        }
        write(who, reader, target, "ALLOWED", detail);
        return answer;
    }

    static Map<String, Object> view(PgFacts.Found f) {
        PgFacts.Row r = f.row();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cardId", f.cardId());
        m.put("edition", f.editionDn());
        m.put("volume", f.volume().toString());
        m.put("tier", r.tier());
        m.put("ordinal", r.ordinal());
        m.put("kind", r.kind());
        m.put("subject", r.subjectIri());
        m.put("concept", r.conceptIri());
        m.put("op", r.op());
        m.put("value", r.value() == null ? null : r.value().stripTrailingZeros().toPlainString());
        m.put("valueHi", r.valueHi() == null ? null : r.valueHi().stripTrailingZeros().toPlainString());
        m.put("valueText", r.valueText());
        m.put("valueDate", r.valueDate() == null ? null : r.valueDate().toString());
        m.put("unit", r.unitUcum());
        m.put("currency", r.currency());
        m.put("asOf", r.asOf() == null ? null : r.asOf().toString());
        m.put("asOfBasis", r.asOfBasis());
        m.put("span", r.spanRef());
        m.put("table", r.tableRef());
        m.put("extractor", r.extractor());
        m.put("confidence", r.confidence());
        m.put("recordedAt", r.recordedAt().toString());
        return m;
    }

    /**
     * Whether the reader sees a node: it exists and their card reaches it (an agent's people's cards too). Every check runs whatever the
     * first says, so a hidden node and a missing one cost the same.
     */
    private boolean visible(String who, GraphScopes.Reader reader, CallNumber node) {
        boolean seen = seen(who, node);
        for (String b : reader.behind()) {
            seen &= seen(b, node);
        }
        return seen & !reader.blocked();
    }

    private boolean seen(String who, CallNumber node) {
        boolean exists = stacks.exists(node);
        boolean reached = stacks.reachable(who, List.of(node)).contains(node);
        return exists && (reached || authority.standIn(who));
    }

    private void write(String who, GraphScopes.Reader reader, String target, String outcome, Map<String, Object> detail) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, on_behalf_of, "
                + "action, target, outcome, detail, privileged, node_id) VALUES (?, ?, 'facts.query', ?, ?, ?::jsonb, ?, ?)")) {
            ps.setString(1, who);
            ps.setString(2, reader.onBehalfOf());
            ps.setString(3, target);
            ps.setString(4, outcome);
            ps.setString(5, JSON.writeValueAsString(com.ash.suci.persistence.PgAudit.marked(c, who, outcome, detail)));
            ps.setBoolean(6, reader.privileged());
            ps.setString(7, nodeId);
            ps.executeUpdate();
        } catch (SQLException | com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("the audit log refused a line: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------- tables

    @GetMapping("/api/v1/editions/{card}/tables")
    public Map<String, Object> tables(@PathVariable("card") String cardId, @RequestParam(name = "format", defaultValue = "json") String format,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (!format.equals("json")) {
            throw bad(format.equals("csv") ? "format=csv takes one table: /tables/{n}." : "format is json or csv.");
        }
        PgEditions.Card card = readable(who, cardId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (PgFacts.Table t : facts.tables(card.cardId())) {
            JsonNode v = parse(t.valueJson());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("n", t.n());
            m.put("label", t.label());
            m.put("columns", v.path("columns"));
            m.put("rows", v.path("rows").size());
            m.put("span", t.spanRef());
            out.add(m);
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("cardId", card.cardId());
        answer.put("edition", card.editionDn());
        answer.put("tables", out);
        answer.put("count", out.size());
        return answer;
    }

    @GetMapping("/api/v1/editions/{card}/tables/{n}")
    public ResponseEntity<?> table(@PathVariable("card") String cardId, @PathVariable("n") String n,
            @RequestParam(name = "format", defaultValue = "json") String format, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        if (!format.equals("json") && !format.equals("csv")) {
            throw bad("format is json or csv.");
        }
        PgEditions.Card card = readable(who, cardId);
        int at;
        try {
            at = Integer.parseInt(n);
        } catch (NumberFormatException e) {
            at = -1;
        }
        List<PgFacts.Table> all = facts.tables(card.cardId());
        if (at < 1 || at > all.size()) {
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no table " + n + " in this Edition");
        }
        PgFacts.Table t = all.get(at - 1);
        JsonNode v = parse(t.valueJson());
        if (format.equals("csv")) {
            StringBuilder csv = new StringBuilder();
            line(csv, v.path("columns"));
            for (JsonNode r : v.path("rows")) {
                line(csv, r);
            }
            return ResponseEntity.ok().contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"table-" + at + ".csv\"").header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CACHE_CONTROL, "no-store").body(csv.toString());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cardId", card.cardId());
        m.put("edition", card.editionDn());
        m.put("n", t.n());
        m.put("label", t.label());
        m.put("columns", v.path("columns"));
        m.put("rows", v.path("rows"));
        m.put("span", t.spanRef());
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(m);
    }

    /**
     * One CSV line (RFC 4180). A cell that a spreadsheet would run as a formula ({@code = + - @}, a tab or a return first) is written with a
     * leading apostrophe, unless it is a plain number: the table is the document's text, and opening it must not run anything.
     */
    static void line(StringBuilder out, JsonNode cells) {
        boolean first = true;
        for (JsonNode c : cells) {
            if (!first) {
                out.append(',');
            }
            first = false;
            String s = c.asText("");
            if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0 && !s.matches("[-+]?[0-9][0-9,]*(\\.[0-9]+)?")) {
                s = "'" + s;
            }
            if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
                s = "\"" + s.replace("\"", "\"\"") + "\"";
            }
            out.append(s);
        }
        out.append("\r\n");
    }

    /** The card if this person may read its content (the Edition's own rule): unknown and hidden Editions look the same. */
    private PgEditions.Card readable(String who, String cardId) {
        UUID id;
        try {
            id = UUID.fromString(cardId);
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no such Edition");
        }
        PgEditions.Card card = editions.card(id).orElse(null);
        boolean reads = card != null && authority.holds(who, "content.read", card.volume());
        boolean sees = reads && (editions.readerSees(card.cardId()) || authority.holds(who, "content.curate", card.volume()));
        if (!sees) {
            if (card != null) {
                audit.record(who, "content.read", card.editionDn() + " tables", "DENIED", false);
            }
            throw new SuciException(ErrorCode.NOT_FOUND, "there is no such Edition");
        }
        boolean privileged = authority.rolesAt(who, card.volume()).contains("system-admin");
        audit.record(who, "content.read", card.editionDn() + " tables", "ALLOWED", privileged);
        return card;
    }

    // ------------------------------------------------------------------------------------------------------------------------- helpers

    static SuciException bad(String sentence) {
        return new SuciException(ErrorCode.BAD_REQUEST, sentence);
    }

    private static Instant instant(String name, String text, Instant now) {
        if (text == null || text.isBlank()) {
            return now;
        }
        try {
            return Instant.parse(text.strip());
        } catch (DateTimeParseException e) {
            throw bad(name + " is an ISO-8601 instant, such as 2027-01-01T00:00:00Z.");
        }
    }

    private static BigDecimal decimal(String name, String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            BigDecimal v = new BigDecimal(text.strip());
            if (v.precision() > 40 || Math.abs(v.scale()) > 40) {
                throw new NumberFormatException();
            }
            return v;
        } catch (NumberFormatException e) {
            throw bad(name + " is a decimal number, such as 5000000.");
        }
    }

    private static CallNumber callNumber(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return CallNumber.parse(text.strip());
        } catch (IllegalArgumentException e) {
            throw bad("under is a Call Number, such as ou=Risk,o=Bank.");
        }
    }

    private static JsonNode parse(String json) {
        try {
            return JSON.readTree(json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
