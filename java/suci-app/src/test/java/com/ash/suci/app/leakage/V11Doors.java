// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.RecordComponent;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * The door table of leakage v11 (design §3) and its two judges, used by {@code wall}, {@code breakglass} and {@code review}, so a door added
 * once is asked for every cause.
 *
 * <ul>
 * <li><b>Addressed doors</b> ({@link #addressed}): the target is named (a Call Number, a card id, a hold id, a Volume's node id). Judged
 * <i>hidden against missing</i> by {@link #same}: the status; {@code detail} word for word once the target's own spelling is replaced in both;
 * the body's shape (its {@code code} and its field names, never the whole {@code ProblemDetail}, whose {@code instance} differs: walls B6); the
 * header names and the values of {@code Content-Type}, {@code Cache-Control}, {@code WWW-Authenticate} and {@code Allow}; the absence of
 * {@code ETag}, {@code Location} and {@code Retry-After} on both; and the audit lines each request wrote ({@link #auditSince}): the same
 * number, action, outcome, {@code privileged} and {@code detail} keys, the target differing only by the spelling asked. Each addressed door that
 * has one is asked again with a malformed body or parameter ({@link Addressed#malformed}): still the 404 of the missing thing where the caller
 * lacks the right (records B2, privacy B3p), never 400.</li>
 * <li><b>Query doors</b> ({@link #queries}): the hidden thing would be <i>in</i> the answer. Judged by {@link #clean} (the raw body and every
 * header searched for every canary and id) and, in twin worlds, by {@link #twin} (the two worlds' answers whole after
 * {@link V10Bank#normalised}).</li>
 * <li><b>Installation totals</b> ({@link #TOTALS}): rows of the whole installation by design; recorded as the residual {@code r-totals}.</li>
 * </ul>
 *
 * <p>{@link #uncovered} is the {@code RuleLocality} idea for doors: every {@code /api/v1} mapping of the running server that takes a node,
 * Volume, card or query (a path variable, request parameter or body component of those names) must be in the table or in {@link #EXCLUDED}
 * with its reason, so a door added later cannot be forgotten.
 */
final class V11Doors {

    static final ObjectMapper JSON = new ObjectMapper();

    private V11Doors() {
    }

    // ------------------------------------------------------------------------------------------------------------------------ requests

    /** A request: method, path (its query already encoded), a body of {@code contentType} or none, and extra headers. */
    record Request(String method, String path, String body, String contentType, Map<String, String> headers) {

        static Request get(String path) {
            return new Request("GET", path, null, null, Map.of());
        }

        static Request post(String path, String json) {
            return new Request("POST", path, json == null ? "{}" : json, "application/json", Map.of());
        }

        static Request put(String path, String json) {
            return new Request("PUT", path, json == null ? "{}" : json, "application/json", Map.of());
        }

        static Request patch(String path, String json) {
            return new Request("PATCH", path, json == null ? "{}" : json, "application/json", Map.of());
        }

        static Request raw(String method, String path, String body, String contentType) {
            return new Request(method, path, body, contentType, Map.of());
        }

        @Override
        public String toString() {
            return method + " " + path + (body == null ? "" : " " + body);
        }
    }

    /** Whoever answers a request as a person: MockMvc in the server tests ({@link V11Mvc}), HTTP in a {@link V11World}. */
    @FunctionalInterface
    interface Door {
        Reply send(String who, Request r);

        default Reply get(String who, String path) {
            return send(who, Request.get(path));
        }

        default Reply post(String who, String path, String json) {
            return send(who, Request.post(path, json));
        }
    }

    /** An answer: status, headers (names compared without case), the raw body and the body as JSON (an empty object when it is not JSON). */
    record Reply(int status, Map<String, List<String>> headers, String raw, JsonNode body) {

        static Reply of(int status, Map<String, List<String>> headers, String raw) {
            JsonNode parsed;
            try {
                parsed = raw == null || raw.isBlank() ? JSON.createObjectNode() : JSON.readTree(raw);
            } catch (Exception e) {
                parsed = JSON.createObjectNode();                // an Edition's bytes, a CSV: the raw text stands
            }
            Map<String, List<String>> h = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            h.putAll(headers);
            return new Reply(status, h, raw == null ? "" : raw, parsed);
        }

        String detail() {
            return body.path("detail").asText("");
        }

        String header(String name) {
            List<String> v = headers.get(name);
            return v == null || v.isEmpty() ? null : String.join(", ", v);
        }

        @Override
        public String toString() {
            return status + " " + (raw.length() > 600 ? raw.substring(0, 600) + "…" : raw);
        }
    }

    /** URL-encodes a query value or a path segment (a Call Number has commas, equals signs and spaces). */
    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** A JSON string literal. */
    static String q(String s) {
        try {
            return JSON.writeValueAsString(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------ audit

    /** One audit line, as the judge compares it: the target and the detail's keys, never the line's id or instant. */
    record AuditLine(long id, String principal, String action, String target, String outcome, boolean privileged, Set<String> detailKeys,
            String detail) {
    }

    /** The newest audit line's id now: the mark before a request whose lines are read with {@link #auditSince}. */
    static long auditMark(DataSource ds) throws Exception {
        return V10Bank.count(ds, "SELECT COALESCE(max(audit_id), 0) FROM audit_log");
    }

    /** Every audit line written after {@code mark}, oldest first. */
    static List<AuditLine> auditSince(DataSource ds, long mark) throws Exception {
        List<AuditLine> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT audit_id, principal_id, action, target, outcome, privileged, "
                + "COALESCE(detail::text, '') FROM audit_log WHERE audit_id > ? ORDER BY audit_id")) {
            ps.setLong(1, mark);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String detail = rs.getString(7);
                    Set<String> keys = new TreeSet<>();
                    if (!detail.isBlank()) {
                        JsonNode d = JSON.readTree(detail);
                        d.fieldNames().forEachRemaining(keys::add);
                    }
                    out.add(new AuditLine(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getBoolean(6), keys, detail));
                }
            }
        }
        return out;
    }

    /** A request asked and what it wrote to the audit log: the answer and its lines. */
    record Asked(Reply reply, List<AuditLine> audit) {
    }

    /**
     * Asks one request and reads the audit lines it wrote. Requests are asked one at a time in a class, so the lines after the mark are this
     * request's own (a background job's lines are told apart by principal: only lines of {@code who} or naming no principal of the class are
     * kept, so a sweep in between does not make a difference).
     */
    static Asked ask(Door door, DataSource ds, String who, Request r) throws Exception {
        long mark = auditMark(ds);
        Reply reply = door.send(who, r);
        List<AuditLine> lines = new ArrayList<>();
        for (AuditLine l : auditSince(ds, mark)) {
            if (who.equals(l.principal())) {
                lines.add(l);
            }
        }
        return new Asked(reply, lines);
    }

    // ------------------------------------------------------------------------------------------------------------------------ judges

    /** The headers whose values legitimately follow the bytes or the moment (never compared by value); everything else is compared by name. */
    static final Set<String> TRANSPORT = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    /** The headers compared by value. */
    static final List<String> COMPARED = List.of("Content-Type", "Cache-Control", "WWW-Authenticate", "Allow");
    /** The headers that must be absent on both: each would tell a found thing from a missing one. */
    static final List<String> ABSENT = List.of("ETag", "Location", "Retry-After");

    static {
        TRANSPORT.addAll(List.of("Content-Length", "Date", "Connection", "Keep-Alive", "Transfer-Encoding", "X-Request-Id", "Vary"));
    }

    /**
     * Hidden against missing (design §3): every way the two answers differ once each one's own spelling is replaced, as sentences; empty
     * when they are the one answer. {@code hiddenAudit} and {@code missingAudit} may be null when the door is asked without its audit.
     */
    static List<String> same(Reply hidden, Reply missing, String hiddenSpelling, String missingSpelling, List<AuditLine> hiddenAudit,
            List<AuditLine> missingAudit) {
        List<String> out = new ArrayList<>();
        if (hidden.status() != missing.status()) {
            out.add("status " + hidden.status() + " against " + missing.status());
        }
        String hd = spell(hidden.detail(), hiddenSpelling), md = spell(missing.detail(), missingSpelling);
        if (!hd.equals(md)) {
            out.add("sentence '" + hidden.detail() + "' against '" + missing.detail() + "'");
        }
        if (!hidden.body().path("code").asText("").equals(missing.body().path("code").asText(""))) {
            out.add("code " + hidden.body().path("code") + " against " + missing.body().path("code"));
        }
        Set<String> hf = V8Fixture.fields(hidden.body()), mf = V8Fixture.fields(missing.body());
        if (!hf.equals(mf)) {
            out.add("body fields " + hf + " against " + mf);
        }
        if (hidden.status() < 300 && missing.status() < 300) {
            // both answered: the whole body must be the one answer, spelling aside (a listing that leaves a hidden thing out lists alike)
            String hb = V10Bank.normalised(spell(hidden.raw(), hiddenSpelling)), mb = V10Bank.normalised(spell(missing.raw(), missingSpelling));
            if (!hb.equals(mb)) {
                out.add("bodies differ: " + clip(hb) + " against " + clip(mb));
            }
        }
        Set<String> hn = names(hidden), mn = names(missing);
        if (!hn.equals(mn)) {
            out.add("header names " + hn + " against " + mn);
        }
        for (String h : COMPARED) {
            if (!Objects.equals(hidden.header(h), missing.header(h))) {
                out.add(h + " '" + hidden.header(h) + "' against '" + missing.header(h) + "'");
            }
        }
        for (String h : ABSENT) {
            if (hidden.header(h) != null || missing.header(h) != null) {
                out.add(h + " present: '" + hidden.header(h) + "' / '" + missing.header(h) + "'");
            }
        }
        if (hiddenAudit != null && missingAudit != null) {
            out.addAll(sameAudit(hiddenAudit, missingAudit, hiddenSpelling, missingSpelling));
        }
        return out;
    }

    /** {@link #same} without the audit. */
    static List<String> same(Reply hidden, Reply missing, String hiddenSpelling, String missingSpelling) {
        return same(hidden, missing, hiddenSpelling, missingSpelling, null, null);
    }

    /** {@link #same} on two asked requests, the audit lines included. */
    static List<String> same(Asked hidden, Asked missing, String hiddenSpelling, String missingSpelling) {
        return same(hidden.reply(), missing.reply(), hiddenSpelling, missingSpelling, hidden.audit(), missing.audit());
    }

    /** The audit half of {@link #same}: the same number of lines, each with the same action, outcome, privileged flag, detail keys and target. */
    static List<String> sameAudit(List<AuditLine> hidden, List<AuditLine> missing, String hiddenSpelling, String missingSpelling) {
        List<String> out = new ArrayList<>();
        if (hidden.size() != missing.size()) {
            out.add("audit lines " + hidden.size() + " against " + missing.size() + ": " + lines(hidden) + " against " + lines(missing));
            return out;
        }
        for (int i = 0; i < hidden.size(); i++) {
            AuditLine h = hidden.get(i), m = missing.get(i);
            String ht = h.target() == null ? "" : spell(h.target(), hiddenSpelling), mt = m.target() == null ? "" : spell(m.target(), missingSpelling);
            if (!h.action().equals(m.action()) || !h.outcome().equals(m.outcome()) || h.privileged() != m.privileged() || !h.detailKeys().equals(m.detailKeys())
                    || !V10Bank.normalised(ht).equals(V10Bank.normalised(mt))) {
                out.add("audit line " + i + ": " + line(h) + " against " + line(m));
            }
        }
        return out;
    }

    static String lines(List<AuditLine> l) {
        return l.stream().map(V11Doors::line).toList().toString();
    }

    static String line(AuditLine l) {
        return l.action() + " " + l.outcome() + (l.privileged() ? " privileged" : "") + " " + l.target() + " " + l.detailKeys();
    }

    private static String spell(String text, String spelling) {
        if (text == null) {
            return "";
        }
        if (spelling == null || spelling.isEmpty()) {
            return text;
        }
        // the spelling as written and as encoded, both replaced
        return text.replace(spelling, "<asked>").replace(enc(spelling), "<asked>");
    }

    private static Set<String> names(Reply r) {
        Set<String> out = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String h : r.headers().keySet()) {
            if (!TRANSPORT.contains(h)) {
                out.add(h.toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    private static String clip(String s) {
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }

    /** Every canary found in the answer's raw body or any header value: empty when none is. Case is ignored. */
    static List<String> clean(Reply r, List<String> canaries) {
        List<String> out = new ArrayList<>();
        String body = r.raw().toLowerCase(Locale.ROOT);
        StringBuilder headers = new StringBuilder();
        r.headers().forEach((k, v) -> headers.append(k).append(": ").append(String.join(", ", v)).append('\n'));
        String h = headers.toString().toLowerCase(Locale.ROOT);
        for (String c : canaries) {
            if (c == null || c.isBlank()) {
                continue;
            }
            String x = c.toLowerCase(Locale.ROOT);
            if (body.contains(x)) {
                out.add("body holds '" + c + "'");
            }
            if (h.contains(x)) {
                out.add("a header holds '" + c + "'");
            }
        }
        return out;
    }

    /** Two worlds' answers whole after {@link V10Bank#normalised}: null when equal, else what differs. */
    static String twin(Reply a, Reply b) {
        if (a.status() != b.status()) {
            return "status " + a.status() + " against " + b.status();
        }
        String x = V10Bank.normalised(a.raw()), y = V10Bank.normalised(b.raw());
        return x.equals(y) ? null : "answers differ: " + clip(x) + " against " + clip(y);
    }

    // ------------------------------------------------------------------------------------------------------------------------ the table

    /** What an addressed door names. */
    enum Kind {
        /** A Call Number (a node, a Volume). */
        NODE,
        /** A card id. */
        CARD,
        /** A Hold Shelf hold id. */
        HOLD,
        /** A Volume's node id (UUID). */
        VOLUME_ID
    }

    /**
     * One thing asked for: its Call Number, the parent it sits under, a card of it, a hold of it on the Hold Shelf, and its node id. The hidden
     * target and the missing one are two of these; a door uses the field of its kind and is judged with that field's spellings.
     */
    record Target(String node, String parent, String card, String hold, String nodeId) {

        String spelling(Kind k) {
            return switch (k) {
                case NODE -> node;
                case CARD -> card;
                case HOLD -> hold;
                case VOLUME_ID -> nodeId;
            };
        }

        /** A target that is not there, on the same parent: a node never made, a random card, hold and node id. */
        static Target missing(String node, String parent) {
            return new Target(node, parent, UUID.randomUUID().toString(), UUID.randomUUID().toString(), UUID.randomUUID().toString());
        }
    }

    /** What the doors need besides the target: a Shelf the caller owns (for a pin), a workflow definition id and a retention schedule id. */
    record Context(String shelf, String definition, String schedule) {
    }

    /** An addressed door: its name, what it names, its request for a target, and a malformed request (null when it has none). */
    record Addressed(String name, Kind kind, Function<Target, Request> build, Function<Target, Request> malformed) {
    }

    /** One judged door: what differed (empty when nothing did). */
    record Judged(String door, List<String> differences) {
    }

    /** The addressed doors (design §3), every one for every cause. {@code ctx} supplies the Shelf, definition and schedule the bodies name. */
    static List<Addressed> addressed(Context ctx) {
        String shelf = ctx == null || ctx.shelf() == null ? UUID.randomUUID().toString() : ctx.shelf();
        String definition = ctx == null || ctx.definition() == null ? UUID.randomUUID().toString() : ctx.definition();
        String schedule = ctx == null || ctx.schedule() == null ? UUID.randomUUID().toString() : ctx.schedule();
        List<Addressed> d = new ArrayList<>();
        // by Call Number
        d.add(new Addressed("editions", Kind.NODE, t -> Request.get("/api/v1/editions?volume=" + enc(t.node())),
                t -> Request.get("/api/v1/editions?volume=" + enc(t.node()) + "&validAt=yesterday")));
        d.add(new Addressed("catalog editions", Kind.NODE, t -> Request.get("/api/v1/catalog/editions?volume=" + enc(t.node())), null));
        d.add(new Addressed("publish", Kind.NODE, t -> Request.raw("POST", "/api/v1/editions?volume=" + enc(t.node()) + "&fileName=doc.md",
                "---\ntitle: Probe\n---\n# Probe\n\nA probe of the publish door.\n", "text/markdown"),
                t -> Request.raw("POST", "/api/v1/editions?volume=" + enc(t.node()) + "&fileName=doc.md&effectiveAt=never", "x", "text/markdown")));
        d.add(new Addressed("diff", Kind.NODE, t -> Request.get("/api/v1/editions/diff?volume=" + enc(t.node()) + "&from=1&to=2"),
                t -> Request.get("/api/v1/editions/diff?volume=" + enc(t.node()) + "&from=zz&to=2")));
        d.add(new Addressed("stacks at the node", Kind.NODE, t -> Request.get("/api/v1/stacks?under=" + enc(t.node())),
                t -> Request.get("/api/v1/stacks?under=" + enc(t.node()) + "&limit=-5")));
        d.add(new Addressed("ticks", Kind.NODE, t -> Request.get("/api/v1/stacks/" + enc(t.node()) + "/ticks"), null));
        d.add(new Addressed("rename", Kind.NODE, t -> Request.patch("/api/v1/stacks", "{\"node\":" + q(t.node()) + ",\"name\":\"Renamed\"}"),
                t -> Request.patch("/api/v1/stacks", "{\"node\":" + q(t.node()) + "}")));
        d.add(new Addressed("add under", Kind.NODE, t -> Request.post("/api/v1/stacks", "{\"parent\":" + q(t.node()) + ",\"rdn\":\"cn=Probe Child\",\"type\":\"VOLUME\","
                + "\"name\":\"Probe Child\"}"), t -> Request.post("/api/v1/stacks", "{\"parent\":" + q(t.node()) + ",\"type\":\"NOT A TYPE\"}")));
        d.add(new Addressed("move as source", Kind.NODE, t -> Request.post("/api/v1/stacks/move", "{\"node\":" + q(t.node()) + ",\"newParent\":" + q(t.parent()) + "}"),
                t -> Request.post("/api/v1/stacks/move", "{\"node\":" + q(t.node()) + "}")));
        d.add(new Addressed("move as target", Kind.NODE, t -> Request.post("/api/v1/stacks/move", "{\"node\":" + q(t.parent()) + ",\"newParent\":" + q(t.node()) + "}"),
                null));
        d.add(new Addressed("dock acquisitions", Kind.NODE, t -> Request.get("/api/v1/acquisitions?volume=" + enc(t.node())),
                t -> Request.get("/api/v1/acquisitions?volume=" + enc(t.node()) + "&limit=lots")));
        d.add(new Addressed("roles at", Kind.NODE, t -> Request.get("/api/v1/admin/roles?at=" + enc(t.node())), null));
        d.add(new Addressed("admin directory", Kind.NODE, t -> Request.get("/api/v1/admin/directory?under=" + enc(t.node())), null));
        d.add(new Addressed("volume owner", Kind.VOLUME_ID, t -> Request.get("/api/v1/volumes/" + t.nodeId() + "/owner"), null));
        d.add(new Addressed("volume owner set", Kind.VOLUME_ID, t -> Request.put("/api/v1/volumes/" + t.nodeId() + "/owner", "{\"person\":\"rita\"}"),
                t -> Request.put("/api/v1/volumes/" + t.nodeId() + "/owner", "{\"person\":\"rita\",\"group\":\"rates-desk\"}")));
        d.add(new Addressed("access who", Kind.NODE, t -> Request.get("/api/v1/access/who?node=" + enc(t.node())),
                t -> Request.get("/api/v1/access/who?node=" + enc(t.node()) + "&limit=many")));
        d.add(new Addressed("access why", Kind.NODE, t -> Request.get("/api/v1/access/why?principal=rita&node=" + enc(t.node())),
                t -> Request.get("/api/v1/access/why?principal=rita&node=" + enc(t.node()) + "&permission=FLY")));
        d.add(new Addressed("access what", Kind.NODE, t -> Request.get("/api/v1/access/what?principal=rita&under=" + enc(t.node())), null));
        d.add(new Addressed("hold shelf list", Kind.NODE, t -> Request.get("/api/v1/holdshelf?under=" + enc(t.node())), null));
        d.add(new Addressed("hold shelf open", Kind.HOLD, t -> Request.get("/api/v1/holdshelf/" + t.hold()), null));
        d.add(new Addressed("hold shelf resolve", Kind.HOLD, t -> Request.post("/api/v1/holdshelf/" + t.hold() + "/release", "{\"reason\":\"Resolved by the probe.\"}"),
                t -> Request.post("/api/v1/holdshelf/" + t.hold() + "/release", "{}")));
        d.add(new Addressed("break-glass request", Kind.NODE, t -> Request.post("/api/v1/break-glass", "{\"node\":" + q(t.node())
                + ",\"reason\":\"REASONKESTREL the probe asks for a read.\"}"), t -> Request.post("/api/v1/break-glass", "{\"node\":" + q(t.node()) + ",\"mode\":\"SIDEWAYS\"}")));
        d.add(new Addressed("retention binding", Kind.NODE, t -> Request.post("/api/v1/retention/bindings", "{\"node\":" + q(t.node()) + ",\"schedule\":" + q(schedule)
                + ",\"reason\":\"Bind it here for the probe.\"}"), t -> Request.post("/api/v1/retention/bindings", "{\"node\":" + q(t.node()) + ",\"schedule\":\"nope\"}")));
        d.add(new Addressed("retention events", Kind.NODE, t -> Request.get("/api/v1/retention/events?volume=" + enc(t.node())), null));
        d.add(new Addressed("retention event record", Kind.NODE, t -> Request.post("/api/v1/retention/events", "{\"volume\":" + q(t.node())
                + ",\"concept\":\"urn:concept:v11-closed\",\"occurredOn\":\"2026-01-02\"}"), t -> Request.post("/api/v1/retention/events", "{\"volume\":" + q(t.node())
                + ",\"concept\":\"not an iri\",\"occurredOn\":\"yesterday\"}")));
        d.add(new Addressed("workflow binding", Kind.NODE, t -> Request.get("/api/v1/workflows/bindings?node=" + enc(t.node())), null));
        d.add(new Addressed("workflow bind", Kind.NODE, t -> Request.post("/api/v1/workflows/bindings", "{\"node\":" + q(t.node()) + ",\"definition\":" + q(definition)
                + ",\"reason\":\"Review it here for the probe.\"}"), t -> Request.post("/api/v1/workflows/bindings", "{\"node\":" + q(t.node()) + ",\"definition\":\"nope\"}")));
        d.add(new Addressed("ontology bindings", Kind.NODE, t -> Request.get("/api/v1/stacks/ontologies?at=" + enc(t.node())), null));
        d.add(new Addressed("shelf pin", Kind.NODE, t -> Request.post("/api/v1/shelves/" + shelf + "/members", "{\"members\":[{\"node\":" + q(t.node())
                + ",\"effect\":\"INCLUDE\",\"pinnedEditionNo\":1}]}"), t -> Request.post("/api/v1/shelves/" + shelf + "/members", "{\"members\":[{\"node\":" + q(t.node())
                + ",\"effect\":\"SIDEWAYS\"}]}")));
        d.add(new Addressed("shelf rule preview", Kind.NODE, t -> Request.post("/api/v1/shelves/rules/preview", "{\"rule\":{\"under\":[" + q(t.node()) + "]}}"), null));
        d.add(new Addressed("domain kg", Kind.NODE, t -> Request.post("/api/v1/graph/kgs", "{\"slug\":\"v11-probe\",\"displayName\":\"Probe\",\"node\":" + q(t.node())
                + ",\"reason\":\"A KG for the probe.\"}"), null));
        d.add(new Addressed("search under", Kind.NODE, t -> Request.post("/api/v1/search", "{\"query\":\"VaR limit\",\"under\":" + q(t.node()) + "}"),
                t -> Request.post("/api/v1/search", "{\"query\":\"VaR limit\",\"under\":" + q(t.node()) + ",\"limit\":-1}")));
        d.add(new Addressed("facts under", Kind.NODE, t -> Request.get("/api/v1/facts?under=" + enc(t.node())),
                t -> Request.get("/api/v1/facts?under=" + enc(t.node()) + "&min=lots")));
        d.add(new Addressed("graph node under", Kind.NODE, t -> Request.get("/api/v1/graph/node?iri=" + enc("urn:desk:v11-wall") + "&under=" + enc(t.node())), null));
        d.add(new Addressed("neighbourhood under", Kind.NODE, t -> Request.get("/api/v1/graph/neighbourhood?iri=" + enc("urn:desk:v11-wall") + "&under=" + enc(t.node())),
                null));
        d.add(new Addressed("shelves under", Kind.NODE, t -> Request.get("/api/v1/shelves?under=" + enc(t.node())), null));
        d.add(new Addressed("feed under", Kind.NODE, t -> Request.get("/api/v1/feed?under=" + enc(t.node())), null));
        // by card id
        d.add(new Addressed("content", Kind.CARD, t -> Request.get("/api/v1/editions/" + t.card() + "/content"),
                t -> Request.get("/api/v1/editions/" + t.card() + "/content?validAt=yesterday")));
        d.add(new Addressed("extracts", Kind.CARD, t -> Request.get("/api/v1/editions/" + t.card() + "/extracts"), null));
        d.add(new Addressed("tables", Kind.CARD, t -> Request.get("/api/v1/editions/" + t.card() + "/tables"),
                t -> Request.get("/api/v1/editions/" + t.card() + "/tables?format=gif")));
        d.add(new Addressed("table 1", Kind.CARD, t -> Request.get("/api/v1/editions/" + t.card() + "/tables/1"),
                t -> Request.get("/api/v1/editions/" + t.card() + "/tables/zero")));
        d.add(new Addressed("verify", Kind.CARD, t -> Request.get("/api/v1/editions/" + t.card() + "/verify"), null));
        d.add(new Addressed("affected", Kind.CARD, t -> Request.get("/api/v1/editions/" + t.card() + "/affected"), null));
        d.add(new Addressed("extract3", Kind.CARD, t -> Request.post("/api/v1/editions/" + t.card() + "/extract3", "{}"), null));
        d.add(new Addressed("ripple", Kind.CARD, t -> Request.get("/api/v1/ripples/" + t.card()), null));
        return d;
    }

    /** The parent listings of {@code w1p}: the child must not be named or counted. */
    static List<Function<String, Request>> parentListings() {
        return List.of(p -> Request.get("/api/v1/stacks?under=" + enc(p)), p -> Request.get("/api/v1/admin/directory?under=" + enc(p)));
    }

    /**
     * Judges every addressed door for one caller: the hidden target against the missing one, then each malformed request against the missing
     * thing's well-formed one where the caller lacks the right (it must be the missing thing's 404, never 400).
     */
    static List<Judged> judge(Door door, DataSource ds, String who, Target hidden, Target missing, List<Addressed> doors) throws Exception {
        List<Judged> out = new ArrayList<>();
        for (Addressed a : doors) {
            String hs = hidden.spelling(a.kind()), ms = missing.spelling(a.kind());
            if (hs == null || ms == null) {
                continue;                                   // the target has no such thing (no hold of it on the Hold Shelf): not asked
            }
            Asked h = ask(door, ds, who, a.build().apply(hidden));
            Asked m = ask(door, ds, who, a.build().apply(missing));
            List<String> diff = new ArrayList<>(same(h, m, hs, ms));
            if (a.malformed() != null && m.reply().status() == 404) {
                Asked hm = ask(door, ds, who, a.malformed().apply(hidden));
                Asked mm = ask(door, ds, who, a.malformed().apply(missing));
                for (String x : same(hm, mm, hs, ms)) {
                    diff.add("malformed: " + x);
                }
                if (hm.reply().status() == 400) {
                    diff.add("malformed: the hidden thing answered 400, not the missing thing's 404: " + hm.reply().detail());
                }
            }
            if (!diff.isEmpty()) {
                out.add(new Judged(a.name() + " (" + a.build().apply(hidden).method() + ")", diff));
            }
        }
        return out;
    }

    /** The failing doors written whole, one a line, for an assertion message. */
    static String report(String who, List<Judged> failed) {
        StringBuilder b = new StringBuilder(who + ": " + failed.size() + " door(s) tell the hidden thing from the missing one:");
        for (Judged j : failed) {
            b.append("\n  - ").append(j.door()).append(": ").append(String.join("; ", j.differences()));
        }
        return b.toString();
    }

    // ------------------------------------------------------------------------------------------------------------------------ query doors

    /** A query door: its name and its request (the canary word, the walled title, or none, filled in by the caller). */
    record Query(String name, Request request) {
    }

    /**
     * The query doors (design §3) for a word and a phrase only the hidden thing holds, and the Edition graph IRI and fact subject of it:
     * search on every route (lexical word, phrase, vector with the hidden passage's own text, hybrid, a carved scope), stats, SPARQL (the
     * literal, a count over all graphs, {@code GRAPH ?g}), the graph reads, facts, the feed and its snapshot, tasks, notices, acquisitions,
     * changes, audit, the lake's audit and the reading rooms' lists. A Shelf's members and the Librarian are added by the class, which owns
     * the Shelf. {@code library} names the lake's Library for its audit door.
     */
    static List<Query> queries(String word, String phrase, String passage, String subject, String carvedUnder, String library) {
        List<Query> d = new ArrayList<>();
        d.add(new Query("search lexical word", Request.post("/api/v1/search", "{\"query\":" + q(word) + ",\"modes\":[\"lexical\"]}")));
        d.add(new Query("search phrase", Request.post("/api/v1/search", "{\"query\":" + q("\"" + phrase + "\"") + ",\"modes\":[\"lexical\"]}")));
        d.add(new Query("search vector", Request.post("/api/v1/search", "{\"query\":" + q(passage) + ",\"modes\":[\"vector\"]}")));
        d.add(new Query("search graph", Request.post("/api/v1/search", "{\"query\":" + q(word) + ",\"modes\":[\"graph\"]}")));
        d.add(new Query("search hybrid", Request.post("/api/v1/search", "{\"query\":" + q(word) + "}")));
        if (carvedUnder != null) {
            d.add(new Query("search carved", Request.post("/api/v1/search", "{\"query\":" + q(word) + ",\"under\":" + q(carvedUnder) + "}")));
        }
        d.add(new Query("search as of", Request.post("/api/v1/search", "{\"query\":" + q(word) + ",\"validAt\":" + q(java.time.Instant.now().minusSeconds(30).toString())
                + "}")));
        d.add(new Query("sparql literal", Request.post("/api/v1/graph/query", "{\"query\":" + q("SELECT ?s ?p WHERE { ?s ?p ?o FILTER(CONTAINS(STR(?o), "
                + q(word) + ")) }") + "}")));
        d.add(new Query("sparql count", Request.post("/api/v1/graph/query", "{\"query\":\"SELECT (COUNT(*) AS ?n) WHERE { GRAPH ?g { ?s ?p ?o } }\"}")));
        d.add(new Query("sparql graphs", Request.post("/api/v1/graph/query", "{\"query\":\"SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s ?p ?o } }\"}")));
        d.add(new Query("graph node", Request.get("/api/v1/graph/node?iri=" + enc(subject))));
        d.add(new Query("graph neighbourhood", Request.get("/api/v1/graph/neighbourhood?iri=" + enc(subject) + "&hops=2")));
        d.add(new Query("graph expand", Request.get("/api/v1/graph/expand?iri=" + enc(subject))));
        d.add(new Query("graph kgs", Request.get("/api/v1/graph/kgs")));
        d.add(new Query("facts", Request.get("/api/v1/facts")));
        d.add(new Query("facts as of", Request.get("/api/v1/facts?validAt=" + enc(java.time.Instant.now().minusSeconds(30).toString()))));
        d.add(new Query("feed", Request.get("/api/v1/feed")));
        d.add(new Query("feed snapshot", Request.get("/api/v1/feed/snapshot")));
        d.add(new Query("tasks", Request.get("/api/v1/tasks")));
        d.add(new Query("notices", Request.get("/api/v1/notices")));
        d.add(new Query("acquisitions", Request.get("/api/v1/acquisitions")));
        d.add(new Query("admin changes", Request.get("/api/v1/admin/changes")));
        d.add(new Query("admin audit", Request.get("/api/v1/admin/audit")));
        d.add(new Query("admin audit privileged", Request.get("/api/v1/admin/audit/privileged")));
        if (library != null) {
            d.add(new Query("lake audit", Request.get("/api/v1/lake/audit?library=" + enc(library))));
        }
        d.add(new Query("reading rooms", Request.get("/api/v1/reading-rooms")));
        d.add(new Query("reading room answers", Request.get("/api/v1/reading-rooms/answers")));
        d.add(new Query("retention bindings", Request.get("/api/v1/retention/bindings")));
        d.add(new Query("workflow runs", Request.get("/api/v1/workflows/runs")));
        d.add(new Query("dsar cases", Request.get("/api/v1/dsar/cases")));
        d.add(new Query("holds", Request.get("/api/v1/holds")));
        d.add(new Query("dispositions", Request.get("/api/v1/dispositions")));
        d.add(new Query("walls", Request.get("/api/v1/walls")));
        d.add(new Query("crossings unreviewed", Request.get("/api/v1/walls/crossings/unreviewed")));
        d.add(new Query("break-glass unreviewed", Request.get("/api/v1/break-glass/unreviewed")));
        d.add(new Query("admin people", Request.get("/api/v1/admin/people")));
        return d;
    }

    /** The installation totals (design §3): rows of the whole installation by design, asked in twin worlds and recorded as {@code r-totals}. */
    static final List<Request> TOTALS = List.of(Request.get("/api/v1/search/status"), Request.get("/api/v1/search/indexing"),
            Request.get("/api/v1/health/ready"), Request.get("/api/v1/health/live"), Request.get("/api/v1/cluster"));

    // ------------------------------------------------------------------------------------------------------------------------ coverage

    /** The parameter, path-variable and body-component names that make a door one that takes a node, Volume, card or query. */
    static final Set<String> ADDRESSING = Set.of("volume", "node", "under", "card", "cardId", "at", "parent", "newParent", "nodes", "cards", "query", "iri",
            "home", "versionIri", "edition", "library");

    /**
     * The doors that take a node, Volume, card or query and are deliberately not in the table, each with its reason (design §3: "a stated
     * exclusion list"). A door that is neither in the table nor here fails {@link #uncovered}.
     */
    static final Map<String, String> EXCLUDED = excluded();

    private static Map<String, String> excluded() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("POST /api/v1/acquisitions", "the publish door under its second name; asked as POST /api/v1/editions");
        m.put("GET /api/v1/feed", "asked by the feed query door and the feed-under door (both produces)");
        m.put("DELETE /api/v1/feed", "closes the caller's own cursor; names no node");
        m.put("GET /api/v1/feed/snapshot", "a query door");
        m.put("POST /api/v1/search", "a query door and the search-under door");
        m.put("POST /api/v1/search/stats", "an administrative build at a node the caller manages; a query door in the twin worlds");
        m.put("POST /api/v1/graph/query", "a query door (SPARQL)");
        m.put("GET /api/v1/graph/expand", "a query door");
        m.put("GET /api/v1/graph/neighbourhood", "a query door and the neighbourhood-under door");
        m.put("GET /api/v1/graph/node", "a query door and the graph-node-under door");
        m.put("GET /api/v1/facts", "a query door and the facts-under door");
        m.put("GET /api/v1/shelves", "the shelves-under door");
        m.put("POST /api/v1/shelves", "makes a Shelf at the caller's home; a home inside a wall is the missing node by the same scope");
        m.put("PATCH /api/v1/shelves/{id}", "a Shelf the caller owns; its rule is judged by the rule preview door");
        m.put("DELETE /api/v1/shelves/{id}/members", "the reverse of the pin; asked by the pin door");
        m.put("POST /api/v1/shelves/{id}/proposals", "a Shelf the caller owns; its home is judged like the Shelf's");
        m.put("POST /api/v1/shelves/rules/validate", "validates a rule's syntax and names no node's content");
        m.put("GET /api/v1/shelves/{id}/members", "a query door, added by the class that owns the Shelf");
        m.put("POST /api/v1/reading-rooms/{shelfId}/ask", "a query door, added by the class that owns the Shelf");
        m.put("GET /api/v1/ontologies/edition", "an ontology Edition by its version IRI, not a content card");
        m.put("POST /api/v1/ontologies", "publishes an ontology Edition; names no content node");
        m.put("POST /api/v1/stacks/ontologies/preview", "a preview of a binding at a node; judged by the ontology bindings door");
        m.put("PUT /api/v1/stacks/ontologies", "a binding at a node; judged by the ontology bindings door");
        m.put("DELETE /api/v1/stacks/ontologies", "an unbinding at a node; judged by the ontology bindings door");
        m.put("PUT /api/v1/graph/kgs/{slug}/routes", "a KG by its slug; the review family asks it while an Edition is held");
        m.put("PUT /api/v1/lake/protection", "an administrative setting at a Library");
        m.put("GET /api/v1/lake/protection", "an installation total (r-totals)");
        m.put("GET /api/v1/lake/audit", "a query door");
        m.put("PUT /api/v1/embed-policies", "an administrative setting at a node");
        m.put("GET /api/v1/embed-policies", "administrative settings, no content");
        m.put("PUT /api/v1/llm/policies", "an administrative setting at a node");
        m.put("GET /api/v1/llm/policy", "an administrative setting at a node, no content");
        m.put("PUT /api/v1/llm/budgets", "an administrative setting at a node");
        m.put("GET /api/v1/llm/budgets", "administrative settings, no content");
        m.put("POST /api/v1/llm/reextract", "an administrative job at a node the caller manages");
        m.put("PUT /api/v1/search/indexing", "an administrative setting at a node");
        m.put("GET /api/v1/search/indexing", "an installation total (r-totals)");
        m.put("POST /api/v1/search/reindex", "an administrative job");
        m.put("POST /api/v1/search/models/{id}/drop-vectors", "an administrative job; the hold family asks it");
        m.put("POST /api/v1/search/models/{id}/reindex", "an administrative job; the review family asks it");
        m.put("POST /api/v1/admin/roles/assignments", "a role at a node; maker-checker, names no content");
        m.put("POST /api/v1/admin/settings/changes", "an installation setting");
        m.put("POST /api/v1/walls", "the wall family's own door (w6)");
        m.put("POST /api/v1/walls/{id}/nodes", "the wall family's own door (w6)");
        m.put("POST /api/v1/walls/{id}/nodes/remove", "the wall family's own door (w10)");
        m.put("POST /api/v1/holds", "the hold family's own door (h5)");
        m.put("POST /api/v1/holds/{id}/scopes", "the hold family's own door (h5)");
        m.put("POST /api/v1/erasures", "the dsar and erasure families' own door (d1, t4e)");
        m.put("POST /api/v1/retention/schedules", "names no node");
        m.put("POST /api/v1/erasures/{id}/editions/{card}/destroy", "the erasure family's own door (e4, e6), named by an approved erasure");
        m.put("POST /api/v1/models/cards/{id}/versions", "a model card's document; no content node");
        m.put("POST /api/v1/search/models", "proposes a search model; an installation setting");
        m.put("POST /api/v1/search/models/{id}/use", "switches the search model; an installation setting");
        m.put("GET /api/v1/admin/people", "a query door");
        m.put("GET /api/v1/exams/runs", "Library Exam runs; no content node");
        m.put("POST /api/v1/exams/{id}/runs", "a Library Exam; no content node");
        m.put("POST /api/v1/models/cards", "a model card; no content node");
        m.put("POST /api/v1/auth/login", "a sign-in");
        m.put("POST /api/v1/auth/sessions", "a sign-in");
        m.put("POST /api/v1/auth/oidc/start", "a sign-in");
        m.put("POST /api/v1/auth/oidc/finish", "a sign-in");
        m.put("POST /api/v1/admin/people", "makes a principal in a Library; names no content node");
        m.put("POST /api/v1/admin/scim/provisioners", "a SCIM client");
        m.put("POST /api/v1/mcp", "the MCP door, asked by the class with a port (get_edition)");
        m.put("GET /api/v1/mcp", "the MCP door's stream");
        return java.util.Collections.unmodifiableMap(m);
    }

    /** "METHOD path" for each door of the table, as the server's mappings write them. */
    static Set<String> tabled() {
        Set<String> out = new TreeSet<>();
        out.addAll(List.of("GET /api/v1/editions", "GET /api/v1/catalog/editions", "POST /api/v1/editions", "GET /api/v1/editions/diff", "GET /api/v1/stacks",
                "GET /api/v1/stacks/{volume}/ticks", "PATCH /api/v1/stacks", "POST /api/v1/stacks", "POST /api/v1/stacks/move", "GET /api/v1/admin/directory",
                "GET /api/v1/volumes/{id}/owner", "PUT /api/v1/volumes/{id}/owner", "GET /api/v1/access/who", "GET /api/v1/access/why", "GET /api/v1/access/what",
                "GET /api/v1/holdshelf", "GET /api/v1/holdshelf/{holdId}", "POST /api/v1/holdshelf/{holdId}/release", "POST /api/v1/break-glass",
                "POST /api/v1/retention/bindings", "GET /api/v1/retention/bindings", "GET /api/v1/retention/events", "POST /api/v1/retention/events",
                "GET /api/v1/workflows/bindings", "POST /api/v1/workflows/bindings", "GET /api/v1/stacks/ontologies", "POST /api/v1/shelves/{id}/members",
                "POST /api/v1/shelves/rules/preview", "POST /api/v1/graph/kgs", "GET /api/v1/editions/{card}/content", "GET /api/v1/editions/{card}/extracts",
                "GET /api/v1/editions/{card}/tables", "GET /api/v1/editions/{card}/tables/{n}", "GET /api/v1/editions/{card}/verify",
                "GET /api/v1/editions/{card}/affected", "POST /api/v1/editions/{card}/extract3", "GET /api/v1/ripples/{cardId}"));
        return out;
    }

    /**
     * The server's {@code /api/v1} mappings that take a node, Volume, card or query and are in neither the table nor {@link #EXCLUDED}: empty
     * when the table is whole. A door takes one when a path variable, a request parameter or a component of its body record has one of the
     * {@link #ADDRESSING} names, or its body is free JSON ({@code JsonNode}, read whole).
     */
    static List<String> uncovered(RequestMappingHandlerMapping mapping) {
        Set<String> known = new TreeSet<>(tabled());
        // SCIM provisions people and groups for an identity provider; it names no content node (all of /api/v1/scim/v2)
        known.addAll(EXCLUDED.keySet());
        List<String> out = new ArrayList<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mapping.getHandlerMethods().entrySet()) {
            RequestMappingInfo info = e.getKey();
            if (!addressing(e.getValue())) {
                continue;
            }
            Set<String> methods = new TreeSet<>();
            info.getMethodsCondition().getMethods().forEach(m -> methods.add(m.name()));
            if (methods.isEmpty()) {
                methods.add("GET");
            }
            for (String pattern : info.getPatternValues()) {
                if (!pattern.startsWith("/api/v1/") || pattern.startsWith("/api/v1/scim/")) {
                    continue;
                }
                for (String m : methods) {
                    String key = m + " " + pattern;
                    if (!known.contains(key)) {
                        out.add(key + " (" + e.getValue().getMethod().getDeclaringClass().getSimpleName() + "." + e.getValue().getMethod().getName() + ")");
                    }
                }
            }
        }
        return out.stream().sorted().distinct().toList();
    }

    private static boolean addressing(HandlerMethod h) {
        for (MethodParameter p : h.getMethodParameters()) {
            RequestParam rp = p.getParameterAnnotation(RequestParam.class);
            if (rp != null && ADDRESSING.contains(name(rp.name(), rp.value(), p))) {
                return true;
            }
            PathVariable pv = p.getParameterAnnotation(PathVariable.class);
            if (pv != null && ADDRESSING.contains(name(pv.name(), pv.value(), p))) {
                return true;
            }
            if (p.hasParameterAnnotation(RequestBody.class)) {
                Class<?> type = p.getParameterType();
                if (JsonNode.class.isAssignableFrom(type)) {
                    return true;
                }
                if (type.isRecord()) {
                    for (RecordComponent rc : type.getRecordComponents()) {
                        if (ADDRESSING.contains(rc.getName())) {
                            return true;
                        }
                    }
                }
            }
            if (jakarta.servlet.http.HttpServletRequest.class.isAssignableFrom(p.getParameterType())) {
                return true;                                // reads its own body (the search, the publish): it may take anything
            }
        }
        return false;
    }

    private static String name(String name, String value, MethodParameter p) {
        if (name != null && !name.isEmpty()) {
            return name;
        }
        if (value != null && !value.isEmpty()) {
            return value;
        }
        String n = p.getParameterName();
        return n == null ? "" : n;
    }

    /** Every text value of a JSON tree joined, for searching (the answer's own text, not its keys). */
    static String texts(JsonNode n) {
        StringBuilder b = new StringBuilder();
        if (n.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = n.fields(); it.hasNext();) {
                b.append(texts(it.next().getValue())).append(' ');
            }
        } else if (n.isArray()) {
            n.forEach(x -> b.append(texts(x)).append(' '));
        } else if (n.isValueNode()) {
            b.append(n.asText());
        }
        return b.toString();
    }
}
