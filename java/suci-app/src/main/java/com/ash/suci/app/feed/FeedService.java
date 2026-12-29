// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.feed.FeedSubscriptions.Settled;
import com.ash.suci.app.feed.FeedSubscriptions.Subscription;
import com.ash.suci.app.security.Authority;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.persistence.OutboxCursor;
import com.ash.suci.persistence.PgStacks;
import com.ash.suci.persistence.ReaderSql;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * The change feed's door (F-EVT-01), the same for REST, SSE and MCP: pull with an opaque cursor, long-poll, the snapshot to start from, and
 * closing. A page is {@code {events, cursor}} and nothing else: no "more", no lag, no total. Replies without a wait end on a fixed step from
 * their start; a long poll that finds nothing answers at its wait boundary.
 */
@Component
public class FeedService {

    static final int DEFAULT_LIMIT = 100;
    static final String NO_FEED = "There is no such feed.";
    static final String CLOSED = "This feed was closed: start a new one.";
    static final String EXPIRED = "This cursor is older than the feed keeps: start again from a snapshot.";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A subscription opened for one call or stream: its keys, opened once. */
    record Open(Subscription subscription, FeedCrypto.Keys keys) {
    }

    /** What a page returns, and the cursor it leaves (opened, for a stream to go on from). */
    record Result(Map<String, Object> body, FeedCrypto.Cursor next) {
    }

    private final DataSource ds;
    private final FeedReader reader;
    private final FeedSubscriptions subscriptions;
    private final FeedCrypto crypto;
    private final FeedSettings settings;
    private final Authority authority;
    private final PgStacks stacks;
    private final String nodeId;

    public FeedService(DataSource ds, FeedReader reader, FeedSubscriptions subscriptions, FeedCrypto crypto, FeedSettings settings, Authority authority,
            PgStacks stacks, SuciConfig config) {
        this.ds = ds;
        this.reader = reader;
        this.subscriptions = subscriptions;
        this.crypto = crypto;
        this.settings = settings;
        this.authority = authority;
        this.stacks = stacks;
        this.nodeId = config.node().id();
    }

    /**
     * {@code GET /api/v1/feed}: without a cursor, a new subscription from the log's settled head; with one, the page after it. {@code wait}
     * seconds (at most 25): a long poll.
     */
    public Map<String, Object> pull(String who, String cursor, String under, String kinds, Integer limit, Integer wait, String via) {
        long started = System.nanoTime();
        long[] idleUntil = {0};
        try {
            return pull(who, cursor, under, kinds, limit, wait, via, started, idleUntil);
        } finally {
            // every exit ends on the step, refusals included; a long poll that found nothing at its wait boundary
            if (idleUntil[0] != 0) {
                until(idleUntil[0]);
            } else {
                pad(started);
            }
        }
    }

