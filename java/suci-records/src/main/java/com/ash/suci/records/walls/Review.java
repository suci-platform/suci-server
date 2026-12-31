// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import com.ash.suci.persistence.FlatJson;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.Sealed;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The review after a crossing or a break-glass grant ends (S17 §1, §2), shared by both: once, after the end, by someone who is neither the
 * person nor the approver (an agent and its sponsor are one person). The schema refuses the same (barrier_grants_check); these are the early
 * answers, in one sentence each. Stateless.
 */
final class Review {

    private Review() {
    }

    static void check(Connection c, boolean reviewed, Instant ends, String person, UUID change, String actor, String what) throws SQLException {
        if (reviewed) {
            throw new RecordsException(Kind.REFUSED, "This " + what + " has already been reviewed.");
        }
        if (!Barriers.exists(c, "SELECT 1 WHERE now() >= ?", Barriers.ts(ends))) {
            throw new RecordsException(Kind.REFUSED, "A " + what + " is reviewed after it ends.");
        }
        String approver = change == null ? null : Barriers.strings(c, "SELECT decided_by FROM admin_changes WHERE change_id = ?", change).stream()
                .findFirst().orElse(null);
        if (samePerson(c, actor, person) || (approver != null && samePerson(c, actor, approver))) {
            throw new RecordsException(Kind.REFUSED, "The reviewer is neither the person nor the approver.");
        }
    }

    static boolean samePerson(Connection c, String a, String b) throws SQLException {
        return a != null && b != null && Barriers.exists(c, "SELECT 1 WHERE same_person(?, ?)", a, b);
    }

    /** Closes the open review tasks about {@code subject} as DONE, each with the review's sentence sealed as its note. */
    static void closeTasks(Barriers b, Connection c, String kind, UUID subject, String note, String actor) throws SQLException {
        List<String> open = Barriers.strings(c, "SELECT task_id::text FROM tasks WHERE kind = ? AND subject_id = ? AND state = 'OPEN' FOR UPDATE", kind, subject);
        for (String id : open) {
            UUID task = UUID.fromString(id);
            Sealed s = b.seal(c, Barriers.taskAad(task), note);
            Barriers.exec(c, "UPDATE tasks SET state = 'DONE', closed_by = ?, closed_at = now(), closed_why = 'PERSON', note_enc = ?, key_enc = ? "
                    + "WHERE task_id = ? AND state = 'OPEN'", actor, s.enc(), s.keyEnc(), task);
        }
    }

    /** The payload of a change of {@code kind} still waiting for its decision, or null. */
    static Map<String, Object> pending(Connection c, UUID change, String kind) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT payload::text FROM admin_changes WHERE change_id = ? AND kind = ? AND state = 'PROPOSED' "
                + "AND expires_at > now()")) {
            Barriers.bind(ps, change, kind);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? FlatJson.read(rs.getString(1)) : null;
            }
        }
    }
}
