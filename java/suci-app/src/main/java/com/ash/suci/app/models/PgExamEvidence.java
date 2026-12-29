// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Reads {@code exam_runs}, which the exam harness writes. A leakage exam tests no card, so it never counts. */
@Component
public class PgExamEvidence implements ExamEvidence {

    @Override
    public Optional<UUID> passing(Connection c, String cardSha256) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT run_id FROM exam_runs WHERE model_card_sha256 = ? AND state = 'PASSED' "
                + "AND exam_kind <> 'LEAKAGE' ORDER BY finished_at DESC, run_id LIMIT 1")) {
            ps.setString(1, cardSha256);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getObject(1, UUID.class)) : Optional.empty();
            }
        }
    }
}
