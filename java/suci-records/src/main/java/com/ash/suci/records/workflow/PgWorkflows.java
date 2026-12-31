// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.workflow;

import static com.ash.suci.records.store.RecordsStore.exec;
import static com.ash.suci.records.store.RecordsStore.exists;
import static com.ash.suci.records.store.RecordsStore.holds;
import static com.ash.suci.records.store.RecordsStore.one;
import static com.ash.suci.records.store.RecordsStore.rows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Permission;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.PgHoldShelf;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.Sealed;
import com.ash.suci.records.store.Payload;
import com.ash.suci.records.store.RecordsStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link Workflows} on PostgreSQL (S17 §7). Review rides the Hold Shelf. The Dock asks {@link #holdForReview} before it writes the graph,
 * the routes, the index or the vectors (the graph step, after the SHACL gate or a curator's resolution of its hold): an Edition committed under a bound node is held with
 * reason REVIEW, gets a run on the definition then bound and the first step's review.step task. The last approval releases the hold, queues the
 * graph step again and the publish step writes RELEASED.
 *
 * <p>A run is seen by a person who reads the document now (walls included) and is its author, holds one of its steps' permissions, or holds
 * workflow.manage or audit.read there; to anyone else, and to every agent, it is the missing review. The author (an agent and its sponsor are
 * one person) neither approves nor rejects, and one person approves one step only. Audit outcomes are ALLOWED, DENIED or FAILED; never a
 * sentence's text. Stateless: every field is final.
 */
public final class PgWorkflows implements Workflows {

    public static final String NO_RUN = "There is no such review.";
    public static final String NO_WORKFLOW = "There is no such workflow.";
    public static final String NO_NODE = "There is no such node.";
    public static final String AUTHOR = "The author of an Edition does not review or approve it.";
    public static final String ONE_STEP = "One person approves only one step of a review.";
    public static final String FINISHED = "This review is already finished.";
    public static final String DESTROYED = "The Edition was destroyed.";
    /** The shortest reason a binding is proposed with (the change store's). */
    static final int MIN_REASON = 10;

    private static final Pattern CODE = Pattern.compile("^[a-z][a-z0-9-]{0,39}$");
    private static final Pattern STEP = Pattern.compile("\\{[^{}]*\\}");
    private static final Pattern PERMISSION = Pattern.compile("\"permission\"\\s*:\\s*\"([a-z.]+)\"");
    private static final Pattern PEOPLE = Pattern.compile("\"people\"\\s*:\\s*([1-5])");

    private final RecordsStore store;
    private final PgAdminChanges changes;
    private final AccessControl access;
    private final PgDock dock;

    public PgWorkflows(RecordsStore store, PgAdminChanges changes, AccessControl access, PgDock dock) {
        this.store = store;
        this.changes = changes;
        this.access = access;
        this.dock = dock;
    }

    /** The waiting run of an Edition, as the store keeps it. */
    private record Run(UUID id, UUID card, UUID definition, String author, int step, WorkflowState state, boolean shredded, UUID volume,
            String path, CallNumber callNumber, List<WorkflowStep> steps) {
    }

    // -------------------------------------------------------------------------------------------------------------------- definitions

    @Override
    public UUID define(String code, List<WorkflowStep> steps, String actor) {
        return defineFrom(code, () -> steps, actor);
    }

    /** {@link #define} with the steps built only after the caller's right is checked (a step refuses its own bad input). */
    public UUID defineFrom(String code, Supplier<List<WorkflowStep>> given, String actor) {
        return store.act(RecordsVocabulary.AUDIT_WORKFLOW, "definition", actor, c -> {
            if (!manages(c, actor)) {
                throw new RecordsException(Kind.MISSING, NO_WORKFLOW);
            }
            if (code == null || !CODE.matcher(code).matches()) {
                throw new RecordsException(Kind.INVALID, "A workflow's code is up to 40 small letters, digits and hyphens, starting with a letter.");
            }
            if (WorkflowDefinition.BUILT_IN.equals(code)) {
                throw new RecordsException(Kind.REFUSED, "The built-in workflow is not redefined.");
            }
            List<WorkflowStep> steps;
            try {
                steps = given.get();
            } catch (IllegalArgumentException | NullPointerException e) {
                throw new RecordsException(Kind.INVALID, "A step names a permission and one to five people.");
            }
            if (steps == null || steps.isEmpty() || steps.size() > 5 || steps.stream().anyMatch(java.util.Objects::isNull)) {
                throw new RecordsException(Kind.INVALID, "A workflow has one to five steps.");
            }
            for (WorkflowStep s : steps) {
                if (!exists(c, "SELECT 1 FROM permissions WHERE permission = ?", s.permission())) {
                    throw new RecordsException(Kind.INVALID, "A step names a permission the server knows.");
                }
            }
            StringBuilder json = new StringBuilder("[");
            for (WorkflowStep s : steps) {
                json.append(json.length() > 1 ? "," : "").append("{\"permission\":\"").append(s.permission()).append("\",\"people\":")
                        .append(s.people()).append('}');
            }
            json.append(']');
            // two definers of one code take their turns
            one(c, "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", "suci-workflow/" + code);
            String id = one(c, "INSERT INTO workflow_definitions (code, version, steps, sha256, created_by) SELECT ?, "
                    + "COALESCE((SELECT max(version) FROM workflow_definitions WHERE code = ?), 0) + 1, s, encode(sha256(convert_to(s::text, 'UTF8')), 'hex'), ? "
                    + "FROM (SELECT ?::jsonb AS s) x RETURNING definition_id", code, code, actor, json.toString());
            store.audit(c, actor, RecordsVocabulary.AUDIT_WORKFLOW, id, "ALLOWED", "define");
            return UUID.fromString(id);
        });
    }

    @Override
    public List<WorkflowDefinition> definitions(String actor) {
        return store.read(c -> {
            if (!manages(c, actor) && !anywhere(c, actor, RecordsVocabulary.AUDIT_READ)) {
                throw new RecordsException(Kind.MISSING, NO_WORKFLOW);
            }
            return rows(c, "SELECT definition_id, code, version, steps::text, sha256 FROM workflow_definitions ORDER BY code, version",
                    rs -> new WorkflowDefinition(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3), steps(rs.getString(4)), rs.getString(5)));
        });
    }

    // ------------------------------------------------------------------------------------------------------------------------ binding

    @Override
    public UUID proposeBinding(CallNumber node, UUID definition, String reason, String actor) {
        return store.act(RecordsVocabulary.AUDIT_WORKFLOW, String.valueOf(node), actor, c -> {
            RecordsStore.Node n = node == null ? null : RecordsStore.node(c, node);
            if (n == null || !holds(c, actor, RecordsVocabulary.WORKFLOW_MANAGE, n.path()) || walled(c, actor, n.path())) {
                throw new RecordsException(Kind.MISSING, NO_NODE);
            }
            if (definition == null || !exists(c, "SELECT 1 FROM workflow_definitions WHERE definition_id = ?", definition)) {
                throw new RecordsException(Kind.MISSING, NO_WORKFLOW);
            }
            String why = RecordsStore.sentence(reason, "A reason");
            if (why.length() < MIN_REASON) {
                throw new RecordsException(Kind.INVALID, "A reason is at least " + MIN_REASON + " characters.");
            }
            UUID change;
            try {
                change = changes.propose(c, RecordsVocabulary.CHANGE_WORKFLOW_BIND,
                        Payload.of("node", n.callNumber().toString(), "definition", definition.toString()), why, actor);
            } catch (PgAdminChanges.Refusal e) {
                boolean hidden = e.status() == 404 || e.status() == 403;
                throw new RecordsException(hidden ? Kind.MISSING : e.status() == 400 ? Kind.INVALID : Kind.REFUSED,
                        hidden ? NO_NODE : "The binding could not be proposed.");
            }
            store.audit(c, actor, RecordsVocabulary.AUDIT_WORKFLOW, n.callNumber().toString(), "ALLOWED", "propose");
            return change;
        });
    }

    /** The definition bound at or above a node, for someone who holds workflow.manage or audit.read there; else the missing node. */
    public Optional<WorkflowDefinition> bound(CallNumber node, String actor) {
        store.read(c -> {
            RecordsStore.Node n = node == null ? null : RecordsStore.node(c, node);
            if (n == null || !(holds(c, actor, RecordsVocabulary.WORKFLOW_MANAGE, n.path()) || holds(c, actor, RecordsVocabulary.AUDIT_READ, n.path()))
                    || walled(c, actor, n.path())) {
                throw new RecordsException(Kind.MISSING, NO_NODE);
            }
            return null;
        });
        return boundAt(node);
    }

    @Override
    public Optional<WorkflowDefinition> boundAt(CallNumber node) {
        return store.read(c -> rows(c, "SELECT d.definition_id, d.code, d.version, d.steps::text, d.sha256 FROM library_nodes n "
                + "JOIN workflow_bindings b ON b.node_id = n.node_id AND b.tx_to IS NULL AND b.valid_from <= now() AND (b.valid_to IS NULL OR b.valid_to > now()) "
                + "JOIN workflow_definitions d ON d.definition_id = b.definition_id WHERE n.ltree_path @> ?::ltree ORDER BY nlevel(n.ltree_path) DESC LIMIT 1",
                rs -> new WorkflowDefinition(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3), steps(rs.getString(4)), rs.getString(5)),
                node.ltree()).stream().findFirst());
    }

    // --------------------------------------------------------------------------------------------------------------------- the Dock

    /**
     * Asked by the Dock before it writes the graph, the routes, the index or the vectors (extractions and facts are there already). False: no
     * review is owed (none bound, or the run is APPROVED). True: the Edition is held with reason REVIEW and the claimed work is closed; a first
     * time also starts its run and first task. What is owed is read in the hold's own transaction.
     */
    public boolean holdForReview(PgDock.Work work, String node, UUID acquisition, UUID card, String author) {
        return dock.holdForReview(work, node, acquisition, card, c -> owed(c, card, author));
    }

    private Optional<PgDock.Owed> owed(Connection c, UUID card, String author) throws SQLException {
        String state = one(c, "SELECT state FROM workflow_runs WHERE card_id = ?", card);
        if ("APPROVED".equals(state)) {
            return Optional.empty();
        }
        if (state != null) {
            return rows(c, "SELECT d.sha256 FROM workflow_runs r JOIN workflow_definitions d ON d.definition_id = r.definition_id WHERE r.card_id = ?",
                    rs -> new PgDock.Owed(rs.getString(1), x -> {
                    }), card).stream().findFirst();
        }
        // the binding in force when the Edition was committed, the nearest up the tree
        return rows(c, "SELECT d.definition_id, d.sha256 FROM catalog_cards cc JOIN library_nodes v ON v.node_id = cc.volume_node_id "
                + "JOIN library_nodes n ON n.ltree_path @> v.ltree_path JOIN workflow_bindings b ON b.node_id = n.node_id "
                + "AND b.tx_from <= cc.committed_at AND (b.tx_to IS NULL OR b.tx_to > cc.committed_at) AND b.valid_from <= cc.committed_at "
                + "AND (b.valid_to IS NULL OR b.valid_to > cc.committed_at) JOIN workflow_definitions d ON d.definition_id = b.definition_id "
                + "WHERE cc.card_id = ? ORDER BY nlevel(n.ltree_path) DESC LIMIT 1", rs -> {
                    UUID definition = rs.getObject(1, UUID.class);
                    return new PgDock.Owed(rs.getString(2), x -> start(x, card, definition, author));
                }, card).stream().findFirst();
    }

    private void start(Connection c, UUID card, UUID definition, String author) throws SQLException {
        UUID id = UUID.randomUUID();
        exec(c, "INSERT INTO workflow_runs (run_id, card_id, definition_id, author) VALUES (?, ?, ?, ?)", id, card, definition, author);
        task(c, run(c, id, false), 0);
        store.audit(c, author, RecordsVocabulary.AUDIT_WORKFLOW, id.toString(), "ALLOWED", "start");
    }

    /** In a withdrawal's transaction (PgHoldShelf): the open run becomes WITHDRAWN and its tasks are dismissed. */
    public void withdrawn(Connection c, UUID card, String by) throws SQLException {
        String run = one(c, "SELECT run_id FROM workflow_runs WHERE card_id = ? AND state = 'OPEN' FOR UPDATE", card);
        if (run == null) {
            return;
        }
        UUID id = UUID.fromString(run);
        exec(c, "UPDATE workflow_runs SET state = 'WITHDRAWN', finished_at = now(), finished_by = ? WHERE run_id = ?", by, id);
        closeTasks(c, id, by, "DISMISSED", "The Edition was withdrawn.");
        store.audit(c, by, RecordsVocabulary.AUDIT_WORKFLOW, run, "ALLOWED", "withdraw");
    }

    // ------------------------------------------------------------------------------------------------------------------- deciding

    @Override
    public void approve(UUID run, String actor) {
        store.act(RecordsVocabulary.AUDIT_WORKFLOW, String.valueOf(run), actor, c -> {
            Run r = decidable(c, run, actor);
            if (exists(c, "SELECT 1 FROM workflow_approvals WHERE run_id = ? AND same_person(principal_id, ?)", run, actor)) {
                throw new RecordsException(Kind.REFUSED, ONE_STEP);
            }
            exec(c, "INSERT INTO workflow_approvals (run_id, step, principal_id) VALUES (?, ?, ?)", run, r.step(), actor);
            int given = Integer.parseInt(one(c, "SELECT count(*) FROM workflow_approvals WHERE run_id = ? AND step = ?", run, r.step()));
            store.audit(c, actor, RecordsVocabulary.AUDIT_WORKFLOW, run.toString(), "ALLOWED", "approve");
            if (given < r.steps().get(r.step()).people()) {
                return null;
            }
            PgDock.reviewEvent(c, r.card(), "APPROVED");            // the author hears that a step passed
            closeTasks(c, run, actor, "DONE", "The step was approved.");
            if (r.step() + 1 < r.steps().size()) {
                exec(c, "UPDATE workflow_runs SET step = step + 1 WHERE run_id = ?", run);
                task(c, r, r.step() + 1);
                return null;
            }
            exec(c, "UPDATE workflow_runs SET state = 'APPROVED', finished_at = now(), finished_by = ? WHERE run_id = ?", actor, run);
            if (!PgHoldShelf.approvedByWorkflow(c, r.card(), actor)) {
                throw new RecordsException(Kind.REFUSED, "The Edition is no longer held for review.");
            }
            store.audit(c, actor, RecordsVocabulary.AUDIT_WORKFLOW, run.toString(), "ALLOWED", "release");
            return null;
        });
    }

    @Override
    public void reject(UUID run, String sentence, String actor) {
        store.act(RecordsVocabulary.AUDIT_WORKFLOW, String.valueOf(run), actor, c -> {
            Run r = decidable(c, run, actor);
            String why = RecordsStore.sentence(sentence, "A rejection");
            Sealed s = store.seal(c, noteAad(run), why);
            exec(c, "UPDATE workflow_runs SET state = 'REJECTED', finished_at = now(), finished_by = ?, note_enc = ?, key_enc = ? WHERE run_id = ?",
                    actor, s.enc(), s.keyEnc(), r.id());
            closeTasks(c, run, actor, "DONE", "The Edition was rejected.");
            PgDock.reviewEvent(c, r.card(), "REJECTED");            // never the sentence: that is read at the run
            store.audit(c, actor, RecordsVocabulary.AUDIT_WORKFLOW, run.toString(), "ALLOWED", "reject");
            return null;
        });
    }

    /**
     * The run, locked, if the actor may decide its waiting step now: seen (else missing), open, holding the step's permission and not the
     * author. The hold is locked before the run, as a withdrawal locks them.
     */
    private Run decidable(Connection c, UUID id, String actor) throws SQLException {
        Run seen = id == null ? null : run(c, id, false);
        if (seen == null || !sees(c, seen, actor)) {
            throw new RecordsException(Kind.MISSING, NO_RUN);
        }
        one(c, "SELECT hold_id FROM hold_shelf WHERE card_id = ? AND resolved_at IS NULL FOR UPDATE", seen.card());
        Run r = run(c, id, true);
        if (r.shredded()) {
            throw new RecordsException(Kind.REFUSED, DESTROYED);
        }
        if (r.state() != WorkflowState.OPEN) {
            throw new RecordsException(Kind.REFUSED, FINISHED);
        }
        if (RecordsStore.samePerson(c, actor, r.author())) {
            throw new RecordsException(Kind.REFUSED, AUTHOR);
        }
        String permission = r.steps().get(r.step()).permission();
        if (!holds(c, actor, permission, r.path())) {
            throw new RecordsException(Kind.REFUSED, "Deciding this step needs " + permission + " at the document.");
        }
        return r;
    }

    // --------------------------------------------------------------------------------------------------------------------- reading

    @Override
    public Optional<WorkflowRun> run(UUID id, String actor) {
        return store.read(c -> {
            Run r = id == null ? null : run(c, id, false);
            return r == null || !sees(c, r, actor) ? Optional.<WorkflowRun>empty()
                    : Optional.of(new WorkflowRun(r.id(), r.card(), r.definition(), r.author(), r.step(), r.state()));
        });
    }

    /** The run of an Edition, if the actor sees it. */
    public Optional<UUID> runOf(UUID card, String actor) {
        CardScope scope = access.scope(actor, Permission.READ, AsOf.now());
        return store.read(c -> {
            String id = one(c, "SELECT run_id FROM workflow_runs WHERE card_id = ?", card);
            Run r = id == null ? null : run(c, UUID.fromString(id), false);
            return r == null || !sees(c, r, actor, scope) ? Optional.<UUID>empty() : Optional.of(r.id());
        });
    }

    /** The runs in one state that the actor sees, newest first, at most {@code most}. */
    public List<WorkflowRun> runs(WorkflowState state, int most, String actor) {
        CardScope scope = access.scope(actor, Permission.READ, AsOf.now());
        return store.read(c -> {
            List<WorkflowRun> out = new ArrayList<>();
            if (!RecordsStore.person(c, actor)) {
                return out;
            }
            // only runs at a node where the actor holds some role, or that they wrote; then each is judged as one is
            try (PreparedStatement ps = c.prepareStatement("WITH RECURSIVE ids(id, depth) AS (SELECT ?::text, 0 UNION SELECT gm.group_id, ids.depth + 1 "
                    + "FROM group_members gm JOIN ids ON gm.member_id = ids.id WHERE gm.valid_from <= now() AND (gm.valid_to IS NULL OR gm.valid_to > now()) "
                    + "AND gm.tx_to IS NULL AND ids.depth < 16) SELECT r.run_id FROM workflow_runs r JOIN catalog_cards cc ON cc.card_id = r.card_id "
                    + "JOIN library_nodes v ON v.node_id = cc.volume_node_id WHERE r.state = ? AND (same_person(r.author, ?) OR EXISTS (SELECT 1 "
                    + "FROM role_assignments ra WHERE ra.principal_id IN (SELECT id FROM ids) AND ra.scope_path @> v.ltree_path AND ra.valid_from <= now() "
                    + "AND (ra.valid_to IS NULL OR ra.valid_to > now()) AND ra.tx_to IS NULL)) ORDER BY r.started_at DESC, r.run_id")) {
                ps.setFetchSize(100);
                RecordsStore.bind(ps, actor, state.name(), actor);
                try (ResultSet rs = ps.executeQuery()) {
                    while (out.size() < most && rs.next()) {
                        Run r = run(c, rs.getObject(1, UUID.class), false);
                        if (sees(c, r, actor, scope)) {
                            out.add(new WorkflowRun(r.id(), r.card(), r.definition(), r.author(), r.step(), r.state()));
                        }
                    }
                }
            }
            return out;
        });
    }

    /** A rejection's sentence, for whoever sees the run; empty when there is none or a shred emptied it. */
    public Optional<String> note(UUID id, String actor) {
        return store.read(c -> {
            Run r = id == null ? null : run(c, id, false);
            if (r == null || !sees(c, r, actor)) {
                return Optional.<String>empty();
            }
            return rows(c, "SELECT note_enc, key_enc FROM workflow_runs WHERE run_id = ?",
                    rs -> store.open(c, noteAad(id), rs.getBytes(1), rs.getBytes(2)), id).stream().filter(s -> s != null).findFirst();
        });
    }

    static String noteAad(UUID run) {
        return "suci-workflow/note/" + run;
    }

    // ------------------------------------------------------------------------------------------------------------------------ helpers

    private boolean sees(Connection c, Run r, String actor) throws SQLException {
        return sees(c, r, actor, access.scope(actor, Permission.READ, AsOf.now()));
    }

    private static boolean sees(Connection c, Run r, String actor, CardScope scope) throws SQLException {
        if (!RecordsStore.person(c, actor) || !scope.covers(r.callNumber())) {
            return false;
        }
        if (RecordsStore.samePerson(c, actor, r.author()) || holds(c, actor, RecordsVocabulary.WORKFLOW_MANAGE, r.path())
                || holds(c, actor, RecordsVocabulary.AUDIT_READ, r.path())) {
            return true;
        }
        for (WorkflowStep s : r.steps()) {
            if (holds(c, actor, s.permission(), r.path())) {
                return true;
            }
        }
        return false;
    }

    private Run run(Connection c, UUID id, boolean lock) throws SQLException {
        return rows(c, "SELECT r.run_id, r.card_id, r.definition_id, r.author, r.step, r.state, r.shredded_at IS NOT NULL, v.node_id, v.ltree_path::text, "
                + "v.call_number, d.steps::text FROM workflow_runs r JOIN catalog_cards cc ON cc.card_id = r.card_id "
                + "JOIN library_nodes v ON v.node_id = cc.volume_node_id JOIN workflow_definitions d ON d.definition_id = r.definition_id WHERE r.run_id = ?"
                + (lock ? " FOR UPDATE OF r" : ""),
                rs -> new Run(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4), rs.getInt(5),
                        WorkflowState.valueOf(rs.getString(6)), rs.getBoolean(7), rs.getObject(8, UUID.class), rs.getString(9),
                        CallNumber.parse(rs.getString(10)), steps(rs.getString(11))), id).stream().findFirst().orElse(null);
    }

    private static void task(Connection c, Run r, int step) throws SQLException {
        exec(c, "INSERT INTO tasks (kind, node_id, card_id, subject_id, by_permission) VALUES (?, ?, ?, ?, ?)", RecordsVocabulary.TASK_REVIEW_STEP,
                r.volume(), r.card(), r.id(), r.steps().get(step).permission());
    }

    private void closeTasks(Connection c, UUID run, String by, String state, String note) throws SQLException {
        for (String task : RecordsStore.strings(c, "SELECT task_id FROM tasks WHERE kind = ? AND subject_id = ? AND state = 'OPEN' FOR UPDATE",
                RecordsVocabulary.TASK_REVIEW_STEP, run)) {
            store.closeTask(c, UUID.fromString(task), by, state, note);
        }
    }

    /** The steps of a definition from the schema's jsonb (whose shape workflow_steps_ok fixes). */
    static List<WorkflowStep> steps(String json) {
        List<WorkflowStep> out = new ArrayList<>();
        Matcher m = STEP.matcher(json);
        while (m.find()) {
            Matcher p = PERMISSION.matcher(m.group());
            Matcher n = PEOPLE.matcher(m.group());
            if (!p.find() || !n.find()) {
                throw new IllegalStateException("a workflow step is not readable");
            }
            out.add(new WorkflowStep(p.group(1), Integer.parseInt(n.group(1))));
        }
        return out;
    }

    private static boolean walled(Connection c, String person, String path) throws SQLException {
        return exists(c, "SELECT 1 FROM walled_paths(?::text, now(), now()) w WHERE w.ltree_path @> ?::ltree", person, path);
    }

    private static boolean manages(Connection c, String actor) throws SQLException {
        return anywhere(c, actor, RecordsVocabulary.WORKFLOW_MANAGE);
    }

    /** Whether an active person holds the permission through a role anywhere (their own or a group's). */
    private static boolean anywhere(Connection c, String actor, String permission) throws SQLException {
        for (String path : RecordsStore.strings(c, "SELECT DISTINCT scope_path::text FROM role_assignments ra JOIN role_permissions rp "
                + "ON rp.role_id = ra.role_id WHERE rp.permission = ? AND ra.tx_to IS NULL", permission)) {
            if (holds(c, actor, permission, path)) {
                return true;
            }
        }
        return false;
    }
}
