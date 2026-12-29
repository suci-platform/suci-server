// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * The change feed (F-EVT-01): {@code GET /api/v1/feed?cursor=&under=&kinds=&limit=&wait=} pulls (a long poll with {@code wait}), and the same
 * address with {@code Accept: text/event-stream} streams pages as server-sent events (each event's id is the cursor after it, so
 * {@code Last-Event-ID} resumes). {@code GET /api/v1/feed/snapshot} pages through what the caller sees now; {@code DELETE /api/v1/feed?cursor=}
 * closes a feed.
 */
@RestController
public class FeedController {

    /** A stream ends after this long; the client reconnects with its last cursor. */
    static final Duration STREAM = Duration.ofMinutes(5);

    private final FeedService feed;
    /** Open streams on this node, by subscription ("s:") and by principal ("p:"); each change is one atomic merge. */
    private final java.util.concurrent.ConcurrentHashMap<String, Integer> streams = new java.util.concurrent.ConcurrentHashMap<>();
    private final FeedSettings settings;
    private final Entitlements entitlements;

    public FeedController(FeedService feed, FeedSettings settings, Entitlements entitlements) {
        this.feed = feed;
        this.settings = settings;
        this.entitlements = entitlements;
    }

    @GetMapping(path = "/api/v1/feed", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> pull(@RequestParam(name = "cursor", required = false) String cursor, @RequestParam(name = "under", required = false) String under,
            @RequestParam(name = "kinds", required = false) String kinds, @RequestParam(name = "limit", required = false) String limit,
            @RequestParam(name = "wait", required = false) String wait, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return feed.pull(entitlements.requireUser(p), cursor, under, kinds, number("limit", limit), number("wait", wait), "API");
    }

    @GetMapping(path = "/api/v1/feed", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam(name = "cursor", required = false) String cursor, @RequestParam(name = "under", required = false) String under,
            @RequestParam(name = "kinds", required = false) String kinds, @RequestParam(name = "limit", required = false) String limit,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        Integer asked = number("limit", limit);
        int most = asked == null ? FeedService.DEFAULT_LIMIT : asked;
        if (most < 1 || most > FeedSettings.MAX_LIMIT) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "limit is a number from 1 to " + FeedSettings.MAX_LIMIT + ".");
        }
        String from = lastEventId != null && !lastEventId.isBlank() ? lastEventId : cursor;
        Map.Entry<FeedService.Open, FeedCrypto.Cursor> start = feed.stream(who, from, under, kinds);
        String subscription = start.getKey().subscription().id().toString();
        if (!take(who, subscription)) {
            throw new SuciException(ErrorCode.TOO_MANY, "This feed or you have as many streams open as allowed: close one first.");
        }
        SseEmitter emitter;
        try {
            emitter = new SseEmitter(STREAM.plusSeconds(30).toMillis());
            Thread.ofVirtual().name("suci-feed-sse").start(() -> run(emitter, start.getKey(), start.getValue(), most, who, subscription));
        } catch (RuntimeException e) {
            give(who, subscription);
            throw e;
        }
        return emitter;
    }

    private void run(SseEmitter emitter, FeedService.Open open, FeedCrypto.Cursor from, int most, String who, String subscription) {
        FeedCrypto.Cursor at = from;
        long end = System.nanoTime() + STREAM.toNanos();
        long beat = System.nanoTime() + settings.beat().toNanos();
        try {
            // the first message is the cursor to resume from, so a client that starts without one has it before any event
            cursor(emitter, open, at);
            while (System.nanoTime() < end) {
                FeedService.Result r = feed.page(open, at, most);
                at = r.next();
                if (!((List<?>) r.body().get("events")).isEmpty()) {
                    if (!feed.open(open.subscription().id())) {
                        break;
                    }
                    emitter.send(SseEmitter.event().id((String) r.body().get("cursor")).name("page").data(r.body(), MediaType.APPLICATION_JSON));
                }
                if (System.nanoTime() >= beat) {
                    if (!feed.open(open.subscription().id())) {
                        break;
                    }
                    // the cursor on every beat, events or not: Last-Event-ID then resumes past what was scanned, not from the last event
                    cursor(emitter, open, at);
                    beat += settings.beat().toNanos();
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(settings.pollMillis()));
            }
            emitter.complete();
        } catch (IOException e) {
            emitter.completeWithError(e);                // the client went away
        } catch (RuntimeException e) {
            emitter.complete();                          // closed, refused, or the key cannot be opened: the client starts again
        } finally {
            give(who, subscription);
        }
    }

    private static void cursor(SseEmitter emitter, FeedService.Open open, FeedCrypto.Cursor at) throws IOException {
        String sealed = FeedCrypto.seal(open.keys(), at);
        emitter.send(SseEmitter.event().id(sealed).name("cursor").data(Map.of("events", List.of(), "cursor", sealed), MediaType.APPLICATION_JSON));
    }

    /** Counts a stream in, if both its subscription and its principal are under their caps on this node. */
    private boolean take(String who, String subscription) {
        if (streams.merge("s:" + subscription, 1, Integer::sum) > settings.streamsPerSubscription()) {
            streams.computeIfPresent("s:" + subscription, (k, n) -> n == 1 ? null : n - 1);
            return false;
        }
        if (streams.merge("p:" + who, 1, Integer::sum) > settings.streamsPerPrincipal()) {
            streams.computeIfPresent("p:" + who, (k, n) -> n == 1 ? null : n - 1);
            streams.computeIfPresent("s:" + subscription, (k, n) -> n == 1 ? null : n - 1);
            return false;
        }
        return true;
    }

    private void give(String who, String subscription) {
        streams.computeIfPresent("s:" + subscription, (k, n) -> n == 1 ? null : n - 1);
        streams.computeIfPresent("p:" + who, (k, n) -> n == 1 ? null : n - 1);
    }

    @GetMapping(path = "/api/v1/feed/snapshot", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> snapshot(@RequestParam(name = "page", required = false) String page, @RequestParam(name = "under", required = false) String under,
            @RequestParam(name = "kinds", required = false) String kinds, @RequestParam(name = "limit", required = false) String limit,
            @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        return feed.snapshot(entitlements.requireUser(p), page, under, kinds, number("limit", limit), "API");
    }

    @DeleteMapping("/api/v1/feed")
    public ResponseEntity<Void> close(@RequestParam(name = "cursor") String cursor, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        feed.close(entitlements.requireUser(p), cursor);
        return ResponseEntity.noContent().build();
    }

    private static Integer number(String name, String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(text.strip());
        } catch (NumberFormatException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, name + " is a whole number.");
        }
    }
}
