// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.workflow;

import static com.ash.suci.records.workflow.WorkflowWorld.BANK;
import static com.ash.suci.records.workflow.WorkflowWorld.CREDIT;
import static com.ash.suci.records.workflow.WorkflowWorld.LIMITS;
import static com.ash.suci.records.workflow.WorkflowWorld.MARKET;
import static com.ash.suci.records.workflow.WorkflowWorld.POLICY;
import static com.ash.suci.records.workflow.WorkflowWorld.RISK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** S17 §7: definitions, maker-checker binding, the REVIEW hold, steps and who may decide them, rejection, and the review.step tasks. */
class PgWorkflowsTest {

    private WorkflowWorld w;

    @BeforeEach
    void open() throws SQLException {
        w = WorkflowWorld.create();
    }

    @AfterEach
    void close() throws SQLException {
        if (w != null) {
            w.close();
        }
    }

    private static void refused(Kind kind, String sentence, Executable call) {
        RecordsException e = assertThrows(RecordsException.class, call);
        assertEquals(kind, e.kind(), e.getMessage());
        assertEquals(sentence, e.getMessage());
    }

    @Test
    void definitionsNeedTheRightBeforeTheirInputIsReadAndAreVersionedAndHashed() throws SQLException {
        List<WorkflowStep> one = List.of(new WorkflowStep("content.curate", 2));
        // no right: the missing workflow, whatever was sent
        refused(Kind.MISSING, PgWorkflows.NO_WORKFLOW, () -> w.workflows.define("NOT A CODE", List.of(), "cora"));
        refused(Kind.MISSING, PgWorkflows.NO_WORKFLOW, () -> w.workflows.definitions("ivy"));
        refused(Kind.MISSING, PgWorkflows.NO_WORKFLOW, () -> w.workflows.defineFrom("x", () -> List.of(new WorkflowStep("bad", 9)), "ivy"));
        refused(Kind.INVALID, "A step names a permission and one to five people.",
                () -> w.workflows.defineFrom("x", () -> List.of(new WorkflowStep("bad", 9)), "ada"));
        refused(Kind.REFUSED, "The built-in workflow is not redefined.", () -> w.workflows.define("review-approve", one, "ada"));
        refused(Kind.INVALID, "A workflow has one to five steps.", () -> w.workflows.define("six", java.util.Collections.nCopies(6, one.getFirst()), "ada"));
        refused(Kind.INVALID, "A step names a permission the server knows.",
                () -> w.workflows.define("odd", List.of(new WorkflowStep("no.such", 1)), "ada"));
        UUID first = w.workflows.define("four-eyes", one, "ada");
        UUID second = w.workflows.define("four-eyes", one, "ada");
        assertEquals("1,2", w.one("SELECT string_agg(version::text, ',' ORDER BY version) FROM workflow_definitions WHERE code = 'four-eyes'"));
        assertFalse(first.equals(second));
        assertEquals(one, w.workflows.definitions("ada").stream().filter(d -> d.id().equals(first)).findFirst().orElseThrow().steps());
    }

