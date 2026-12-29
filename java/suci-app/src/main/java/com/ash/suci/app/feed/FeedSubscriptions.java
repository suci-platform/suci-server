// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.feed;

import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.OutboxCursor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The feed's subscriptions ({@code feed_subscriptions}) and where a new one starts. A subscription holds no progress of a pull reader: its cursor
 * does. A new one starts at the log's settled head, so it hears what commits from then on and never a row that commits late below it.
 */
@Component
public class FeedSubscriptions {

    /** The log the feed reads. */
    static final String LOG = "publication_log";
    /** The {@code work_queue} kind whose one row carries the sweeper's progress ({@link FeedSweeper}). */
    static final String SWEEP = "feed.sweep";
    /** How many windows a start walks before it gives up on reaching the head (a long transaction holds it below). */
    static final int MOST_WINDOWS = 400;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A subscription, as the feed reads it. {@code under} is null for everywhere the principal may read. */
    record Subscription(UUID id, String principal, CallNumber under, Set<FeedKind> kinds, byte[] sealedKey, String mode, String state) {
    }

    /** A settled position and the gap above it being waited out. */
    record Settled(long position, OutboxCursor.Pending pending) {
    }

    private final FeedCrypto crypto;
    private final FeedSettings settings;

    public FeedSubscriptions(FeedCrypto crypto, FeedSettings settings) {
        this.crypto = crypto;
        this.settings = settings;
    }

    /**
     * A new pull subscription of {@code principal}, in {@code c}'s transaction. Past their limit of open ones, their oldest is closed: a client
     * that lost its cursors must not lock itself out.
     */
    UUID create(Connection c, String principal, UUID underNode, Set<FeedKind> kinds) throws SQLException {
        UUID id;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO feed_subscriptions (principal_id, under_node_id, kinds, key_enc, created_by) "
                + "VALUES (?, ?, ?, ?, ?) RETURNING subscription_id")) {
            ps.setString(1, principal);
            ps.setObject(2, underNode);
            ps.setArray(3, kinds.containsAll(EnumSet.allOf(FeedKind.class)) ? null : c.createArrayOf("text", FeedKind.wires(kinds).toArray()));
            ps.setBytes(4, crypto.newSealedKey(c));
            ps.setString(5, principal);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                id = (UUID) rs.getObject(1);
            }
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE feed_subscriptions SET state = 'CLOSED', closed_at = now() WHERE subscription_id IN ("
                + "SELECT subscription_id FROM feed_subscriptions WHERE principal_id = ? AND mode = 'PULL' AND state <> 'CLOSED' "
                + "ORDER BY created_at DESC, subscription_id OFFSET ?)")) {
            ps.setString(1, principal);
            ps.setInt(2, settings.pullSubscriptions());
            ps.executeUpdate();
        }
        return id;
    }

    Optional<Subscription> find(Connection c, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT s.subscription_id, s.principal_id, n.call_number, s.kinds, s.key_enc, s.mode, s.state "
                + "FROM feed_subscriptions s LEFT JOIN library_nodes n ON n.node_id = s.under_node_id WHERE s.subscription_id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Array kinds = rs.getArray(4);
                Set<FeedKind> k = kinds == null ? EnumSet.allOf(FeedKind.class) : FeedKind.parse(String.join(",", (String[]) kinds.getArray()));
                String under = rs.getString(3);
                return Optional.of(new Subscription((UUID) rs.getObject(1), rs.getString(2), under == null ? null : CallNumber.parse(under), k,
                        rs.getBytes(5), rs.getString(6), rs.getString(7)));
            }
        }
    }

    /** Closes a subscription of {@code principal}; false when it has none such open. */
    boolean close(Connection c, UUID id, String principal) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE feed_subscriptions SET state = 'CLOSED', closed_at = now() WHERE subscription_id = ? "
                + "AND principal_id = ? AND state <> 'CLOSED'")) {
            ps.setObject(1, id);
            ps.setString(2, principal);
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * Where a new subscription starts: the sweeper's last settled position (read in {@code c}'s snapshot, so inside a REPEATABLE READ
     * transaction it is one whose rows that snapshot already sees), walked on to the head.
     */
    Settled start(Connection c) throws SQLException {
        Settled from = recorded(c).orElse(null);
        if (from == null) {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COALESCE(min(position) - 1, 0) FROM " + LOG)) {
                rs.next();
                from = new Settled(rs.getLong(1), null);
            }
        }
        return walk(c, from, settings.window());
    }

    /** Walks a settled position on as far as the log is settled, a window at a time. */
    static Settled walk(Connection c, Settled from, int window) throws SQLException {
        Settled at = from;
        for (int i = 0; i < MOST_WINDOWS; i++) {
            OutboxCursor.Horizon h = OutboxCursor.horizon(c, LOG, at.position(), window, at.pending());
            Settled next = new Settled(h.upTo(), h.pending());
            boolean moved = next.position() > at.position();
            at = next;
            if (!moved) {
                break;
            }
        }
        return at;
    }

    /** The settled position the sweeper recorded last, if any. */
    static Optional<Settled> recorded(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT payload FROM work_queue WHERE kind = ? AND state = 'READY' ORDER BY work_id LIMIT 1")) {
            ps.setString(1, SWEEP);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                JsonNode p = JSON.readTree(rs.getString(1));
                if (!p.has("settled")) {
                    return Optional.empty();
                }
                return Optional.of(new Settled(p.path("settled").asLong(), pending(p.path("pending"))));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                return Optional.empty();
            }
        }
    }

    static OutboxCursor.Pending pending(JsonNode p) {
        if (p == null || p.isMissingNode() || p.isNull()) {
            return null;
        }
        return new OutboxCursor.Pending(p.path("position").asLong(), p.path("seenBy").asLong(),
                p.path("barrier").isNull() || p.path("barrier").isMissingNode() ? null : p.path("barrier").asLong());
    }

    static ObjectNode json(OutboxCursor.Pending p) {
        if (p == null) {
            return null;
        }
        ObjectNode n = JSON.createObjectNode().put("position", p.position()).put("seenBy", p.seenBy());
        if (p.barrier() == null) {
            n.putNull("barrier");
        } else {
            n.put("barrier", p.barrier());
        }
        return n;
    }
}
