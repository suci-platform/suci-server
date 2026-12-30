// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.librarian;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reading Rooms over HTTP (S14 §6). A room is a view of a Shelf (owner decision 6), so a hidden or missing Shelf is the Shelves 404 word for
 * word, and an agent is refused as one. Only {@code POST} asks; any other method on {@code .../ask} answers 405.
 *
 * <ul>
 * <li>{@code POST /api/v1/reading-rooms/{shelfId}/ask} {@code {question, validAt?, knownAt?, askKey}}: JSON, or with
 * {@code Accept: text/event-stream} the same answer as events {@code passages}, one {@code sentence} each, then {@code done} (sent when the
 * whole answer is checked: streaming sentence by sentence is first on the cut line; no event carries a timing).</li>
 * <li>{@code GET /api/v1/reading-rooms?cursor=}: the rooms the reader sees, the latest asked in first.</li>
 * <li>{@code GET /api/v1/reading-rooms/answers?cursor=}: the reader's own answers. {@code GET .../answers/{id}}: one, checked again now.</li>
 * <li>{@code POST /api/v1/reading-rooms/answers/{id}/replay}: SAME, DIFFERENT or CANNOT_REPLAY, for the asker only.</li>
 * </ul>
 */
@RestController
public class LibrarianController {

    private static final Set<String> FIELDS = Set.of("question", "validAt", "knownAt", "askKey");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Librarian librarian;
    private final Entitlements entitlements;

    public LibrarianController(Librarian librarian, Entitlements entitlements) {
        this.librarian = librarian;
        this.entitlements = entitlements;
    }

    @PostMapping("/api/v1/reading-rooms/{shelfId}/ask")
    public ResponseEntity<?> ask(@PathVariable("shelfId") String shelfId, @RequestBody(required = false) JsonNode body,
            @RequestHeader(name = "Accept", required = false) String accept, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        boolean stream = accept != null && accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE);
        Map<String, Object> answer;
        try {
            answer = librarian.ask(who, shelfId, ask(body));
        } catch (SuciException e) {
            if (!stream) {
                throw e;
            }
            // a JSON problem cannot be written to a caller that accepts only events (Fable L14): the same status and sentence, as an event
            Map<String, Object> problem = new LinkedHashMap<>();
            problem.put("status", e.errorCode().httpStatus());
            problem.put("code", e.errorCode().code());
            problem.put("detail", e.getMessage());
            StringBuilder b = new StringBuilder();
            event(b, "error", problem);
            return ResponseEntity.status(e.errorCode().httpStatus()).contentType(MediaType.TEXT_EVENT_STREAM).body(b.toString());
        }
        if (stream) {
            return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(events(answer));
        }
        return ResponseEntity.ok(answer);
    }

    @GetMapping("/api/v1/reading-rooms")
    public Map<String, Object> rooms(@RequestParam(name = "cursor", required = false) String cursor,
            @RequestParam(name = "limit", required = false) String limit, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return librarian.rooms(entitlements.requireUser(p), cursor, limit(limit));
    }

    @GetMapping("/api/v1/reading-rooms/answers")
    public Map<String, Object> answers(@RequestParam(name = "cursor", required = false) String cursor,
            @RequestParam(name = "limit", required = false) String limit, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return librarian.mine(entitlements.requireUser(p), cursor, limit(limit));
    }

    @GetMapping("/api/v1/reading-rooms/answers/{answerId}")
    public Map<String, Object> answer(@PathVariable("answerId") String answerId, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return librarian.read(entitlements.requireUser(p), answerId);
    }

    @PostMapping("/api/v1/reading-rooms/answers/{answerId}/replay")
    public Map<String, Object> replay(@PathVariable("answerId") String answerId, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return librarian.replay(entitlements.requireUser(p), answerId);
    }

    /** The body read strictly: an unknown field or a wrong type is refused in one sentence. */
    static Librarian.Ask ask(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A question is a JSON object with question and askKey.");
        }
        body.fieldNames().forEachRemaining(f -> {
            if (!FIELDS.contains(f)) {
                throw new SuciException(ErrorCode.BAD_REQUEST, "A question has the fields " + String.join(", ", new TreeSet<>(FIELDS)) + ".");
            }
        });
        return new Librarian.Ask(text(body, "question"), instant(body, "validAt"), instant(body, "knownAt"), text(body, "askKey"));
    }

    /** The answer as server-sent events: the passages, each kept sentence, then the result. */
    static String events(Map<String, Object> answer) {
        StringBuilder b = new StringBuilder();
        Map<String, Object> head = new LinkedHashMap<>();
        head.put("answerId", answer.get("answerId"));
        head.put("validAt", answer.get("validAt"));
        head.put("knownAt", answer.get("knownAt"));
        head.put("asOf", answer.get("asOf"));
        head.put("passages", answer.get("passages"));
        event(b, "passages", head);
        Object sentences = answer.get("sentences");
        if (sentences instanceof List<?> list) {
            for (Object s : list) {
                event(b, "sentence", s);
            }
        }
        Map<String, Object> done = new LinkedHashMap<>();
        done.put("answerId", answer.get("answerId"));
        done.put("result", answer.get("result"));
        done.put("message", answer.get("message"));
        done.put("dropped", answer.get("dropped"));
        if (answer.containsKey("retryAt")) {
            done.put("retryAt", answer.get("retryAt"));
        }
        event(b, "done", done);
        return b.toString();
    }

    private static void event(StringBuilder b, String name, Object data) {
        try {
            b.append("event: ").append(name).append('\n').append("data: ").append(JSON.writeValueAsString(data)).append("\n\n");
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The answer could not be written.", e);
        }
    }

    private static String text(JsonNode body, String field) {
        JsonNode n = body.path(field);
        if (n.isMissingNode() || n.isNull()) {
            return null;
        }
        if (!n.isTextual()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, field + " is a text.");
        }
        return n.asText();
    }

    private static Instant instant(JsonNode body, String field) {
        String t = text(body, field);
        if (t == null || t.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(t.strip());
        } catch (DateTimeParseException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, field + " is an ISO-8601 time such as 2026-06-30T00:00:00Z.");
        }
    }

    private static int limit(String text) {
        if (text == null || text.isBlank()) {
            return 50;
        }
        try {
            return Integer.parseInt(text.strip());
        } catch (NumberFormatException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "limit is a whole number.");
        }
    }
}