    @Test
    void bindingIsProposedByOneAndApprovedByAnotherAndAHiddenNodeIsTheMissingOne() throws SQLException {
        UUID flow = w.builtIn();
        CallNumber nowhere = CallNumber.parse("ou=Nowhere,ou=Risk,o=Bank");
        // the same answer for no right and no node, even with a bad definition and reason
        for (String who : List.of("cora", "ivy")) {
            refused(Kind.MISSING, PgWorkflows.NO_NODE, () -> w.workflows.proposeBinding(CREDIT, null, "", who));
            refused(Kind.MISSING, PgWorkflows.NO_NODE, () -> w.workflows.bound(CREDIT, who));
        }
        refused(Kind.MISSING, PgWorkflows.NO_NODE, () -> w.workflows.proposeBinding(nowhere, flow, "Review these please.", "ada"));
        refused(Kind.MISSING, PgWorkflows.NO_WORKFLOW, () -> w.workflows.proposeBinding(CREDIT, UUID.randomUUID(), "", "ada"));
        refused(Kind.INVALID, "A reason is one sentence of at most 500 characters.", () -> w.workflows.proposeBinding(CREDIT, flow, " ", "ada"));

        UUID change = w.workflows.proposeBinding(RISK, flow, "New Editions here need review.", "ada");
        assertTrue(w.workflows.boundAt(CREDIT).isEmpty(), "nothing is bound until it is approved");
        assertThrows(PgAdminChanges.Refusal.class, () -> w.changes.approve(change, "ada", "mine", "workflow.bind"));
        w.changes.approve(change, "chloe", "agreed", "workflow.bind");
        assertEquals(flow, w.workflows.boundAt(CREDIT).orElseThrow().id(), "a binding covers the subtree");
        assertTrue(w.workflows.boundAt(BANK).isEmpty());

        UUID nearer = w.workflows.define("one-step", List.of(new WorkflowStep("content.curate", 1)), "ada");
        w.bind(CREDIT, nearer);
        assertEquals(nearer, w.workflows.boundAt(POLICY).orElseThrow().id(), "the nearest binding rules");

        // a wall the administrator is outside of makes the node missing for them
        wall(MARKET, "mona");
        refused(Kind.MISSING, PgWorkflows.NO_NODE, () -> w.workflows.proposeBinding(MARKET, flow, "Review these please.", "ada"));
    }

    @Test
    void anEditionUnderABindingIsHeldAndNobodyReadsItUntilTheLastApproval() throws SQLException {
        WorkflowWorld.Held before = w.acquire(POLICY, "wes", 1);
        w.bind(CREDIT, w.builtIn());
        assertFalse(w.gate(before, "wes"), "committed before the binding: no review is owed");
        assertFalse(w.gate(w.acquire(LIMITS, "mona", 1), "mona"), "nothing is bound over Market Risk");

        WorkflowWorld.Held h = w.acquire(POLICY, "wes", 2);
        assertTrue(w.gate(h, "wes"));
        assertEquals("REVIEW", w.one("SELECT reason FROM hold_shelf WHERE card_id = '" + h.card() + "' AND resolved_at IS NULL"));
        assertEquals("HELD", w.one("SELECT state FROM acquisitions WHERE card_id = '" + h.card() + "'"));
        assertEquals("f", w.one("SELECT edition_readable('" + h.card() + "', now())"));
        UUID run = w.run(h);
        assertEquals("content.curate", w.one("SELECT by_permission FROM tasks WHERE subject_id = '" + run + "' AND state = 'OPEN'"));

        // no curator releases or revalidates it past its workflow
        UUID hold = UUID.fromString(w.one("SELECT hold_id FROM hold_shelf WHERE card_id = '" + h.card() + "'"));
        assertFalse(w.shelf.released(hold, "cora", "released by hand, please"));
        assertFalse(w.shelf.revalidated(hold, "cora", "{}"));

        w.workflows.approve(run, "cora");
        assertEquals("1", w.one("SELECT step FROM workflow_runs WHERE run_id = '" + run + "'"));
        assertEquals("holdshelf.release", w.one("SELECT by_permission FROM tasks WHERE subject_id = '" + run + "' AND state = 'OPEN'"));
        assertTrue(w.gate(w.acquireAgain(h), "wes"), "one approval of two: still held");
        refused(Kind.REFUSED, PgWorkflows.ONE_STEP, () -> w.workflows.approve(run, "cora"));

        w.workflows.approve(run, "carl");
        assertEquals("APPROVED", w.one("SELECT state FROM workflow_runs WHERE run_id = '" + run + "'"));
        assertEquals("RELEASED", w.one("SELECT resolution FROM hold_shelf WHERE card_id = '" + h.card() + "'"));
        assertEquals("carl", w.one("SELECT resolved_by FROM hold_shelf WHERE card_id = '" + h.card() + "'"));
        assertEquals("f", w.one("SELECT edition_readable('" + h.card() + "', now())"), "readers wait for the publish step");
        PgDock.Work graph = w.dock.claim("n1", Duration.ofMinutes(5)).orElseThrow();
        assertTrue(graph.payloadJson().contains("graph"));
        assertFalse(w.workflows.holdForReview(graph, "n1", h.acquisition(), h.card(), "wes"), "an approved run owes nothing more");
        assertEquals("0", w.one("SELECT count(*) FROM tasks WHERE subject_id = '" + run + "' AND state = 'OPEN'"));
    }

