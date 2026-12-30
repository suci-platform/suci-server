// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.asof;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.epoch.EpochClock.Reading;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * The Time Machine's one helper (S14 §5): who sees what as of a pair of instants. Every as-of door asks here for the reader's scope and takes
 * its Editions from {@code ReaderSql}'s as-of forms, so no door writes its own as-of rule.
 *
 * <ul>
 * <li><b>The pair.</b> {@code validAt} (what was in force) and {@code knownAt} (what Sūci knew); either missing is now, and neither may be later
 * than now.</li>
 * <li><b>Scope</b> (owner decision 4). As of a time, the reader's Library Card as of {@code knownAt}, met with their card now: what they could
 * read then and may read now. For an agent, the people behind it, at both instants ({@link Authority#scope} and {@link Authority#scopeNow}
 * each meet them). A reader revoked since does not read again by scrubbing back; a reader granted since does not read what they could not
 * read then.</li>
 * <li><b>Editions.</b> {@code ReaderSql.editionAsOf}: the Edition the rule gave then, still readable now.</li>
 * <li><b>Cap.</b> At most {@link #PER_READER} as-of requests running per reader, whatever the door.</li>
 * </ul>
 * The card as of a time is never cached (as every as-of answer). Thread-safe: the only shared state is the count of each reader's running
 * requests, a {@link ConcurrentHashMap} changed by atomic {@code compute} calls.
 */
@Component
public class AsOfScope {

    /** As-of requests one reader may have running at once. */
    public static final int PER_READER = 2;
    static final String BUSY = "You already have two requests as of another time running; wait for one to finish.";

    /**
     * The instants of one request. {@code asOf}: the caller named a time (either one); then the Editions come from the as-of rule.
     * {@code then}: the reader's card as of {@code knownAt} must be met as well (a known time earlier than the request's now).
     */
    public record Pair(Instant validAt, Instant knownAt, boolean asOf, boolean then) {

        /** Now, both instants the same. */
        public static Pair now(Instant now) {
            return new Pair(now, now, false, false);
        }

        /** The pair a request names (either may be null: now). Not checked against now here: see {@link #notLater}. */
        public static Pair of(Instant validAt, Instant knownAt, Instant now) {
            Instant v = validAt == null ? now : validAt, k = knownAt == null ? now : knownAt;
            boolean asOf = validAt != null || knownAt != null;
            return new Pair(v, k, asOf, asOf && k.isBefore(now));
        }

        /** Refuses either instant later than {@code now}, with one sentence (S11's rule). */
        public void notLater(Instant now) {
            AsOfScope.notLater("validAt", validAt, now);
            AsOfScope.notLater("knownAt", knownAt, now);
        }
    }

    private final Authority authority;
    private final ConcurrentHashMap<String, Integer> running = new ConcurrentHashMap<>();

    public AsOfScope(Authority authority) {
        this.authority = authority;
    }

    /** Refuses a time later than {@code now}: a reader sees the Editions already in effect, so a later one would show those not yet. */
    public static void notLater(String name, Instant given, Instant now) {
        if (given != null && given.isAfter(now)) {
            throw new SuciException(ErrorCode.BAD_REQUEST, name + " may not be later than now.");
        }
    }

    /** {@link #scope(Authority, Reading, String, Permission, Pair)} with this component's {@link Authority}. */
    public SubtreeScope scope(Reading now, String principal, Permission permission, Pair at) {
        return scope(authority, now, principal, permission, at);
    }

    /**
     * The subtrees where the principal holds {@code permission} for a read at {@code at}: their card now ({@code now}, one reading of the
     * epochs), met, when the pair reaches back ({@link Pair#then}), with their card as of {@code knownAt}. Never wider than the card now.
     * Not for the development stand-in, whom every caller treats first.
     */
    public static SubtreeScope scope(Authority authority, Reading now, String principal, Permission permission, Pair at) {
        SubtreeScope current = authority.scopeNow(now, principal, permission);
        if (!at.then() || current.allowed().isEmpty()) {
            return current;
        }
        SubtreeScope then = authority.scope(principal, permission, new AsOf(at.knownAt(), at.knownAt()));
        return SubtreeScope.intersect(then, current);
    }

    /** Whether the principal may read {@code node} for a read at {@code at} (the development stand-in always may). */
    public boolean covers(String principal, CallNumber node, Pair at) {
        if (authority.standIn(principal)) {
            return true;
        }
        return scope(authority.read(), principal, Permission.READ, at).covers(node);
    }

    /** One of the reader's {@link #PER_READER} as-of places; given back when closed. A request of now takes none. */
    public final class Permit implements AutoCloseable {
        private final String who;
        private boolean closed;              // one request's own, on its own thread

        private Permit(String who) {
            this.who = who;
        }

        /** Gives the place back; a second close does nothing. */
        @Override
        public void close() {
            if (who != null && !closed) {
                closed = true;
                running.computeIfPresent(who, (k, n) -> n <= 1 ? null : n - 1);
            }
        }
    }

    /** A place for a request at {@code at}: none needed for a request of now; refused (429, one sentence) past {@link #PER_READER}. */
    public Permit permit(String who, Pair at) {
        if (!at.asOf()) {
            return new Permit(null);
        }
        boolean[] got = new boolean[1];
        running.compute(who, (k, n) -> {
            int c = n == null ? 0 : n;
            got[0] = c < PER_READER;
            return got[0] ? c + 1 : (c == 0 ? null : c);
        });
        if (!got[0]) {
            throw new SuciException(ErrorCode.TOO_MANY, BUSY);
        }
        return new Permit(who);
    }

    /** How many as-of requests the reader has running (tests). */
    int running(String who) {
        return running.getOrDefault(who, 0);
    }
}
