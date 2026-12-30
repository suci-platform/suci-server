// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.changes.AdminChangesController;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.llm.Hashes;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgAudit;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Model cards. Reading needs model.approve, exam.run or audit.read over the installation; writing and proposing need exam.run; approving is
 * the change's (model.approve, on {@code /admin/approvals}). Cards name no document, so there is nothing here to hide beyond the door.
 */
@RestController
public class ModelCardsController {

    /** A card the server ships, loaded with {@code {"builtin": name}}. */
    private static final Pattern BUILTIN = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");
    private static final String CARD_COLUMNS = "model_card_id, model, version, kind, state, card_sha256, model_sha256, lock_entry_sha256, created_by, "
            + "created_at, proposed_by, proposed_at, approved_by, approved_at, retired_by, retired_at, card::text";

    private final DataSource ds;
    private final Authority authority;
    private final Entitlements entitlements;
    private final PgAudit audit;
    private final PgAdminChanges changes;
    private final ObjectMapper json;

    public ModelCardsController(DataSource ds, Authority authority, Entitlements entitlements, PgAudit audit, PgAdminChanges changes, ObjectMapper json) {
        this.ds = ds;
        this.authority = authority;
        this.entitlements = entitlements;
        this.audit = audit;
        this.changes = changes;
        this.json = json;
    }

    /** @param action {@code approve} (the default) or {@code retire} */
    public record Proposal(String action, String reason) {
    }

    @GetMapping("/api/v1/models/cards")
    public Map<String, Object> list(@RequestParam(name = "model", required = false) String model, @RequestParam(name = "state", required = false) String state,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        reader(p);
        return Map.of("cards", Tx.run(ds, c -> cards(c, "(?::text IS NULL OR model = ?) AND (?::text IS NULL OR state = ?)", model, model, state, state)));
    }

    @GetMapping("/api/v1/models/cards/{id}")
    public Map<String, Object> one(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        reader(p);
        UUID card = id(id);
        return Tx.run(ds, c -> {
            Map<String, Object> out = view(c, card);
            out.put("examRuns", runs(c, (String) out.get("cardSha256")));
            return out;
        });
    }

    @GetMapping("/api/v1/models/cards/{id}/versions")
    public Map<String, Object> versions(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        reader(p);
        UUID card = id(id);
        return Tx.run(ds, c -> Map.of("cards", cards(c, "model = ?", find(c, card).model())));
    }

    @PostMapping("/api/v1/models/cards")
    public ResponseEntity<Map<String, Object>> create(@RequestBody JsonNode body, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = writer(p);
        CardDocument doc = document(body);
        return written(who, doc, null);
    }

    @PostMapping("/api/v1/models/cards/{id}/versions")
    public ResponseEntity<Map<String, Object>> version(@PathVariable("id") String id, @RequestBody JsonNode body,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = writer(p);
        UUID of = id(id);
        return written(who, document(body), of);
    }