    private Map<String, Object> pull(String who, String cursor, String under, String kinds, Integer limit, Integer wait, String via, long started,
            long[] idleUntil) {
        int most = bounded("limit", limit, DEFAULT_LIMIT, 1, FeedSettings.MAX_LIMIT);
        int seconds = bounded("wait", wait, 0, 0, FeedSettings.MAX_WAIT_SECONDS);
        Map<String, Object> detail = new TreeMap<>();
        detail.put("via", via);
        Open open;
        FeedCrypto.Cursor from;
        if (cursor == null || cursor.isBlank()) {
            Start s = begin(who, under, kinds, "feed.read", detail);
            open = s.open();
            from = s.cursor();
        } else {
            open = continued(who, cursor, under, kinds, "feed.read", detail);
            from = FeedCrypto.open(open.keys(), cursor);
            if (from == null) {
                audit(who, "feed.read", "feed", "DENIED", detail);
                throw new SuciException(ErrorCode.NOT_FOUND, NO_FEED);
            }
            expired(who, from, detail);
        }
        detail.put("subscription", open.subscription().id().toString());
        long deadline = started + TimeUnit.SECONDS.toNanos(seconds);
        Result r;
        while (true) {
            r = page(open, from, most);
            if (!events(r).isEmpty() || System.nanoTime() >= deadline) {
                break;
            }
            from = r.next();
            long left = deadline - System.nanoTime();
            LockSupport.parkNanos(Math.min(left, TimeUnit.MILLISECONDS.toNanos(settings.pollMillis())));
        }
        audit(who, "feed.read", open.subscription().id().toString(), "ALLOWED", detail);
        if (events(r).isEmpty() && seconds > 0) {
            idleUntil[0] = deadline;
        }
        return r.body();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> events(Result r) {
        return (List<Object>) r.body().get("events");
    }

    /** Opens a stream (SSE): the subscription and where it starts, judged and audited as a pull is. */
    Map.Entry<Open, FeedCrypto.Cursor> stream(String who, String cursor, String under, String kinds) {
        long started = System.nanoTime();
        try {
            return openStream(who, cursor, under, kinds);
        } finally {
            pad(started);
        }
    }

    private Map.Entry<Open, FeedCrypto.Cursor> openStream(String who, String cursor, String under, String kinds) {
        Map<String, Object> detail = new TreeMap<>();
        detail.put("via", "SSE");
        if (cursor == null || cursor.isBlank()) {
            Start s = begin(who, under, kinds, "feed.read", detail);
            audit(who, "feed.read", s.open().subscription().id().toString(), "ALLOWED", detail);
            return Map.entry(s.open(), s.cursor());
        }
        Open open = continued(who, cursor, under, kinds, "feed.read", detail);
        FeedCrypto.Cursor from = FeedCrypto.open(open.keys(), cursor);
        if (from == null) {
            audit(who, "feed.read", "feed", "DENIED", detail);
            throw new SuciException(ErrorCode.NOT_FOUND, NO_FEED);
        }
        expired(who, from, detail);
        audit(who, "feed.read", open.subscription().id().toString(), "ALLOWED", detail);
        return Map.entry(open, from);
    }

    /** Whether a subscription is still open (a stream asks now and then: a feed closed elsewhere ends its streams). */
    boolean open(java.util.UUID id) {
        try (Connection c = ds.getConnection()) {
            return subscriptions.find(c, id).map(s -> !"CLOSED".equals(s.state())).orElse(false);
        } catch (SQLException e) {
            throw new IllegalStateException("the feed could not be read", e);
        }
    }

    /** One page of an open subscription, judged with the subscriber's rights at this call. */
    Result page(Open open, FeedCrypto.Cursor from, int limit) {
        Subscription s = open.subscription();
        FeedReader.Page p;
        try {
            p = reader.page(s, reader.viewer(s.principal()), from.position(), from.pending(), limit, settings.window());
        } catch (SQLException e) {
            throw new IllegalStateException("the change feed could not be read", e);
        }
        List<Map<String, Object>> events = new ArrayList<>(p.events().size());
        for (Map<String, Object> e : p.events()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("eventId", FeedCrypto.eventId(open.keys(), (Long) e.get(FeedReader.POSITION), (String) e.get("kind")));
            e.forEach((k, v) -> {
                if (!FeedReader.POSITION.equals(k)) {
                    out.put(k, v);
                }
            });
            events.add(out);
        }
        FeedCrypto.Cursor next = new FeedCrypto.Cursor(s.id(), p.position(), p.pending());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("events", events);
        body.put("cursor", FeedCrypto.seal(open.keys(), next));
        return new Result(body, next);
    }

    /**
     * {@code GET /api/v1/feed/snapshot}: what the subscriber sees now, a page at a time ({@code {items, page, cursor}}; {@code page} only while
     * there is more of what they see), and the cursor to follow the feed from. The cursor and the first page come from one REPEATABLE READ
     * transaction: everything at or below the cursor is in the snapshot, and what comes after may be told again (the feed is at least once).
     */
    public Map<String, Object> snapshot(String who, String page, String under, String kinds, Integer limit, String via) {
        long started = System.nanoTime();
        try {
            return snapshot(who, page, under, kinds, limit, via, started);
        } finally {
            pad(started);
        }
    }

    private Map<String, Object> snapshot(String who, String page, String under, String kinds, Integer limit, String via, long started) {
        int most = bounded("limit", limit, DEFAULT_LIMIT, 1, FeedSettings.MAX_LIMIT);
        Map<String, Object> detail = new TreeMap<>();
        detail.put("via", via);
        Open open;
        FeedCrypto.Cursor cursor;
        String after;
        List<Map<String, Object>> items;
        if (page == null || page.isBlank()) {
            Set<FeedKind> k = kinds(kinds);
            CallNumber u = under(who, under, "feed.snapshot", detail);
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                try {
                    Settled start = subscriptions.start(c);
                    UUID id = subscriptions.create(c, who, u == null ? null : node(c, u), k);
                    Subscription s = subscriptions.find(c, id).orElseThrow();
                    open = new Open(s, keys(s));
                    cursor = new FeedCrypto.Cursor(id, start.position(), start.pending());
                    items = documents(c, s, reader.viewer(who), "", most + 1);
                    c.commit();
                } catch (SQLException | RuntimeException e) {
                    c.rollback();
                    throw e;
                }
            } catch (KeyException e) {
                throw new SuciException(ErrorCode.UNAVAILABLE, "The change feed needs a key ring, and none is open.");
            } catch (SQLException e) {
                throw new IllegalStateException("the snapshot could not be read", e);
            }
            after = "";
        } else {
            open = continued(who, page, under, kinds, "feed.snapshot", detail);
            Map.Entry<FeedCrypto.Cursor, String> token = FeedCrypto.openPage(open.keys(), page);
            if (token == null) {
                audit(who, "feed.snapshot", "feed", "DENIED", detail);
                throw new SuciException(ErrorCode.NOT_FOUND, NO_FEED);
            }
            cursor = token.getKey();
            expired(who, cursor, detail);
            after = token.getValue();
            try (Connection c = ds.getConnection()) {
                items = documents(c, open.subscription(), reader.viewer(who), after, most + 1);
            } catch (SQLException e) {
                throw new IllegalStateException("the snapshot could not be read", e);
            }
        }
        detail.put("subscription", open.subscription().id().toString());
        Map<String, Object> body = new LinkedHashMap<>();
        boolean more = items.size() > most;
        List<Map<String, Object>> sent = more ? items.subList(0, most) : items;
        List<Map<String, Object>> clean = new ArrayList<>();
        String last = after;
        for (Map<String, Object> i : sent) {
            last = (String) i.get(FeedReader.POSITION);
            Map<String, Object> m = new LinkedHashMap<>(i);
            m.remove(FeedReader.POSITION);
            clean.add(m);
        }
        body.put("items", clean);
        if (more) {
            body.put("page", FeedCrypto.sealPage(open.keys(), cursor, last));
        }
        body.put("cursor", FeedCrypto.seal(open.keys(), cursor));
        audit(who, "feed.snapshot", open.subscription().id().toString(), "ALLOWED", detail);
        return body;
    }

