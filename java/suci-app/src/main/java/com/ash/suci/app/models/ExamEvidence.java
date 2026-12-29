// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

/** What approval asks the Library Exam: is there a passing run on exactly this card. */
public interface ExamEvidence {

    Optional<UUID> passing(Connection c, String cardSha256) throws SQLException;
}
