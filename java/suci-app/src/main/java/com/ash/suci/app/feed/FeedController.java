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
    /** A comment line at this fixed beat, whatever happens: it keeps proxies open and its timing says nothing. */
    static final Duration BEAT = Duration.ofSeconds(15);

    private final FeedService feed;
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
        SseEmitter emitter = new SseEmitter(STREAM.plusSeconds(30).toMillis());
        Thread.ofVirtual().name("suci-feed-sse").start(() -> {
            FeedCrypto.Cursor at = start.getValue();
            long end = System.nanoTime() + STREAM.toNanos();
            long beat = System.nanoTime() + BEAT.toNanos();
            try {
                // the first message is the cursor to resume from, so a client that starts without one has it before any event
                emitter.send(SseEmitter.event().id(FeedCrypto.seal(start.getKey().keys(), at)).name("cursor").data(Map.of("events", List.of(),
                        "cursor", FeedCrypto.seal(start.getKey().keys(), at)), MediaType.APPLICATION_JSON));
                while (System.nanoTime() < end) {
                    FeedService.Result r = feed.page(start.getKey(), at, most);
                    at = r.next();
                    if (!((List<?>) r.body().get("events")).isEmpty()) {
                        emitter.send(SseEmitter.event().id((String) r.body().get("cursor")).name("page").data(r.body(), MediaType.APPLICATION_JSON));
                    }
                    if (System.nanoTime() >= beat) {
                        if (!feed.open(start.getKey().subscription().id())) {
                            break;
                        }
                        emitter.send(SseEmitter.event().comment("beat"));
                        beat += BEAT.toNanos();
                    }
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(settings.pollMillis()));
                }
                emitter.complete();
            } catch (IOException | IllegalStateException e) {
                emitter.completeWithError(e);            // the client went away
            } catch (SuciException e) {
                emitter.complete();                      // closed, or the key cannot be opened: the client starts again
            }
        });
        return emitter;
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
