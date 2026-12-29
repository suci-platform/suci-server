// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.ash.suci.core.identity.Tokens;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** What the model card tests share: cards written over HTTP, and the passing exam run the exam harness will one day write. */
public final class CardFixture {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final MockMvc mvc;
    private final String url, user, pw, secret;

    public CardFixture(MockMvc mvc, String url, String user, String pw, String secret) {
        this.mvc = mvc;
        this.url = url;
        this.user = user;
        this.pw = pw;
        this.secret = secret;
    }

    public String bearer(String sub) {
        return "Bearer " + Tokens.mint(sub, List.of(), Instant.now().plusSeconds(60), secret.getBytes(StandardCharsets.UTF_8));
    }

    public String sql(String query, Object... args) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, user, pw); PreparedStatement ps = c.prepareStatement(query)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            if (!ps.execute()) {
                return null;
            }
            try (ResultSet rs = ps.getResultSet()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public JsonNode body(ResultActions a) throws Exception {
        return JSON.readTree(a.andReturn().getResponse().getContentAsByteArray());
    }

    public ResultActions send(String who, String path, String json) throws Exception {
        var r = post(path).header("Authorization", bearer(who));
        return mvc.perform(json == null ? r : r.contentType(MediaType.APPLICATION_JSON).content(json));
    }

    public ResultActions propose(String who, String card, String action) throws Exception {
        return send(who, "/api/v1/models/cards/" + card + "/propose", "{\"action\":\"" + action + "\",\"reason\":\"validation is complete\"}");
    }

    public ResultActions approve(String who, String change) throws Exception {
        return send(who, "/api/v1/admin/changes/" + change + "/approve", "{\"note\":\"checked\"}");
    }

    /** A card document for a model whose {@code model.onnx} has this hash. */
    public static String card(String model, String kind, String role, String file, String sha) {
        ObjectNode n = JSON.createObjectNode().put("model", model).put("kind", kind).put("intendedUse", "Testing.").put("outOfScopeUse", "Everything else.")
                .put("limits", "None known.").put("trainingData", "Synthetic.").put("riskTier", "LOW").put("owner", "Model risk")
                .put("monitoring", "Exams.").put("humanOversight", "A validator.");
        ObjectNode e = n.putObject("lockEntry").put("role", role).put("source", "https://example.invalid/" + model).put("revision", "r1").put("licence", "MIT");
        e.putObject("licence_evidence").put("url", "https://example.invalid/licence").put("line", "license: mit");
        e.putObject("files").putObject(file).put("sha256", sha).put("size", 10);
        e.putObject("card").put("path", model + "/card.md").put("sha256", "d".repeat(64));
        if (kind.equals("LLM")) {
            n.putArray("languages").add("en");               // an LLM card lists its exam's languages (S13)
        }
        return n.toString();
    }

    /** A PASSED (or FAILED) run that tested exactly this card, as the exam harness writes it. */
    public void examRun(String card, String state) throws SQLException {
        sql("INSERT INTO suci.signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'n', '\\x01', '\\x01', 'LOCAL') "
                + "ON CONFLICT DO NOTHING");
        sql("INSERT INTO suci.exam_runs (run_id, exam_id, exam_version, exam_kind, exam_sha256, corpus_sha256, model_card_id, model_card_sha256, state, "
                + "started_by, finished_at, report, report_sha256, signature, signing_key_id) SELECT ?, 'exam', '1', 'SEARCH', ?, ?, model_card_id, card_sha256, "
                + "?, created_by, now(), '{}'::jsonb, ?, '\\x01', 'sk-test' FROM suci.model_cards WHERE model_card_id = ?",
                UUID.randomUUID(), "a".repeat(64), "b".repeat(64), state, "c".repeat(64), UUID.fromString(card));
    }

    public JsonNode created(String who, String document) throws Exception {
        ResultActions a = send(who, "/api/v1/models/cards", document);
        assertEquals(201, a.andReturn().getResponse().getStatus(), a.andReturn().getResponse().getContentAsString());
        return body(a);
    }

    /** Proposes and approves with a passing exam: the card is APPROVED afterwards. */
    public String approvedCard(String maker, String checker, String document) throws Exception {
        String card = created(maker, document).get("cardId").asText();
        examRun(card, "PASSED");
        String change = body(propose(maker, card, "approve")).get("changeId").asText();
        JsonNode done = body(approve(checker, change));
        assertEquals("APPLIED", done.path("state").asText(), done.toString());
        return card;
    }
}