    @Test
    void theAuthorAndTheirAgentDecideNothingAndARunIsMissingToWhoeverMayNotSeeIt() throws SQLException {
        w.bind(CREDIT, w.builtIn());
        WorkflowWorld.Held h = w.acquire(POLICY, "wesbot", 1);
        assertTrue(w.gate(h, "wesbot"));
        UUID run = w.run(h);
        // the agent's sponsor is its author: one person
        refused(Kind.REFUSED, PgWorkflows.AUTHOR, () -> w.workflows.approve(run, "wes"));
        refused(Kind.REFUSED, PgWorkflows.AUTHOR, () -> w.workflows.reject(run, "No.", "wes"));
        // a reader of the document with no step permission, an administrator who reads nothing, a stranger, an agent: missing
        for (String who : List.of("ivy", "ada", "mona", "wesbot", "nobody")) {
            refused(Kind.MISSING, PgWorkflows.NO_RUN, () -> w.workflows.approve(run, who));
            refused(Kind.MISSING, PgWorkflows.NO_RUN, () -> w.workflows.reject(run, "", who));
            assertTrue(w.workflows.run(run, who).isEmpty(), who);
        }
        refused(Kind.MISSING, PgWorkflows.NO_RUN, () -> w.workflows.approve(UUID.randomUUID(), "cora"));
        // a wall put up later takes the run from a curator outside it
        wall(CREDIT, "carl");
        refused(Kind.MISSING, PgWorkflows.NO_RUN, () -> w.workflows.approve(run, "cora"));
        assertTrue(w.tasks.list("cora", "OPEN", 100).isEmpty());
        assertEquals(1, w.tasks.list("carl", "OPEN", 100).size());
        assertEquals("0", w.one("SELECT count(*) FROM audit_log WHERE outcome NOT IN ('ALLOWED','DENIED','FAILED')"));
        assertTrue(Integer.parseInt(w.one("SELECT count(*) FROM audit_log WHERE action = 'workflow' AND outcome = 'DENIED'")) > 0);
    }

    @Test
    void aRejectionTakesOneSealedSentenceAndLeavesTheEditionHeld() throws SQLException {
        w.bind(CREDIT, w.builtIn());
        WorkflowWorld.Held h = w.acquire(POLICY, "wes", 1);
        assertTrue(w.gate(h, "wes"));
        UUID run = w.run(h);
        refused(Kind.INVALID, "A rejection is one sentence of at most 500 characters.", () -> w.workflows.reject(run, "two\nlines", "cora"));
        w.workflows.reject(run, "The limit in section two is wrong.", "cora");
        assertEquals("REJECTED", w.one("SELECT state FROM workflow_runs WHERE run_id = '" + run + "'"));
        assertEquals("f", w.one("SELECT position('limit' IN encode(note_enc, 'escape')) > 0 FROM workflow_runs WHERE run_id = '" + run + "'"));
        assertEquals("The limit in section two is wrong.", w.workflows.note(run, "carl").orElseThrow());
        assertEquals("1", w.one("SELECT count(*) FROM progress_events WHERE body ->> 'step' = 'review' AND body ->> 'state' = 'REJECTED'"));
        assertEquals(run, w.workflows.runOf(h.card(), "wes").orElseThrow(), "the author sees their run");
        assertEquals(List.of(run), w.workflows.runs(WorkflowState.REJECTED, 10, "carl").stream().map(WorkflowRun::id).toList());
        for (String who : List.of("ivy", "mona", "ada", "wesbot")) {
            assertTrue(w.workflows.runOf(h.card(), who).isEmpty(), who);
            assertTrue(w.workflows.runs(WorkflowState.REJECTED, 10, who).isEmpty(), who);
        }
        assertEquals("1", w.one("SELECT count(*) FROM hold_shelf WHERE card_id = '" + h.card() + "' AND resolved_at IS NULL"));
        assertEquals("f", w.one("SELECT edition_readable('" + h.card() + "', now())"));
        assertTrue(w.tasks.list("carl", "OPEN", 100).isEmpty());
        refused(Kind.REFUSED, PgWorkflows.FINISHED, () -> w.workflows.approve(run, "carl"));
    }

