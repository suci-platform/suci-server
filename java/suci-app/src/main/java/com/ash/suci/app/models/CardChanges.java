// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.llm.Hashes;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * What {@code model.card.approve} and {@code model.card.retire} share: the payload names a card and its hash, the approver holds
 * model.approve over the whole installation, and the basis is the card's state with the approved card of its model.
 */
abstract class CardChanges implements ChangeHandler {

    static final String APPROVE_PERMISSION = "model.approve", PROPOSE_PERMISSION = "exam.run";
    private static final ObjectMapper JSON = new ObjectMapper();

    record Payload(UUID card, String cardSha256, String author) {
    }

    record Card(UUID id, String model, int version, String state, String sha256, String modelSha256, String kind, String createdBy, String json) {
    }

    static String payload(Card c) {
        try {
            return JSON.writeValueAsString(Map.of("card", c.id().toString(), "cardSha256", c.sha256(), "author", c.createdBy()));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static Payload read(String json) {
        try {
            JsonNode n = JSON.readTree(json);
            if (n.path("card").isTextual() && n.path("cardSha256").isTextual() && n.path("author").isTextual()) {
                return new Payload(UUID.fromString(n.get("card").asText()), n.get("cardSha256").asText(), n.get("author").asText());
            }
        } catch (JsonProcessingException | IllegalArgumentException e) {
            // refused below, in one sentence
        }
        throw new IllegalArgumentException("The change names a model card, its SHA-256 and its author.");
    }

    @Override
    public String proposePermission() {
        return PROPOSE_PERMISSION;
    }

    @Override
    public String approvePermission() {
        return APPROVE_PERMISSION;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        read(payloadJson);
        return null;
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        Card card = card(c, read(payloadJson), false);
        Map<String, Object> before = new LinkedHashMap<>(), after = new LinkedHashMap<>();
        before.put("state", card.state());
        after.put("state", target());
        after.put("model", card.model());
        after.put("version", card.version());
        after.put("cardSha256", card.sha256());
        try {
            return new Description((target().equals("APPROVED") ? "Approve" : "Retire") + " the model card " + card.model() + " version " + card.version() + ".",
                    JSON.writeValueAsString(Map.of("before", before, "after", after)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    abstract String target();

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        Card card = card(c, read(payloadJson), false);
        String approved = null;
        try (PreparedStatement ps = c.prepareStatement("SELECT string_agg(model_card_id::text, ',' ORDER BY version) FROM model_cards "
                + "WHERE model = ? AND state = 'APPROVED'")) {
            ps.setString(1, card.model());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                approved = rs.getString(1);
            }
        }
        return Hashes.sha256(card.sha256() + " " + card.state() + " " + approved);
    }

    /** The card the payload names, checked against what the payload says of it and against its own hash. */
    static Card card(Connection c, Payload p, boolean lock) throws SQLException {
        Card card = find(c, p.card(), lock).orElseThrow(() -> new IllegalArgumentException("there is no model card " + p.card()));
        if (!card.sha256().equals(p.cardSha256()) || !card.createdBy().equals(p.author())) {
            throw new IllegalArgumentException("The change does not match the model card it names.");
        }
        if (!Hashes.sha256(Hashes.canonical(card.json())).equals(card.sha256())) {
            throw new IllegalStateException("The stored model card does not match its SHA-256.");
        }
        return card;
    }

    static Optional<Card> find(Connection c, UUID id, boolean lock) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT model, version, state, card_sha256, model_sha256, kind, created_by, card::text "
                + "FROM model_cards WHERE model_card_id = ?" + (lock ? " FOR UPDATE" : ""))) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new Card(id, rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getString(7), rs.getString(8))) : Optional.empty();
            }
        }
    }

    static void exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            ps.execute();
        }
    }
}