    /** {@code DELETE /api/v1/feed}: closes the feed a cursor belongs to. */
    public void close(String who, String cursor) {
        long started = System.nanoTime();
        try {
            closeFeed(who, cursor);
        } finally {
            pad(started);
        }
    }

    private void closeFeed(String who, String cursor) {
        Map<String, Object> detail = new TreeMap<>();
        UUID id = FeedCrypto.subscriptionOf(cursor);
        boolean closed = false;
        if (id != null) {
            try (Connection c = ds.getConnection()) {
                Optional<Subscription> s = subscriptions.find(c, id);
                if (s.isPresent() && s.get().principal().equals(who) && "PULL".equals(s.get().mode()) && opens(s.get(), cursor)) {
                    closed = subscriptions.close(c, id, who);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("the feed could not be closed", e);
            }
        }
        if (!closed) {
            audit(who, "feed.close", "feed", "DENIED", detail);
            throw new SuciException(ErrorCode.NOT_FOUND, NO_FEED);
        }
        audit(who, "feed.close", id.toString(), "ALLOWED", detail);
    }

    private boolean opens(Subscription s, String token) {
        FeedCrypto.Keys k = keys(s);
        return FeedCrypto.open(k, token) != null || FeedCrypto.openPage(k, token) != null;
    }

    private record Start(Open open, FeedCrypto.Cursor cursor) {
    }

    private Start begin(String who, String under, String kinds, String action, Map<String, Object> detail) {
        Set<FeedKind> k = kinds(kinds);
        CallNumber u = under(who, under, action, detail);
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(true);
            Settled start = subscriptions.start(c);
            UUID id;
            c.setAutoCommit(false);
            try {
                id = subscriptions.create(c, who, u == null ? null : node(c, u), k);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
            Subscription s = subscriptions.find(c, id).orElseThrow();
            return new Start(new Open(s, keys(s)), new FeedCrypto.Cursor(id, start.position(), start.pending()));
        } catch (KeyException e) {
            throw new SuciException(ErrorCode.UNAVAILABLE, "The change feed needs a key ring, and none is open.");
        } catch (SQLException e) {
            throw new IllegalStateException("the feed could not be started", e);
        }
    }

    /** The open subscription a cursor or page token names, if it is the caller's and still open; under and kinds may only repeat its own. */
    private Open continued(String who, String token, String under, String kinds, String action, Map<String, Object> detail) {
        UUID id = FeedCrypto.subscriptionOf(token);
        Optional<Subscription> found = Optional.empty();
        if (id != null) {
            try (Connection c = ds.getConnection()) {
                found = subscriptions.find(c, id);
            } catch (SQLException e) {
                throw new IllegalStateException("the feed could not be read", e);
            }
        }
        // someone else's subscription is answered as one that does not exist
        if (found.isEmpty() || !found.get().principal().equals(who) || !"PULL".equals(found.get().mode())) {
            audit(who, action, "feed", "DENIED", detail);
            throw new SuciException(ErrorCode.NOT_FOUND, NO_FEED);
        }
        Subscription s = found.get();
        if ("CLOSED".equals(s.state())) {
            audit(who, action, s.id().toString(), "DENIED", detail);
            throw new SuciException(ErrorCode.GONE, CLOSED);
        }
        if (under != null && !under.isBlank() && (s.under() == null || !s.under().equals(parse(under)))) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A cursor continues its own feed: leave under out or repeat its own.");
        }
        if (kinds != null && !kinds.isBlank() && !kinds(kinds).equals(s.kinds())) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "A cursor continues its own feed: leave kinds out or repeat its own.");
        }
        return new Open(s, keys(s));
    }

    private FeedCrypto.Keys keys(Subscription s) {
        try {
            return crypto.open(s.sealedKey());
        } catch (KeyException e) {
            throw new SuciException(ErrorCode.UNAVAILABLE, "The change feed's key cannot be opened on this node.");
        }
    }

    /** A cursor whose next rows the log no longer keeps answers 410: replaying from it would skip them. */
    private void expired(String who, FeedCrypto.Cursor cursor, Map<String, Object> detail) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT min(position) FROM publication_log");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            long first = rs.getLong(1);
            if (!rs.wasNull() && cursor.position() < first - 1) {
                audit(who, "feed.read", cursor.subscription().toString(), "DENIED", detail);
                throw new SuciException(ErrorCode.GONE, EXPIRED);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the change feed could not be read", e);
        }
    }

    /** The documents a subscriber sees now, after {@code after} (an ltree path) in path order; each item carries its path under POSITION. */
    private List<Map<String, Object>> documents(Connection c, Subscription s, FeedReader.Viewer v, String after, int limit) throws SQLException {
        if (v.blocked() || (!v.everything() && v.read().allowed().isEmpty())) {
            return List.of();
        }
        String scope = v.everything() ? "TRUE" : "(n.ltree_path <@ ?::ltree[] AND NOT (n.ltree_path <@ ?::ltree[]))";
        String sql = "SELECT n.call_number, n.ltree_path::text, cc.version_num FROM library_nodes n "
                + "JOIN LATERAL (SELECT " + ReaderSql.editionNow("n.node_id") + " AS card) e ON e.card IS NOT NULL "
                + "JOIN catalog_cards cc ON cc.card_id = e.card WHERE n.node_type = 'VOLUME' AND " + scope
                + (s.under() == null ? "" : " AND n.ltree_path <@ ?::ltree") + (after.isEmpty() ? "" : " AND n.ltree_path > ?::ltree")
                + " ORDER BY n.ltree_path LIMIT ?";
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            if (!v.everything()) {
                ps.setArray(i++, c.createArrayOf("text", v.read().allowed().stream().map(CallNumber::ltree).toArray()));
                ps.setArray(i++, c.createArrayOf("text", v.read().denied().stream().map(CallNumber::ltree).toArray()));
            }
            if (s.under() != null) {
                ps.setString(i++, s.under().ltree());
            }
            if (!after.isEmpty()) {
                ps.setString(i++, after);
            }
            ps.setInt(i, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put(FeedReader.POSITION, rs.getString(2));
                    m.put("callNumber", rs.getString(1));
                    m.put("editionNo", rs.getInt(3));
                    out.add(m);
                }
            }
        }
        return out;
    }

    private static Set<FeedKind> kinds(String kinds) {
        try {
            return FeedKind.parse(kinds);
        } catch (IllegalArgumentException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "kinds is a comma-separated list of feed kinds, such as volume.edition.changed.");
        }
    }

    private static CallNumber parse(String under) {
        try {
            return CallNumber.parse(under.strip());
        } catch (RuntimeException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "under is a Call Number, such as ou=Risk,o=Bank.");
        }
    }

    /** The node a feed is narrowed to, if the caller may see it; a node they may not see is answered as one that does not exist. */
    private CallNumber under(String who, String under, String action, Map<String, Object> detail) {
        if (under == null || under.isBlank()) {
            return null;
        }
        CallNumber u = parse(under);
        // both halves are always asked, so a node that exists but is hidden costs what a node that does not exist costs
        boolean exists = stacks.exists(u);
        boolean reached = authority.reachable(who, List.of(u)).contains(u) | authority.standIn(who);
        boolean seen = exists & reached;
        if (!seen) {
            audit(who, action, "feed", "DENIED", detail);
            throw new SuciException(ErrorCode.NOT_FOUND, "There is no node " + u + ".");
        }
        return u;
    }

    private static UUID node(Connection c, CallNumber cn) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id FROM library_nodes WHERE call_number = ?")) {
            ps.setString(1, cn.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SuciException(ErrorCode.NOT_FOUND, "There is no node " + cn + ".");
                }
                return (UUID) rs.getObject(1);
            }
        }
    }

    private static int bounded(String name, Integer value, int dflt, int min, int max) {
        int v = value == null ? dflt : value;
        if (v < min || v > max) {
            throw new SuciException(ErrorCode.BAD_REQUEST, name + " is a number from " + min + " to " + max + ".");
        }
        return v;
    }

    /** Ends on the next whole step from {@code started}: how long the work took then shows only as the step. */
    private void pad(long started) {
        long step = TimeUnit.MILLISECONDS.toNanos(settings.padMillis());
        long spent = System.nanoTime() - started;
        until(started + (spent / step + 1) * step);
    }

    private static void until(long deadline) {
        for (long left; (left = deadline - System.nanoTime()) > 0;) {
            LockSupport.parkNanos(left);
        }
    }

    void audit(String who, String action, String target, String outcome, Map<String, Object> detail) {
        // events of content reached through system-admin are privileged reads, as every other content read is
        boolean privileged = "ALLOWED".equals(outcome) && reader.viewer(who).privileged();
        Authority.Behind behind = authority.standIn(who) ? new Authority.Behind(false, List.of(), true) : authority.behind(authority.read(), who);
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, on_behalf_of, action, target, "
                + "outcome, detail, privileged, node_id) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?)")) {
            ps.setString(1, who);
            ps.setString(2, behind.people().isEmpty() ? null : String.join(",", behind.people()));
            ps.setString(3, action);
            ps.setString(4, target);
            ps.setString(5, Objects.requireNonNull(outcome));
            ps.setString(6, JSON.writeValueAsString(detail));
            ps.setBoolean(7, privileged);
            ps.setString(8, nodeId);
            ps.executeUpdate();
        } catch (SQLException | com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("the audit log refused a line: " + e.getMessage(), e);
        }
    }
}
