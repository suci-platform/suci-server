// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Reads {@code exam_runs}, which the exam harness writes. A leakage exam tests no card, so it never counts. A card that lists ANSWER (S14)
 * needs a passing Librarian exam (kind ANSWER) on it, which counts for nothing else: a card that lists ANSWER and EXTRACT needs both runs.
 */
@Component
public class PgExamEvidence implements ExamEvidence {

    @Override
    public Optional<UUID> passing(Connection c, String cardSha256) throws SQLException {
        boolean answers = false, extracts = true;
        try (PreparedStatement ps = c.prepareStatement("SELECT coalesce('ANSWER' = ANY (usages), false), usages IS NULL OR 'EXTRACT' = ANY (usages) "
                + "FROM model_cards WHERE card_sha256 = ?")) {
            ps.setString(1, cardSha256);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    answers = rs.getBoolean(1);
                    extracts = rs.getBoolean(2);
                }
            }
        }
        Optional<UUID> librarian = answers ? run(c, cardSha256, "exam_kind = 'ANSWER'") : Optional.empty();
        if (answers && (librarian.isEmpty() || !extracts)) {
            return librarian;
        }
        return run(c, cardSha256, "exam_kind NOT IN ('LEAKAGE', 'ANSWER')");
    }

    private static Optional<UUID> run(Connection c, String cardSha256, String kinds) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT run_id FROM exam_runs WHERE model_card_sha256 = ? AND state = 'PASSED' AND " + kinds
                + " ORDER BY finished_at DESC, run_id LIMIT 1")) {
            ps.setString(1, cardSha256);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getObject(1, UUID.class)) : Optional.empty();
            }
        }
    }
}
