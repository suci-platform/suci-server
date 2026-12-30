// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.workflow;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.dock.DockService;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.workflow.PgWorkflows;
import com.ash.suci.records.workflow.WorkflowDefinition;
import com.ash.suci.records.workflow.WorkflowRun;
import com.ash.suci.records.workflow.WorkflowState;
import com.ash.suci.records.workflow.WorkflowStep;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Review workflows over HTTP (S17 §7, §9). A caller without the right gets the 404 of a missing workflow, node or review, never a 403.
 *
 * <ul>
 * <li>{@code GET /api/v1/workflows}; {@code POST /api/v1/workflows} {@code {"code","steps":[{"permission","people"}]}} (workflow.manage).</li>
 * <li>{@code POST /api/v1/workflows/bindings} {@code {"node","definition","reason"}}: proposes workflow.bind (workflow.manage at the node; a
 * second person approves it at {@code /api/v1/admin/changes/{id}/approve}); {@code GET /api/v1/workflows/bindings?node=}.</li>
 * <li>{@code GET /api/v1/workflows/runs?state=&limit=}: the runs the caller sees; {@code GET /api/v1/workflows/runs/{id}}; {@code POST …/approve}; {@code POST …/reject} {@code {"reason"}}.</li>
 * </ul>
 */
@RestController
public class WorkflowsController {

    /** Runs in one list, at most. */
    static final int MOST_RUNS = 100;

    private final PgWorkflows workflows;
    private final DockService dock;
    private final Entitlements entitlements;

    public WorkflowsController(PgWorkflows workflows, DockService dock, Entitlements entitlements) {
        this.workflows = workflows;
        this.dock = dock;
        this.entitlements = entitlements;
    }

    public record Step(String permission, Integer people) {
    }

    public record Define(String code, List<Step> steps) {
    }

    public record Bind(String node, String definition, String reason) {
    }

    public record Reject(String reason) {
    }

    @GetMapping("/api/v1/workflows")
    public Map<String, Object> list(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return Map.of("items", call(() -> workflows.definitions(who)).stream().map(WorkflowsController::definition).toList());
    }

    @PostMapping("/api/v1/workflows")
    public Map<String, Object> define(@RequestBody(required = false) Define b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        List<Step> given = b == null || b.steps() == null ? List.of() : b.steps();
        // the steps are built only after the caller's right: without it they hear of no workflow, whatever they sent
        UUID id = call(() -> workflows.defineFrom(b == null ? null : b.code(),
                () -> given.stream().map(s -> new WorkflowStep(s.permission(), s.people() == null ? 0 : s.people())).toList(), who));
        return Map.of("definitionId", id.toString());
    }

    @PostMapping("/api/v1/workflows/bindings")
    public Map<String, Object> bind(@RequestBody(required = false) Bind b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = node(b == null ? null : b.node());
        UUID definition;
        try {
            definition = b == null || b.definition() == null ? null : UUID.fromString(b.definition().strip());
        } catch (IllegalArgumentException e) {
            definition = null;
        }
        UUID chosen = definition;
        UUID change = call(() -> workflows.proposeBinding(node, chosen, b == null ? null : b.reason(), who));
        return Map.of("changeId", change.toString(), "state", "PROPOSED");
    }

    @GetMapping("/api/v1/workflows/bindings")
    public Map<String, Object> bound(@RequestParam(name = "node", required = false) String at, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber node = node(at);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("node", node.toString());
        m.put("definition", call(() -> workflows.bound(node, who)).map(WorkflowsController::definition).orElse(null));
        return m;
    }

    @GetMapping("/api/v1/workflows/runs")
    public Map<String, Object> runs(@RequestParam(name = "state", required = false) String state, @RequestParam(name = "limit", required = false) Integer limit,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        WorkflowState wanted;
        try {
            wanted = state == null || state.isBlank() ? WorkflowState.OPEN : WorkflowState.valueOf(state.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "state is open, approved, rejected or withdrawn.");
        }
        int most = limit == null ? MOST_RUNS : limit;
        if (most < 1 || most > MOST_RUNS) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "limit is between 1 and " + MOST_RUNS + ".");
        }
        return Map.of("items", call(() -> workflows.runs(wanted, most, who)).stream().map(WorkflowsController::runView).toList());
    }

    @GetMapping("/api/v1/workflows/runs/{id}")
    public Map<String, Object> run(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        return view(id(id), who);
    }

    @PostMapping("/api/v1/workflows/runs/{id}/approve")
    public Map<String, Object> approve(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID run = id(id);
        call(() -> {
            workflows.approve(run, who);
            return null;
        });
        dock.wake();                                        // the last approval queued the graph step
        return view(run, who);
    }

    @PostMapping("/api/v1/workflows/runs/{id}/reject")
    public Map<String, Object> reject(@PathVariable("id") String id, @RequestBody(required = false) Reject b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        UUID run = id(id);
        call(() -> {
            workflows.reject(run, b == null ? null : b.reason(), who);
            return null;
        });
        return view(run, who);
    }

    private Map<String, Object> view(UUID id, String who) {
        WorkflowRun r = call(() -> workflows.run(id, who)).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, PgWorkflows.NO_RUN));
        Map<String, Object> m = runView(r);
        m.put("reason", call(() -> workflows.note(id, who)).orElse(null));
        return m;
    }

    private static Map<String, Object> runView(WorkflowRun r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runId", r.id().toString());
        m.put("cardId", r.cardId().toString());
        m.put("definitionId", r.definitionId().toString());
        m.put("author", r.author());
        m.put("step", r.step());
        m.put("state", r.state().name());
        return m;
    }

    static Map<String, Object> definition(WorkflowDefinition d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("definitionId", d.id().toString());
        m.put("code", d.code());
        m.put("version", d.version());
        m.put("steps", d.steps().stream().map(s -> Map.of("permission", s.permission(), "people", s.people())).toList());
        m.put("sha256", d.sha256());
        return m;
    }

    /** An id that is not a UUID names nothing: the same 404 as a review that is not there. */
    private static UUID id(String given) {
        try {
            return UUID.fromString(given.strip());
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, PgWorkflows.NO_RUN);
        }
    }

    private static CallNumber node(String given) {
        try {
            return CallNumber.parse(given == null ? "" : given.strip());
        } catch (RuntimeException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, PgWorkflows.NO_NODE);
        }
    }

    /** The records' refusals as the API's: missing 404, a rule 409, a bad value 400, a failure 500. */
    static <T> T call(Supplier<T> body) {
        try {
            return body.get();
        } catch (RecordsException e) {
            throw new SuciException(switch (e.kind()) {
                case MISSING -> ErrorCode.NOT_FOUND;
                case REFUSED -> ErrorCode.CONFLICT;
                case INVALID -> ErrorCode.BAD_REQUEST;
                case FAILED -> ErrorCode.FAILED;
            }, e.getMessage());
        }
    }
}
