// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.workflow;

import static com.ash.suci.records.store.RecordsStore.exists;
import static com.ash.suci.records.store.RecordsStore.holds;
import static com.ash.suci.records.store.RecordsStore.rows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Permission;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The S17 tasks as their readers see them (the ripple's reader reads ripple kinds only). Who sees a task is worked out at read time, nothing
 * about it is stored; only an active person sees one, and a task about a document only while that person reads it (walls included):
 *
 * <ul>
 * <li>review.step: holds the step's permission there; while open, the run is open and the person is neither its author nor already one of its
 * approvers.</li>
 * <li>disposition.review and dsar.review: is the owner, a member of the owning group, or holds the task's permission there.</li>
 * <li>hold.notice: is the custodian.</li>
 * <li>breakglass.review and crossing.review: holds breakglass.review, is neither the person nor the approver, and the grant or crossing has
 * ended.</li>
 * </ul>
 * Anyone else gets the 404 of a missing task. A task carries ids and a fixed sentence, never text. None is closed here: each closes when its
 * work is done. Stateless.
 */
public final class PgRecordTasks {

    /** A task as its reader sees it; {@code document}, {@code callNumber} and {@code card} are null for a task about no document. */
    public record RecordTask(UUID id, String kind, UUID subject, UUID document, String callNumber, UUID card, String state, Instant createdAt,
            Instant dueAt, Instant closedAt, boolean shredded, String sentence) {
    }

    private record Row(RecordTask task, String principal, String group, String permission, String path, boolean dueNow) {
    }

    private static final String SELECT = "SELECT t.task_id, t.kind, t.subject_id, t.node_id, n.call_number, t.card_id, t.state, t.created_at, "
            + "t.due_at, t.closed_at, t.shredded_at IS NOT NULL, t.assignee_principal, t.assignee_group, t.by_permission, n.ltree_path::text, "
            + "t.due_at IS NULL OR t.due_at <= now() FROM tasks t LEFT JOIN library_nodes n ON n.node_id = t.node_id WHERE t.kind NOT LIKE 'ripple.%'";

    /**
     * The ids of the tasks in one state that could be the reader's: named to them, to a group of theirs, or asking a permission one of their
     * roles gives at the task's node (at the installation, for a task about no document). Each branch is by an index; {@link #sees} decides.
     * Parameters: reader, reader, state, state, state, state.
     */
    private static final String CANDIDATES = "WITH RECURSIVE ids(id, depth) AS (SELECT ?::text, 0 UNION SELECT gm.group_id, ids.depth + 1 "
            + "FROM group_members gm JOIN ids ON gm.member_id = ids.id WHERE gm.valid_from <= now() AND (gm.valid_to IS NULL OR gm.valid_to > now()) "
            + "AND gm.tx_to IS NULL AND ids.depth < 16), mine AS (SELECT DISTINCT rp.permission, ra.scope_path FROM role_assignments ra "
            + "JOIN role_permissions rp ON rp.role_id = ra.role_id WHERE ra.principal_id IN (SELECT id FROM ids) AND ra.valid_from <= now() "
            + "AND (ra.valid_to IS NULL OR ra.valid_to > now()) AND ra.tx_to IS NULL), cand AS ("
            + "SELECT t.task_id FROM tasks t WHERE t.assignee_principal = ? AND t.state = ? "
            + "UNION SELECT t.task_id FROM ids JOIN tasks t ON t.assignee_group = ids.id AND t.state = ? "
            + "UNION SELECT t.task_id FROM mine m JOIN library_nodes h ON h.ltree_path <@ m.scope_path JOIN tasks t ON t.node_id = h.node_id "
            + "AND t.state = ? AND t.by_permission = m.permission "
            + "UNION SELECT t.task_id FROM tasks t WHERE t.node_id IS NULL AND t.state = ? "
            + "AND t.by_permission IN (SELECT permission FROM mine WHERE scope_path = ''::ltree)) ";

    private final RecordsStore store;
    private final AccessControl access;

    public PgRecordTasks(RecordsStore store, AccessControl access) {
        this.store = store;
        this.access = access;
    }

    /** The reader's tasks in one state, newest first, at most {@code most}. */
    public List<RecordTask> list(String actor, String state, int most) {
        CardScope scope = access.scope(actor, Permission.READ, AsOf.now());
        return store.read(c -> {
            List<RecordTask> out = new ArrayList<>();
            if (!RecordsStore.person(c, actor)) {
                return out;
            }
            try (PreparedStatement ps = c.prepareStatement(CANDIDATES + SELECT + " AND t.task_id IN (SELECT task_id FROM cand) "
                    + "ORDER BY t.created_at DESC, t.task_id")) {
                ps.setFetchSize(100);                                   // read as far as the limit needs
                RecordsStore.bind(ps, actor, actor, state, state, state, state);
                try (ResultSet rs = ps.executeQuery()) {
                    while (out.size() < most && rs.next()) {
                        Row r = row(rs);
                        if (sees(c, actor, scope, r)) {
                            out.add(r.task());
                        }
                    }
                }
            }
            return out;
        });
    }

    /** One task, if the reader may see it now. */
    public Optional<RecordTask> get(String actor, UUID task) {
        CardScope scope = access.scope(actor, Permission.READ, AsOf.now());
        return store.read(c -> {
            if (!RecordsStore.person(c, actor)) {
                return Optional.<RecordTask>empty();
            }
            for (Row r : rows(c, SELECT + " AND t.task_id = ?", PgRecordTasks::row, task)) {
                if (sees(c, actor, scope, r)) {
                    return Optional.of(r.task());
                }
            }
            return Optional.<RecordTask>empty();
        });
    }

    private static Row row(ResultSet rs) throws SQLException {
        String kind = rs.getString(2);
        boolean shredded = rs.getBoolean(11);
        return new Row(new RecordTask(rs.getObject(1, UUID.class), kind, rs.getObject(3, UUID.class), rs.getObject(4, UUID.class), rs.getString(5),
                rs.getObject(6, UUID.class), rs.getString(7), RecordsStore.instant(rs, 8), RecordsStore.instant(rs, 9), RecordsStore.instant(rs, 10),
                shredded, shredded ? "This task was closed because the Edition it was about was destroyed." : sentence(kind)),
                rs.getString(12), rs.getString(13), rs.getString(14), rs.getString(15), rs.getBoolean(16));
    }

    private static String sentence(String kind) {
        return switch (kind) {
            case RecordsVocabulary.TASK_REVIEW_STEP -> "An Edition waits for your review.";
            case RecordsVocabulary.TASK_DISPOSITION_REVIEW -> "An Edition is due for a disposition decision.";
            case RecordsVocabulary.TASK_DSAR_REVIEW -> "A data subject request needs your review of this document.";
            case RecordsVocabulary.TASK_HOLD_NOTICE -> "You are asked to keep what a legal matter holds.";
            case RecordsVocabulary.TASK_BREAKGLASS_REVIEW -> "A break-glass grant has ended and needs its review.";
            case RecordsVocabulary.TASK_CROSSING_REVIEW -> "A wall crossing has ended and needs its review.";
            default -> "A task.";
        };
    }

    private boolean sees(Connection c, String actor, CardScope scope, Row r) throws SQLException {
        RecordTask t = r.task();
        if (t.callNumber() != null && !scope.covers(CallNumber.parse(t.callNumber()))) {
            return false;
        }
        return switch (t.kind()) {
            case RecordsVocabulary.TASK_REVIEW_STEP -> holds(c, actor, r.permission(), r.path())
                    && (!"OPEN".equals(t.state()) || exists(c, "SELECT 1 FROM workflow_runs w WHERE w.run_id = ? AND w.state = 'OPEN' "
                            + "AND NOT same_person(w.author, ?) AND NOT EXISTS (SELECT 1 FROM workflow_approvals a WHERE a.run_id = w.run_id "
                            + "AND same_person(a.principal_id, ?))", t.subject(), actor, actor));
            case RecordsVocabulary.TASK_DISPOSITION_REVIEW, RecordsVocabulary.TASK_DSAR_REVIEW -> assigned(c, actor, r);
            case RecordsVocabulary.TASK_HOLD_NOTICE -> assigned(c, actor, r);
            case RecordsVocabulary.TASK_BREAKGLASS_REVIEW -> holds(c, actor, r.permission(), "")
                    && exists(c, "SELECT 1 FROM break_glass_grants g LEFT JOIN admin_changes a ON a.change_id = g.change_id WHERE g.grant_id = ? "
                            + "AND (g.closed_at IS NOT NULL OR g.expires_at <= now() OR ?) AND NOT same_person(g.principal_id, ?) "
                            + "AND (a.decided_by IS NULL OR NOT same_person(a.decided_by, ?))", t.subject(), !"OPEN".equals(t.state()), actor, actor);
            case RecordsVocabulary.TASK_CROSSING_REVIEW -> holds(c, actor, r.permission(), "")
                    && exists(c, "SELECT 1 FROM wall_crossings x JOIN admin_changes a ON a.change_id = x.change_id WHERE x.crossing_id = ? "
                            + "AND (x.ended_at IS NOT NULL OR x.expires_at <= now() OR ?) AND NOT same_person(x.principal_id, ?) "
                            + "AND (a.decided_by IS NULL OR NOT same_person(a.decided_by, ?))", t.subject(), !"OPEN".equals(t.state()), actor, actor);
            default -> false;
        };
    }

    private static boolean assigned(Connection c, String actor, Row r) throws SQLException {
        if (r.principal() != null) {
            return r.principal().equals(actor);
        }
        if (r.group() != null) {
            return exists(c, "WITH RECURSIVE ids(id, depth) AS (SELECT ?::text, 0 UNION SELECT gm.group_id, ids.depth + 1 FROM group_members gm "
                    + "JOIN ids ON gm.member_id = ids.id WHERE gm.valid_from <= now() AND (gm.valid_to IS NULL OR gm.valid_to > now()) "
                    + "AND gm.tx_to IS NULL AND ids.depth < 16) SELECT 1 FROM ids WHERE id = ?", actor, r.group());
        }
        return r.path() != null && holds(c, actor, r.permission(), r.path());
    }
}
