// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.store;

import com.ash.suci.core.CallNumber;
import com.ash.suci.llm.LlmGateway.Purpose;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Budgets ({@code llm_budgets}, {@code llm_budget_usage}, the append-only {@code llm_ledger}). Every budget whose subtree covers the
 * Edition's Volume applies, so Dock work is charged to the subtree whoever started it, and the tightest one decides.
 *
 * <p>Before any network call, {@link #reserve} takes the most a call can use from every covering budget, in {@code budget_id} order (two
 * reservations never deadlock), each by one conditional UPDATE that succeeds only if the budget still has room; if any budget has no room,
 * the whole reservation is rolled back. After the call, {@link #settle} replaces the reservation by what was used, or {@link #release}
 * gives it back. A reservation not closed by its expiry (its node stopped) is given back by {@link #sweep}. Settling, releasing and
 * sweeping lock the usage rows first and then check the ledger, so a reservation is closed exactly once.
 *
 * <p>A budget is for one {@link Purpose} (S14). The methods without one are {@link Purpose#EXTRACT}'s and see EXTRACT budgets only, as
 * before S14; the Librarian reserves on ANSWER budgets (one row at the root for the installation). Settling, releasing and sweeping go by
 * reservation and are the same for both.
 */
public final class LlmBudgets {

    /** A budget as set. {@code maxTokens} or {@code maxCost} (with its currency), or both. */
    public record Budget(UUID budgetId, String node, String period, Long maxTokens, BigDecimal maxCost, String currency) {
    }

    /**
     * The outcome of a reservation.
     *
     * @param reservationId empty when refused
     * @param retryAt       when refused: when the budgets that had no room have all reset
     * @param currencyMismatch refused because a cost budget is in another currency than the provider's prices
     */
    public record Reservation(Optional<UUID> reservationId, Optional<Instant> retryAt, boolean currencyMismatch) {
        public boolean granted() {
            return reservationId.isPresent();
        }
    }

    private static final String PERIOD_START = "(CASE b.period WHEN 'DAY' THEN date_trunc('day', now(), 'UTC') ELSE date_trunc('month', now(), 'UTC') END)";
    private static final String PERIOD_END = "(" + PERIOD_START + " + CASE b.period WHEN 'DAY' THEN interval '1 day' ELSE interval '1 month' END)";

    private final DataSource ds;

    public LlmBudgets(DataSource ds) {
        this.ds = ds;
    }

    /** The EXTRACT budgets in force covering a node, in {@code budget_id} order. */
    public static List<Budget> covering(Connection c, CallNumber at) throws SQLException {
        return covering(c, at, Purpose.EXTRACT);
    }

    /**
     * The budgets of {@code purpose} in force covering a node, in {@code budget_id} order. {@code at} null (S14: a Study Table has no home)
     * reads the installation's row at the root ({@code scope_path ''}) only.
     */
    public static List<Budget> covering(Connection c, CallNumber at, Purpose purpose) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT budget_id, COALESCE((SELECT n.call_number FROM library_nodes n WHERE n.ltree_path = b.scope_path), b.scope_path::text), period, max_tokens, max_cost, currency FROM llm_budgets b "
                + "WHERE tx_to IS NULL AND purpose = ? AND scope_path @> ?::ltree AND (? OR scope_path = ''::ltree) ORDER BY budget_id")) {
            ps.setString(1, purpose.name());
            ps.setString(2, path(at));
            ps.setBoolean(3, at != null);
            return budgets(ps);
        }
    }

    /**
     * Whether the installation has a budget of {@code purpose} in force at the root (S14, Fable's ruling 2): the Librarian refuses with POLICY
     * without one, so it never runs unbounded.
     */
    public static boolean installation(Connection c, Purpose purpose) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM llm_budgets WHERE tx_to IS NULL AND purpose = ? AND scope_path = ''::ltree LIMIT 1")) {
            ps.setString(1, purpose.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** A node's path; the root ({@code ''}, the whole installation) for null. */
    static String path(CallNumber node) {
        return node == null ? "" : node.ltree();
    }

    /** The EXTRACT budgets in force set at exactly this node. */
    public static List<Budget> at(Connection c, CallNumber node) throws SQLException {
        return at(c, node, Purpose.EXTRACT);
    }

    /** The budgets of {@code purpose} in force set at exactly this node; null: the installation's, at the root. */
    public static List<Budget> at(Connection c, CallNumber node, Purpose purpose) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT budget_id, COALESCE((SELECT n.call_number FROM library_nodes n WHERE n.ltree_path = b.scope_path), b.scope_path::text), period, max_tokens, max_cost, currency FROM llm_budgets b "
                + "WHERE tx_to IS NULL AND purpose = ? AND scope_path = ?::ltree ORDER BY period")) {
            ps.setString(1, purpose.name());
            ps.setString(2, path(node));
            return budgets(ps);
        }
    }

    private static List<Budget> budgets(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.executeQuery()) {
            List<Budget> out = new ArrayList<>();
            while (rs.next()) {
                long t = rs.getLong(4);
                out.add(new Budget(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.wasNull() ? null : t, rs.getBigDecimal(5),
                        rs.getString(6)));
            }
            return out;
        }
    }

    /**
     * Reserves {@code tokens} and {@code cost} (in {@code currency}; null when the provider is free) on every budget covering {@code at}.
     * A cost budget in another currency than {@code currency} is refused (no conversion is made), as is any budget without room.
     */
    public Reservation reserve(CallNumber at, long tokens, BigDecimal cost, String currency, Duration ttl) {
        return reserve(at, tokens, cost, currency, ttl, Purpose.EXTRACT);
    }

    /** {@link #reserve(CallNumber, long, BigDecimal, String, Duration)} on the budgets of {@code purpose}. */
    public Reservation reserve(CallNumber at, long tokens, BigDecimal cost, String currency, Duration ttl, Purpose purpose) {
        BigDecimal c0 = cost == null ? BigDecimal.ZERO : cost;
        UUID id = UUID.randomUUID();
        Optional<Reservation> refused = Jdbc.tx(ds, c -> {
            List<Budget> budgets = covering(c, at, purpose);
            for (Budget b : budgets) {
                if (b.maxCost() != null && c0.signum() > 0 && !b.currency().equals(currency)) {
                    c.rollback();
                    return Optional.of(new Reservation(Optional.empty(), Optional.empty(), true));
                }
            }
            for (Budget b : budgets) {
                Jdbc.exec(c, "INSERT INTO llm_budget_usage (budget_id, period_start) SELECT b.budget_id, " + PERIOD_START + " FROM llm_budgets b "
                        + "WHERE b.budget_id = ? ON CONFLICT DO NOTHING", b.budgetId());
                int n = Jdbc.exec(c, "UPDATE llm_budget_usage u SET reserved_tokens = u.reserved_tokens + ?, reserved_cost = u.reserved_cost + ? "
                        + "FROM llm_budgets b WHERE b.budget_id = ? AND u.budget_id = b.budget_id AND u.period_start = " + PERIOD_START + " "
                        + "AND (b.max_tokens IS NULL OR u.used_tokens + u.reserved_tokens + ? <= b.max_tokens) "
                        + "AND (b.max_cost IS NULL OR u.used_cost + u.reserved_cost + ? <= b.max_cost)", tokens, c0, b.budgetId(), tokens, c0);
                if (n != 1) {
                    c.rollback();
                    return Optional.of(new Reservation(Optional.empty(), Optional.of(retryAt(c, budgets, tokens, c0)), false));
                }
                Jdbc.exec(c, "INSERT INTO llm_ledger (reservation_id, budget_id, period_start, kind, tokens, cost, expires_at) SELECT ?, b.budget_id, "
                        + PERIOD_START + ", 'RESERVE', ?, ?, now() + ? * interval '1 millisecond' FROM llm_budgets b WHERE b.budget_id = ?", id, tokens, c0,
                        ttl.toMillis(), b.budgetId());
            }
            return Optional.empty();
        });
        return refused.orElseGet(() -> new Reservation(Optional.of(id), Optional.empty(), false));
    }

    /** When every budget that has no room for the request now resets: the latest of their period ends. */
    private static Instant retryAt(Connection c, List<Budget> budgets, long tokens, BigDecimal cost) throws SQLException {
        Instant latest = null;
        for (Budget b : budgets) {
            try (PreparedStatement ps = c.prepareStatement("SELECT " + PERIOD_END + ", COALESCE((SELECT (b.max_tokens IS NULL OR u.used_tokens + "
                    + "u.reserved_tokens + ? <= b.max_tokens) AND (b.max_cost IS NULL OR u.used_cost + u.reserved_cost + ? <= b.max_cost) "
                    + "FROM llm_budget_usage u WHERE u.budget_id = b.budget_id AND u.period_start = " + PERIOD_START + "), "
                    + "(b.max_tokens IS NULL OR ? <= b.max_tokens) AND (b.max_cost IS NULL OR ? <= b.max_cost)) FROM llm_budgets b WHERE b.budget_id = ?")) {
                Jdbc.bind(ps, tokens, cost, tokens, cost, b.budgetId());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    Instant end = rs.getTimestamp(1).toInstant();
                    if (!rs.getBoolean(2) && (latest == null || end.isAfter(latest))) {
                        latest = end;
                    }
                }
            }
        }
        return latest != null ? latest : Instant.now().plusSeconds(1);
    }

    /** Replaces the reservation by what the call used. Does nothing if it was already closed (the sweeper was first). */
    public boolean settle(UUID reservation, long tokens, BigDecimal cost, UUID callId) {
        return Jdbc.tx(ds, c -> settle(c, reservation, tokens, cost, callId));
    }

    /** {@link #settle} in the caller's transaction (the call's evidence is written in the same one). */
    public static boolean settle(Connection c, UUID reservation, long tokens, BigDecimal cost, UUID callId) throws SQLException {
        return close(c, reservation, "SETTLE", tokens, cost == null ? BigDecimal.ZERO : cost, callId);
    }

    /** Gives the reservation back (the call failed or was refused). */
    public boolean release(UUID reservation, UUID callId) {
        return Jdbc.tx(ds, c -> close(c, reservation, "RELEASE", 0, BigDecimal.ZERO, callId));
    }

    private static boolean close(Connection c, UUID reservation, String kind, long tokens, BigDecimal cost, UUID callId) throws SQLException {
        List<Object[]> held = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT l.budget_id, l.period_start, l.tokens, l.cost FROM llm_ledger l "
                + "WHERE l.reservation_id = ? AND l.kind = 'RESERVE' ORDER BY l.budget_id")) {
            Jdbc.bind(ps, reservation);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    held.add(new Object[] {rs.getObject(1, UUID.class), rs.getObject(2, java.time.OffsetDateTime.class), rs.getLong(3), rs.getBigDecimal(4)});
                }
            }
        }
        for (Object[] h : held) {
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM llm_budget_usage WHERE budget_id = ? AND period_start = ? FOR UPDATE")) {
                Jdbc.bind(ps, h[0], h[1]);
                ps.executeQuery().close();
            }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM llm_ledger WHERE reservation_id = ? AND kind <> 'RESERVE' LIMIT 1")) {
            Jdbc.bind(ps, reservation);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return false;
                }
            }
        }
        for (Object[] h : held) {
            long t = "SETTLE".equals(kind) ? tokens : 0;
            BigDecimal m = "SETTLE".equals(kind) ? cost : BigDecimal.ZERO;
            Jdbc.exec(c, "UPDATE llm_budget_usage SET reserved_tokens = GREATEST(0, reserved_tokens - ?), reserved_cost = GREATEST(0, reserved_cost - ?), "
                    + "used_tokens = used_tokens + ?, used_cost = used_cost + ? WHERE budget_id = ? AND period_start = ?", h[2], h[3], t, m, h[0], h[1]);
            Jdbc.exec(c, "INSERT INTO llm_ledger (reservation_id, budget_id, period_start, kind, tokens, cost, call_id) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    reservation, h[0], h[1], kind, t, m, callId);
        }
        return true;
    }

    /** Gives back every reservation past its expiry that was never closed; returns how many. */
    public int sweep() {
        List<UUID> open = Jdbc.tx(ds, c -> {
            List<UUID> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT r.reservation_id FROM llm_ledger r WHERE r.kind = 'RESERVE' "
                    + "AND r.expires_at < now() AND NOT EXISTS (SELECT 1 FROM llm_ledger x WHERE x.reservation_id = r.reservation_id AND x.kind <> 'RESERVE') "
                    + "LIMIT 1000"); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getObject(1, UUID.class));
                }
            }
            return out;
        });
        int n = 0;
        for (UUID r : open) {
            if (release(r, null)) {
                n++;
            }
        }
        return n;
    }

    /**
     * Sets (or with {@code remove}, ends) the budget of one period at a node, in the caller's transaction. What the budget it replaces has
     * used in the current period is carried over, so setting a budget again never gives back what was spent.
     */
    public static void set(Connection c, CallNumber node, String period, Long maxTokens, BigDecimal maxCost, String currency, boolean remove, String by,
            UUID changeId) throws SQLException {
        set(c, node, period, maxTokens, maxCost, currency, remove, by, changeId, Purpose.EXTRACT);
    }

    /**
     * {@link #set(Connection, CallNumber, String, Long, BigDecimal, String, boolean, String, UUID)} for a budget of {@code purpose}; {@code node}
     * null is the installation's ANSWER budget at the root ({@code scope_path ''}; S14, Fable's ruling 2), which only ANSWER has.
     */
    public static void set(Connection c, CallNumber node, String period, Long maxTokens, BigDecimal maxCost, String currency, boolean remove, String by,
            UUID changeId, Purpose purpose) throws SQLException {
        if (node == null && purpose != Purpose.ANSWER) {
            throw new IllegalArgumentException("Only the Librarian has a budget for the whole installation.");
        }
        UUID old = null;
        try (PreparedStatement ps = c.prepareStatement("SELECT budget_id FROM llm_budgets WHERE scope_path = ?::ltree AND purpose = ? AND period = ? "
                + "AND tx_to IS NULL FOR UPDATE")) {
            Jdbc.bind(ps, path(node), purpose.name(), period);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    old = rs.getObject(1, UUID.class);
                }
            }
        }
        if (old != null) {
            Jdbc.exec(c, "UPDATE llm_budgets SET tx_to = clock_timestamp() WHERE budget_id = ?", old);
        }
        if (remove) {
            return;
        }
        UUID id = UUID.randomUUID();
        Jdbc.exec(c, "INSERT INTO llm_budgets (budget_id, scope_path, purpose, period, max_tokens, max_cost, currency, set_by, change_id, tx_from) "
                + "VALUES (?, ?::ltree, ?, ?, ?, ?, ?, ?, ?, clock_timestamp())", id, path(node), purpose.name(), period, maxTokens, maxCost, currency, by,
                changeId);
        if (old != null) {
            Jdbc.exec(c, "INSERT INTO llm_budget_usage (budget_id, period_start, used_tokens, used_cost) SELECT ?, u.period_start, "
                    + "u.used_tokens + u.reserved_tokens, u.used_cost + u.reserved_cost FROM llm_budget_usage u JOIN llm_budgets b ON b.budget_id = u.budget_id "
                    + "WHERE u.budget_id = ? AND u.period_start = " + PERIOD_START, id, old);
        }
    }

    /** What a budget has used and holds reserved in its current period: {tokens used, tokens reserved, cost used, cost reserved}. */
    public static Optional<Object[]> usage(Connection c, UUID budgetId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT u.used_tokens, u.reserved_tokens, u.used_cost, u.reserved_cost, " + PERIOD_END
                + " FROM llm_budgets b JOIN llm_budget_usage u ON u.budget_id = b.budget_id AND u.period_start = " + PERIOD_START + " WHERE b.budget_id = ?")) {
            Jdbc.bind(ps, budgetId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new Object[] {rs.getLong(1), rs.getLong(2), rs.getBigDecimal(3), rs.getBigDecimal(4), rs.getTimestamp(5).toInstant()})
                        : Optional.empty();
            }
        }
    }
}
