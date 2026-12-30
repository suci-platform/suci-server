// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.diff;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.asof.AsOfScope;
import com.ash.suci.app.security.Entitlements;
import com.ash.suci.app.security.Principal;
import com.ash.suci.core.CallNumber;
import com.ash.suci.diff.DiffReader;
import com.ash.suci.diff.Section;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The diff over HTTP (S16 §5): {@code GET /api/v1/editions/diff?volume=&from=&to=&section=&cursor=&limit=}. {@code from} and {@code to} are
 * Edition numbers or instants. The answer is the diff (200), a job id while it is still being worked out (202), or the 404 of a missing
 * Volume, word for word, for a Volume or an Edition the caller may not read, that is not there, or that was shredded.
 */
@RestController
public class DiffController {

    static final int DEFAULT_LIMIT = 200;

    private final DiffReader reader;
    private final DiffViewers viewers;
    private final AsOfScope asOf;
    private final Entitlements entitlements;

    public DiffController(DiffReader reader, DiffViewers viewers, AsOfScope asOf, Entitlements entitlements) {
        this.reader = reader;
        this.viewers = viewers;
        this.asOf = asOf;
        this.entitlements = entitlements;
    }

    @GetMapping("/api/v1/editions/diff")
    public ResponseEntity<Map<String, Object>> diff(@RequestParam(name = "volume", required = false) String volume,
            @RequestParam(name = "from", required = false) String from, @RequestParam(name = "to", required = false) String to,
            @RequestParam(name = "section", required = false) String section, @RequestParam(name = "cursor", required = false) String cursor,
            @RequestParam(name = "limit", required = false) Integer limit, @RequestAttribute(Principal.ATTRIBUTE) Principal p) {
        String who = entitlements.requireUser(p);
        CallNumber cn;
        try {
            cn = CallNumber.parse(volume == null ? "" : volume.strip());
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "volume is a Call Number, such as cn=Credit Policy,ou=Risk,o=Bank.");
        }
        DiffReader.Bound a = bound("from", from), b = bound("to", to);
        DiffReader.Request request = new DiffReader.Request(cn, a, b, section(section), cursor(cursor), limit == null ? DEFAULT_LIMIT : limit);
        Instant now = Instant.now();
        // a side named by an instant is a read as of a time, so it takes one of the reader's as-of places, as the Time Machine does
        boolean then = a instanceof DiffReader.At || b instanceof DiffReader.At;
        try (AsOfScope.Permit held = asOf.permit(who, then ? new AsOfScope.Pair(now, now, true, false) : AsOfScope.Pair.now(now))) {
            DiffReader.Answer answer = reader.read(viewers.of(who), request);
            return switch (answer) {
                case DiffReader.Shown s -> ResponseEntity.ok(s.body());
                case DiffReader.Accepted q -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("state", "PENDING");
                    out.put("jobId", q.diffId().toString());
                    out.put("sentence", q.sentence());
                    yield ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
                }
                case DiffReader.Missing m -> throw new SuciException(ErrorCode.NOT_FOUND, m.sentence());
                case DiffReader.Refused r -> throw new SuciException(ErrorCode.BAD_REQUEST, r.sentence());
            };
        }
    }

    /** An Edition number, or an instant such as 2026-03-01T00:00:00Z. */
    static DiffReader.Bound bound(String name, String given) {
        if (given == null || given.isBlank()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, name + " is an Edition number or an instant, such as 2026-03-01T00:00:00Z.");
        }
        String s = given.strip();
        if (s.chars().allMatch(Character::isDigit)) {
            try {
                return new DiffReader.Version(Integer.parseInt(s));
            } catch (NumberFormatException e) {
                throw new SuciException(ErrorCode.BAD_REQUEST, name + " is an Edition number or an instant, such as 2026-03-01T00:00:00Z.");
            }
        }
        try {
            return new DiffReader.At(Instant.parse(s));
        } catch (DateTimeParseException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, name + " is an Edition number or an instant, such as 2026-03-01T00:00:00Z.");
        }
    }

    static Section section(String given) {
        if (given == null || given.isBlank()) {
            return null;
        }
        try {
            return Section.valueOf(given.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "section is numbers, triples or text.");
        }
    }

    static int cursor(String given) {
        if (given == null || given.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(given.strip());
        } catch (NumberFormatException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "The cursor is not one this server gave.");
        }
    }
}