    @Test
    void aWithdrawalEndsTheRunAndItsTask() throws SQLException {
        w.bind(CREDIT, w.builtIn());
        WorkflowWorld.Held h = w.acquire(POLICY, "wes", 1);
        assertTrue(w.gate(h, "wes"));
        UUID run = w.run(h);
        UUID hold = UUID.fromString(w.one("SELECT hold_id FROM hold_shelf WHERE card_id = '" + h.card() + "'"));
        assertTrue(w.shelf.withdrawn(hold, "cora", "sent in error by mistake", c -> w.workflows.withdrawn(c, h.card(), "cora")));
        assertEquals("WITHDRAWN", w.one("SELECT state FROM workflow_runs WHERE run_id = '" + run + "'"));
        assertEquals("DISMISSED", w.one("SELECT state FROM tasks WHERE subject_id = '" + run + "'"));
    }

    @Test
    void aStepTaskIsShownOnlyToWhoMayDecideIt() throws SQLException {
        w.bind(CREDIT, w.builtIn());
        WorkflowWorld.Held h = w.acquire(POLICY, "wes", 1);
        assertTrue(w.gate(h, "wes"));
        for (String who : List.of("wes", "ivy", "ada", "mona", "wesbot")) {
            assertTrue(w.tasks.list(who, "OPEN", 100).isEmpty(), who);
        }
        PgRecordTasks.RecordTask task = w.tasks.list("cora", "OPEN", 100).getFirst();
        assertEquals("review.step", task.kind());
        assertEquals(POLICY.toString(), task.callNumber());
        assertEquals(h.card(), task.card());
        assertTrue(w.tasks.get("ivy", task.id()).isEmpty());
        w.workflows.approve(w.run(h), "cora");
        assertTrue(w.tasks.list("cora", "OPEN", 100).isEmpty(), "who approved one step is not asked for the next");
        assertEquals(1, w.tasks.list("carl", "OPEN", 100).size());
    }

    /** A wall around {@code node} with one person inside (opened as ruling 8 opens it: at once, with no change for the wall or its node). */
    private void wall(CallNumber node, String insider) throws SQLException {
        UUID wall = UUID.randomUUID();
        w.exec("INSERT INTO walls (wall_id, code, created_by) VALUES ('" + wall + "', 'W" + wall.toString().substring(0, 8).toUpperCase() + "', 'ada')");
        w.exec("INSERT INTO wall_states (wall_id, state, set_by) VALUES ('" + wall + "', 'OPEN', 'ada')");
        w.exec("INSERT INTO wall_nodes (wall_id, node_id, set_by) SELECT '" + wall + "', node_id, 'ada' FROM library_nodes WHERE call_number = '" + node + "'");
        UUID change = UUID.randomUUID();
        w.exec("INSERT INTO admin_changes (change_id, kind, payload, proposed_by, reason, state, decided_by, decided_at) VALUES ('" + change
                + "', 'wall.insider.add', '{}', 'ada', 'the desk is inside', 'APPROVED', 'chloe', now())");
        w.exec("INSERT INTO wall_insiders (wall_id, principal_id, set_by, change_id) VALUES ('" + wall + "', '" + insider + "', 'ada', '" + change + "')");
    }
}