    @PostMapping("/api/v1/models/cards/{id}/propose")
    public ResponseEntity<Map<String, Object>> propose(@PathVariable("id") String id, @RequestBody Proposal r,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = writer(p);
        UUID cardId = id(id);
        String action = r.action() == null || r.action().isBlank() ? "approve" : r.action();
        if (!action.equals("approve") && !action.equals("retire") || r.reason() == null || r.reason().isBlank()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "The request gives a reason and an action of approve or retire.");
        }
        String kind = action.equals("approve") ? CardApproveChange.KIND : CardRetireChange.KIND;
        // the state moves first, so the basis the store takes is the state the approver will find
        UUID change = AdminChangesController.call(() -> Tx.run(ds, c -> {
            CardChanges.Card card = CardChanges.find(c, cardId, true).orElseThrow(() -> notFound(cardId));
            boolean approve = kind.equals(CardApproveChange.KIND);
            if (approve ? !card.state().equals("DRAFT") && !card.state().equals("PROPOSED") : card.state().equals("RETIRED")) {
                throw new SuciException(ErrorCode.CONFLICT, "The model card is " + card.state() + ", so it cannot be proposed to " + action + ".");
            }
            if (open(c, kind, cardId)) {
                throw new SuciException(ErrorCode.CONFLICT, "A change to " + action + " this model card is already waiting.");
            }
            if (approve && card.state().equals("DRAFT")) {
                CardChanges.exec(c, "UPDATE model_cards SET state = 'PROPOSED', proposed_by = ?, proposed_at = now() WHERE model_card_id = ?", who, cardId);
            }
            return changes.propose(c, kind, CardChanges.payload(card), r.reason(), who);
        }));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changeId", change);
        out.put("kind", kind);
        out.put("state", "PROPOSED");
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    /** A new version of {@code of}'s model, or the first of the document's model when {@code of} is null. */
    private ResponseEntity<Map<String, Object>> written(String who, CardDocument doc, UUID of) {
        Map<String, Object> out = Tx.run(ds, c -> {
            // one writer of a model at a time, so versions are numbered without a clash
            CardChanges.exec(c, "SELECT pg_advisory_xact_lock(hashtext(?))", "suci-model-card:" + doc.model());
            if (of != null) {
                CardChanges.Card from = find(c, of);
                if (!from.model().equals(doc.model()) || !from.kind().equals(doc.kind())) {
                    throw new SuciException(ErrorCode.BAD_REQUEST, "A new version keeps the model and the kind of the card it follows.");
                }
            }
            int latest;
            try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(max(version), 0) FROM model_cards WHERE model = ?")) {
                ps.setString(1, doc.model());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    latest = rs.getInt(1);
                }
            }
            if (of == null && latest > 0) {
                throw new SuciException(ErrorCode.CONFLICT, "The model " + doc.model() + " has a card; add a version to it.");
            }
            String card = doc.canonical(latest + 1);
            UUID id = UUID.randomUUID();
            CardChanges.exec(c, "INSERT INTO model_cards (model_card_id, model, version, kind, lock_entry, lock_entry_sha256, model_sha256, intended_use, "
                    + "out_of_scope_use, limits, training_data, risk_tier, owner, monitoring, human_oversight, languages, usages, card, card_sha256, created_by) "
                    + "VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?)", id, doc.model(), latest + 1, doc.kind(),
                    doc.lockEntryJson(), doc.lockEntrySha256(), doc.modelSha256(), doc.intendedUse(), doc.outOfScopeUse(), doc.limits(), doc.trainingData(),
                    doc.riskTier(), doc.owner(), doc.monitoring(), doc.humanOversight(), languages(c, doc.languages()), languages(c, doc.usages()), card,
                    Hashes.sha256(card), who);
            return view(c, id);
        });
        audit.record(who, "model.card.create", doc.model() + " " + out.get("version"), "ALLOWED", false);
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    private static java.sql.Array languages(Connection c, List<String> languages) throws SQLException {
        return languages == null ? null : c.createArrayOf("text", languages.toArray());
    }

    private CardDocument document(JsonNode body) {
        JsonNode n = body;
        if (body != null && body.size() == 1 && body.path("builtin").isTextual()) {
            n = builtin(body.get("builtin").asText());
        }
        try {
            return CardDocument.parse(n);
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, e.getMessage());
        }
    }

    private JsonNode builtin(String name) {
        if (BUILTIN.matcher(name).matches()) {
            try (InputStream in = ModelCardsController.class.getResourceAsStream("/model-cards/" + name + ".json")) {
                if (in != null) {
                    return json.readTree(in);
                }
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new SuciException(ErrorCode.NOT_FOUND, "There is no built-in model card " + name + ".");
    }

    private void reader(Principal p) {
        String who = entitlements.requireUser(p);
        if (!authority.holds(who, CardChanges.APPROVE_PERMISSION, null) && !authority.holds(who, CardChanges.PROPOSE_PERMISSION, null)
                && !authority.holds(who, "audit.read", null)) {
            audit.record(who, "model.card.read", "model cards", "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "Model cards need model.approve, exam.run or audit.read over the whole installation.");
        }
    }

    private String writer(Principal p) {
        String who = entitlements.requireUser(p);
        if (!authority.holds(who, CardChanges.PROPOSE_PERMISSION, null)) {
            audit.record(who, "model.card.write", "model cards", "DENIED", false);
            throw new SuciException(ErrorCode.FORBIDDEN, "Writing and proposing model cards needs exam.run over the whole installation.");
        }
        return who;
    }

    private static boolean open(Connection c, String kind, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM admin_changes WHERE kind = ? AND state = 'PROPOSED' AND expires_at > now() "
                + "AND payload->>'card' = ?")) {
            ps.setString(1, kind);
            ps.setString(2, card.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static CardChanges.Card find(Connection c, UUID id) throws SQLException {
        return CardChanges.find(c, id, false).orElseThrow(() -> notFound(id));
    }

    private static SuciException notFound(Object id) {
        return new SuciException(ErrorCode.NOT_FOUND, "There is no model card " + id + ".");
    }

    private static UUID id(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw notFound(s);
        }
    }

    private Map<String, Object> view(Connection c, UUID id) throws SQLException {
        List<Map<String, Object>> one = cards(c, "model_card_id = ?", id);
        if (one.isEmpty()) {
            throw notFound(id);
        }
        return one.getFirst();
    }

    private List<Map<String, Object>> cards(Connection c, String where, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + CARD_COLUMNS + " FROM model_cards WHERE " + where + " ORDER BY model, version")) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                List<Map<String, Object>> out = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("cardId", rs.getString(1));
                    m.put("model", rs.getString(2));
                    m.put("version", rs.getInt(3));
                    m.put("kind", rs.getString(4));
                    m.put("state", rs.getString(5));
                    m.put("cardSha256", rs.getString(6));
                    m.put("modelSha256", rs.getString(7));
                    m.put("lockEntrySha256", rs.getString(8));
                    m.put("createdBy", rs.getString(9));
                    m.put("createdAt", instant(rs, 10));
                    m.put("proposedBy", rs.getString(11));
                    m.put("proposedAt", instant(rs, 12));
                    m.put("approvedBy", rs.getString(13));
                    m.put("approvedAt", instant(rs, 14));
                    m.put("retiredBy", rs.getString(15));
                    m.put("retiredAt", instant(rs, 16));
                    try {
                        m.put("card", json.readTree(rs.getString(17)));
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException(e);
                    }
                    out.add(m);
                }
                return out;
            }
        }
    }

    private static String instant(ResultSet rs, int column) throws SQLException {
        var t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant().toString();
    }

    /** The runs that tested exactly this card; never a report, which needs READ on the exam's Library. */
    private static List<Map<String, Object>> runs(Connection c, String sha) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT run_id, exam_id, exam_version, exam_kind, state, queued_at, finished_at FROM exam_runs "
                + "WHERE model_card_sha256 = ? ORDER BY queued_at DESC, run_id")) {
            ps.setString(1, sha);
            try (ResultSet rs = ps.executeQuery()) {
                List<Map<String, Object>> out = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("runId", rs.getString(1));
                    m.put("examId", rs.getString(2));
                    m.put("examVersion", rs.getString(3));
                    m.put("kind", rs.getString(4));
                    m.put("state", rs.getString(5));
                    m.put("queuedAt", instant(rs, 6));
                    m.put("finishedAt", instant(rs, 7));
                    out.add(m);
                }
                return out;
            }
        }
    }
}
