// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

/**
 * One {@code extraction_runs} row per Edition and tier each time the tier runs, in the transaction that writes the tier's output. It names the
 * APPROVED card in force for the model, or none (development, or a tier that is not gated).
 */
public final class ModelRuns {

    private ModelRuns() {
    }

    /** Tier 2 and embedding: the card whose model hash is the one that ran. */
    public static void record(Connection c, UUID card, String tier, String kind, String modelSha256, String lockSha256) throws SQLException {
        insert(c, "SELECT model_card_id FROM model_cards WHERE state = 'APPROVED' AND kind = ? AND model_sha256 = ? ORDER BY version DESC LIMIT 1",
                card, tier, lockSha256, kind, modelSha256);
    }

    /** Tier 1: the card of the rule pack's version, if the bank approved one. */
    public static void recordRules(Connection c, UUID card, String version) throws SQLException {
        insert(c, "SELECT model_card_id FROM model_cards WHERE state = 'APPROVED' AND kind = 'EXTRACT_T1' AND lock_entry->>'version' = ? "
                + "ORDER BY version DESC LIMIT 1", card, "T1", null, version);
    }

    /** Tier 3: the card the run's model call ran under. */
    public static void recordCall(Connection c, UUID card, UUID callId) throws SQLException {
        insert(c, "SELECT model_card_id FROM llm_calls WHERE call_id = ?", card, "T3", null, callId);
    }

    private static void insert(Connection c, String cardQuery, UUID card, String tier, String lockSha256, Object... query) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO extraction_runs (card_id, tier, models_lock_sha256, model_card_id) VALUES (?, ?, ?, ("
                + cardQuery + "))")) {
            ps.setObject(1, card);
            ps.setString(2, tier);
            ps.setString(3, lockSha256 == null || lockSha256.isBlank() ? null : lockSha256);
            for (int i = 0; i < query.length; i++) {
                ps.setObject(4 + i, query[i]);
            }
            ps.executeUpdate();
        }
    }
}
