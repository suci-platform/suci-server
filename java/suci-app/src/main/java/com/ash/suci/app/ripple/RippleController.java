// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.ripple;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.workflow.PgRecordTasks;
import com.ash.suci.ripple.AnswerNotices;
import com.ash.suci.ripple.Owner;
import com.ash.suci.ripple.PgVolumeOwners;
import com.ash.suci.ripple.Reader;
import com.ash.suci.ripple.RippleException;
import com.ash.suci.ripple.RippleRun;
import com.ash.suci.ripple.RippleRuns;
import com.ash.suci.ripple.TaskState;
import com.ash.suci.ripple.TaskView;
import com.ash.suci.ripple.Tasks;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The ripple over HTTP (S16 §5). Every refusal to show is one 404 per kind of thing, word for word: a task, notice, run, Edition or Volume the
 * caller may not see answers exactly as one that is not there, and so does an id that is not an id. A run is shown to {@code ripple.oversee}
 * alone; to anyone else it is the 404 of a missing run.
 *
 * <ul>
 * <li>{@code GET /api/v1/tasks?state=&limit=}, {@code GET /api/v1/tasks/{id}}, {@code POST /api/v1/tasks/{id}/close}
 * ({@code {"state":"DONE"|"DISMISSED","note":"..."}}). The S17 kinds are read with the ripple's ({@code PgRecordTasks}) and
 * are not closed here.</li>
 * <li>{@code GET /api/v1/editions/{card}/affected}: the documents the Edition's ripple reached that the caller reads; no total.</li>
 * <li>{@code GET /api/v1/notices}, {@code POST /api/v1/notices/{answerId}/seen}.</li>
 * <li>{@code GET /api/v1/ripples/{cardId}}.</li>
 * <li>{@code GET} and {@code PUT /api/v1/volumes/{id}/owner} ({@code {"person":"..."}}, {@code {"group":"..."}}, or {@code {}} for the
 * Volume's curators).</li>
 * </ul>
 */
@RestController
public class RippleController {

    static final String NO_TASK = "There is no such task.", NO_RUN = "There is no such ripple.", NO_EDITION = "There is no such Edition.",
            NO_NOTICE = "There is no such notice.", NO_VOLUME = "There is no such Volume.";

    private final Tasks tasks;
    private final AnswerNotices notices;
    private final RippleRuns runs;
    private final PgVolumeOwners owners;
    private final RippleReaders readers;
    private final Entitlements entitlements;
    private final PgRecordTasks records;

    public RippleController(Tasks tasks, AnswerNotices notices, RippleRuns runs, PgVolumeOwners owners, RippleReaders readers, Entitlements entitlements,
            PgRecordTasks records) {
        this.tasks = tasks;
        this.notices = notices;
        this.runs = runs;
        this.owners = owners;
        this.readers = readers;
        this.entitlements = entitlements;
        this.records = records;
    }

    /** {@code note} is one sentence, for DONE and DISMISSED alike. */
    public record Close(String state, String note) {
    }

    /** One of {@code person} and {@code group}, or neither for the Volume's curators. */
    public record NewOwner(String person, String group) {
    }

    @GetMapping("/api/v1/tasks")
    public Map<String, Object> list(@RequestParam(name = "state", required = false) String state, @RequestParam(name = "limit", required = false) Integer limit,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Reader r = reader(p);
        TaskState s = state == null || state.isBlank() ? TaskState.OPEN : taskState(state, "state is open, done or dismissed.");
        int most = limit == null ? Tasks.MOST : limit;
        if (most < 1 || most > Tasks.MOST) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "limit is between 1 and " + Tasks.MOST + ".");
        }
        List<TaskView> found = call(() -> tasks.list(r, s, most));
        List<Map<String, Object>> items = new ArrayList<>(found.stream().map(RippleController::task).toList());
        if (!r.agent()) {
            items.addAll(records.list(r.principal(), s.name(), most).stream().map(RippleController::recordView).toList());
        }
        // each list is newest first; together they are cut to the limit, newest first
        items.sort(Comparator.comparing((Map<String, Object> m) -> Instant.parse((String) m.get("createdAt"))).reversed());
        return Map.of("items", items.size() > most ? items.subList(0, most) : items);
    }

    @GetMapping("/api/v1/tasks/{id}")
    public Map<String, Object> one(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Reader r = reader(p);
        UUID task = id(id, NO_TASK);
        try {
            return task(call(() -> tasks.get(r, task)));
        } catch (SuciException e) {
            if (e.errorCode() != ErrorCode.NOT_FOUND) {
                throw e;
            }
            return recordView(recordTask(r, task).orElseThrow(() -> e));
        }
    }

    @PostMapping("/api/v1/tasks/{id}/close")
    public Map<String, Object> close(@PathVariable("id") String id, @RequestBody(required = false) Close b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Reader r = reader(p);
        UUID task = id(id, NO_TASK);
        String why = "state is done or dismissed.";
        TaskState to = b == null || b.state() == null ? null : taskState(b.state(), why);
        if (to == null || to == TaskState.OPEN) {
            throw new SuciException(ErrorCode.BAD_REQUEST, why);
        }
        try {
            return task(call(() -> tasks.close(r, task, to, b.note())));
        } catch (SuciException e) {
            if (e.errorCode() == ErrorCode.NOT_FOUND && recordTask(r, task).isPresent()) {
                throw new SuciException(ErrorCode.CONFLICT, "This task closes when its work is done.");
            }
            throw e;
        }
    }

    @GetMapping("/api/v1/editions/{card}/affected")
    public Map<String, Object> affected(@PathVariable("card") String card, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Reader r = reader(p);
        UUID c = id(card, NO_EDITION);
        List<Tasks.Affected> found = call(() -> tasks.affected(r, c));
        return Map.of("items", found.stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("document", a.document().toString());
            m.put("callNumber", a.callNumber());
            m.put("kind", a.kind().code());
            return m;
        }).toList());
    }

    @GetMapping("/api/v1/notices")
    public Map<String, Object> notices(@RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Reader r = reader(p);
        List<AnswerNotices.Notice> found = call(() -> notices.list(r));
        return Map.of("items", found.stream().map(n -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("answerId", n.answer().toString());
            m.put("state", n.state());
            m.put("createdAt", n.createdAt().toString());
            m.put("sentence", n.sentence());
            m.put("answerLink", "/api/v1/reading-rooms/answers/" + n.answer());
            m.put("diffLink", "/api/v1/editions/diff?volume=" + URLEncoder.encode(n.volume(), StandardCharsets.UTF_8) + "&from=" + n.from() + "&to=" + n.to());
            return m;
        }).toList());
    }

    @PostMapping("/api/v1/notices/{answerId}/seen")
    public Map<String, Object> seen(@PathVariable("answerId") String answerId, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Reader r = reader(p);
        UUID answer = id(answerId, NO_NOTICE);
        boolean changed = call(() -> notices.seen(r, answer));
        return Map.of("answerId", answer.toString(), "state", "SEEN", "changed", changed);
    }

    @GetMapping("/api/v1/ripples/{cardId}")
    public Map<String, Object> run(@PathVariable("cardId") String cardId, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Reader r = reader(p);
        UUID card = id(cardId, NO_RUN);
        RippleRun run = call(() -> runs.get(r, card));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runId", run.run().toString());
        m.put("card", run.card().toString());
        m.put("previousCard", run.previousCard().toString());
        m.put("diffId", run.diff() == null ? null : run.diff().toString());
        m.put("state", run.state().name());
        m.put("truncated", run.truncated());
        m.put("withheld", run.withheld());
        m.put("startedAt", run.startedAt() == null ? null : run.startedAt().toString());
        m.put("finishedAt", run.finishedAt() == null ? null : run.finishedAt().toString());
        return m;
    }

    @GetMapping("/api/v1/volumes/{id}/owner")
    public Map<String, Object> owner(@PathVariable("id") String id, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Reader r = reader(p);
        UUID volume = id(id, NO_VOLUME);
        return owner(call(() -> owners.get(r, volume)));
    }

    @PutMapping("/api/v1/volumes/{id}/owner")
    public Map<String, Object> setOwner(@PathVariable("id") String id, @RequestBody(required = false) NewOwner b, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        Reader r = reader(p);
        UUID volume = id(id, NO_VOLUME);
        String person = b == null || b.person() == null || b.person().isBlank() ? null : b.person().strip();
        String group = b == null || b.group() == null || b.group().isBlank() ? null : b.group().strip();
        if (person != null && group != null) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "An owner is a person or a group, not both.");
        }
        Owner o = person != null ? new Owner.Person(person) : group != null ? new Owner.Group(group) : new Owner.Curators();
        return owner(call(() -> owners.set(r, volume, o)));
    }

    // ------------------------------------------------------------------------------------------------------------------------------ helpers

    private Optional<PgRecordTasks.RecordTask> recordTask(Reader r, UUID task) {
        return r.agent() ? Optional.empty() : records.get(r.principal(), task);
    }

    /** An S17 task in the same shape as a ripple's, with what it is about in {@code subjectId} and {@code cardId}. */
    static Map<String, Object> recordView(PgRecordTasks.RecordTask t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("taskId", t.id().toString());
        m.put("kind", t.kind());
        m.put("document", t.document() == null ? null : t.document().toString());
        m.put("callNumber", t.callNumber());
        m.put("subjectId", t.subject().toString());
        if (RecordsVocabulary.TASK_REVIEW_STEP.equals(t.kind())) {
            m.put("runId", t.subject().toString());                     // the run to approve or reject
        }
        m.put("cardId", t.card() == null ? null : t.card().toString());
        m.put("state", t.state());
        m.put("createdAt", t.createdAt().toString());
        m.put("dueAt", t.dueAt() == null ? null : t.dueAt().toString());
        m.put("closedAt", t.closedAt() == null ? null : t.closedAt().toString());
        m.put("shredded", t.shredded());
        m.put("sentence", t.sentence());
        m.put("mayClose", false);
        return m;
    }

    private Reader reader(Principal p) {
        return readers.of(entitlements.requireUser(p));
    }

    /** An id that is not a UUID names nothing: the same 404 as one that is not there. */
    static UUID id(String given, String missing) {
        try {
            return UUID.fromString(given == null ? "" : given.strip());
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.NOT_FOUND, missing);
        }
    }

    static TaskState taskState(String given, String why) {
        try {
            return TaskState.valueOf(given.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, why);
        }
    }

    /** The ripple's refusals as the API's: not found is 404, a refusal to act on what the caller sees is 403, a bad value 400. */
    static <T> T call(Supplier<T> body) {
        try {
            return body.get();
        } catch (RippleException e) {
            throw new SuciException(switch (e.kind()) {
                case NOT_FOUND -> ErrorCode.NOT_FOUND;
                case FORBIDDEN -> ErrorCode.FORBIDDEN;
                case INVALID -> ErrorCode.BAD_REQUEST;
            }, e.getMessage());
        }
    }

    static Map<String, Object> task(TaskView t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("taskId", t.task().toString());
        m.put("kind", t.kind().code());
        m.put("document", t.document().toString());
        m.put("callNumber", t.callNumber());
        m.put("shelfId", t.shelf() == null ? null : t.shelf().toString());
        m.put("state", t.state().name());
        m.put("createdAt", t.createdAt() == null ? null : t.createdAt().toString());
        m.put("replacedAt", t.replacedAt() == null ? null : t.replacedAt().toString());
        m.put("closedAt", t.closedAt() == null ? null : t.closedAt().toString());
        m.put("note", t.note());
        m.put("shredded", t.shredded());
        m.put("source", t.source());
        m.put("facts", t.facts());
        m.put("quads", t.quads());
        m.put("sentence", t.sentence());
        m.put("mayClose", t.mayClose());
        return m;
    }

    static Map<String, Object> owner(Owner o) {
        Map<String, Object> m = new LinkedHashMap<>();
        switch (o) {
            case Owner.Person x -> {
                m.put("owner", "PERSON");
                m.put("person", x.principal());
            }
            case Owner.Group x -> {
                m.put("owner", "GROUP");
                m.put("group", x.group());
            }
            case Owner.Curators x -> m.put("owner", "CURATORS");
        }
        return m;
    }
}
