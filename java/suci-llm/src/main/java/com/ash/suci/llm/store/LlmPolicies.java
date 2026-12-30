// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.store;

import com.ash.suci.core.CallNumber;
import com.ash.suci.llm.LlmGateway.Purpose;
import com.ash.suci.llm.LlmGateway.Residency;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * {@code llm_policies}: bitemporal per subtree; the nearest policy in force wins, except that a policy {@code locked} off (an MNPI Wing)
 * turns Tier 3 off for its whole subtree, whatever lies below it. With no policy on the path Tier 3 is off, and the furthest a passage
 * may go is {@code local}. A change bumps the {@code llm-policy} epoch (a trigger on the table).
 *
 * <p>Each {@link Purpose} has its own policies (S14). The methods without one are {@link Purpose#EXTRACT}'s and read EXTRACT rows only, as
 * before S14. {@link Purpose#ANSWER} (the Librarian) is off wherever no ANSWER policy turns it on, whatever the EXTRACT policies say, and a
 * lock of either purpose turns it off below the lock.
 */
public final class LlmPolicies {

    /** A policy as set at one node. */
    public record Policy(boolean enabled, Residency maxResidency, boolean locked, boolean queueAfterPublish) {
        public Policy {
            if (locked && enabled) {
                throw new IllegalArgumentException("A locked policy keeps Tier 3 off.");
            }
        }

        public static final Policy OFF = new Policy(false, Residency.LOCAL, false, false);
    }

    /**
     * The policy in force at a node.
     *
     * @param from     the node (its Call Number) whose policy decided it (empty: no policy on the path, so the default: off)
     * @param lockedAt the highest node on the path locked off, if any (then the policy is off below it)
     */
    public record Effective(Policy policy, Optional<String> from, Optional<String> lockedAt) {
        public boolean enabled() {
            return policy.enabled();
        }
    }

    private final DataSource ds;

    public LlmPolicies(DataSource ds) {
        this.ds = ds;
    }

    public Effective effective(CallNumber at) {
        return effective(at, Purpose.EXTRACT);
    }

    public Effective effective(CallNumber at, Purpose purpose) {
        return Jdbc.tx(ds, c -> effective(c, at, purpose));
    }

    public static Effective effective(Connection c, CallNumber at) throws SQLException {
        return effective(c, at, Purpose.EXTRACT);
    }

    /** The policy of {@code purpose} in force at a node; for ANSWER, a lock of either purpose on the path counts. */
    public static Effective effective(Connection c, CallNumber at, Purpose purpose) throws SQLException {
        String which = purpose == Purpose.EXTRACT ? "purpose = 'EXTRACT'" : "(purpose = 'ANSWER' OR locked)";
        try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE((SELECT n.call_number FROM library_nodes n WHERE n.ltree_path = p.scope_path), p.scope_path::text), "
                + "enabled, max_residency, locked, queue_after_publish FROM llm_policies p WHERE scope_path @> ?::ltree AND " + which + " AND tx_to IS NULL AND valid_from <= now() AND (valid_to IS NULL OR valid_to > now()) "
                + "ORDER BY nlevel(scope_path) DESC")) {
            ps.setString(1, at.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                List<Object[]> rows = new ArrayList<>();
                while (rs.next()) {
                    rows.add(new Object[] {rs.getString(1), new Policy(rs.getBoolean(2), Residency.of(rs.getString(3)), rs.getBoolean(4), rs.getBoolean(5))});
                }
                String lockedAt = null;
                for (Object[] r : rows) {
                    if (((Policy) r[1]).locked()) {
                        lockedAt = (String) r[0];                       // keep going: the highest lock names the Wing
                    }
                }
                if (lockedAt != null) {
                    return new Effective(Policy.OFF, Optional.of(lockedAt), Optional.of(lockedAt));
                }
                if (rows.isEmpty()) {
                    return new Effective(Policy.OFF, Optional.empty(), Optional.empty());
                }
                return new Effective((Policy) rows.getFirst()[1], Optional.of((String) rows.getFirst()[0]), Optional.empty());
            }
        }
    }

    /** The EXTRACT policy set at exactly this node, if any. */
    public static Optional<Policy> own(Connection c, CallNumber node, boolean lock) throws SQLException {
        return own(c, node, lock, Purpose.EXTRACT);
    }

    /** The policy of {@code purpose} set at exactly this node, if any. */
    public static Optional<Policy> own(Connection c, CallNumber node, boolean lock, Purpose purpose) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT enabled, max_residency, locked, queue_after_publish FROM llm_policies "
                + "WHERE scope_path = ?::ltree AND purpose = ? AND tx_to IS NULL AND valid_to IS NULL" + (lock ? " FOR UPDATE" : ""))) {
            ps.setString(1, node.ltree());
            ps.setString(2, purpose.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new Policy(rs.getBoolean(1), Residency.of(rs.getString(2)), rs.getBoolean(3), rs.getBoolean(4)))
                        : Optional.empty();
            }
        }
    }

    /**
     * Whether setting {@code next} at {@code node} lets more through than now: Tier 3 turned on, a further residency, the after-publish
     * queue turned on, or a lock lifted. Such a change waits for a second person; anything else narrows and applies at once.
     */
    public static boolean widens(Effective now, Optional<Policy> own, Policy next) {
        Policy cur = now.policy();
        if (own.isPresent() && own.get().locked() && !next.locked()) {
            return true;
        }
        if (!next.enabled()) {
            return false;
        }
        return !cur.enabled() || next.maxResidency().ordinal() > cur.maxResidency().ordinal() || next.queueAfterPublish() && !cur.queueAfterPublish();
    }

    /**
     * Sets the policy at {@code node} in the caller's transaction: the row in force there is closed (transaction time) and the new one
     * written. Refused (IllegalStateException) when turning Tier 3 on below a node locked off.
     */
    public static void set(Connection c, CallNumber node, Policy p, String by, UUID changeId) throws SQLException {
        set(c, node, p, by, changeId, Purpose.EXTRACT);
    }

    /**
     * {@link #set(Connection, CallNumber, Policy, String, UUID)} for {@code purpose}. An ANSWER policy goes to a local model only and has no
     * after-publish queue (IllegalArgumentException otherwise; the schema refuses it too).
     */
    public static void set(Connection c, CallNumber node, Policy p, String by, UUID changeId, Purpose purpose) throws SQLException {
        if (purpose == Purpose.ANSWER && (p.maxResidency() != Residency.LOCAL || p.queueAfterPublish())) {
            throw new IllegalArgumentException("The Librarian uses only a local model and has no after-publish queue.");
        }
        if (p.enabled()) {
            Effective above = node.depth() <= 1 ? new Effective(Policy.OFF, Optional.empty(), Optional.empty()) : effective(c, node.parent(), purpose);
            if (above.lockedAt().isPresent()) {
                throw new IllegalStateException((purpose == Purpose.ANSWER ? "The Librarian" : "Tier 3") + " is locked off above " + node
                        + ", so it cannot be turned on there.");
            }
        }
        own(c, node, true, purpose);
        Jdbc.exec(c, "UPDATE llm_policies SET tx_to = clock_timestamp() WHERE scope_path = ?::ltree AND purpose = ? AND tx_to IS NULL AND valid_to IS NULL",
                node.ltree(), purpose.name());
        Jdbc.exec(c, "INSERT INTO llm_policies (scope_path, purpose, enabled, max_residency, locked, queue_after_publish, set_by, change_id, tx_from, valid_from) "
                + "VALUES (?::ltree, ?, ?, ?, ?, ?, ?, ?, clock_timestamp(), clock_timestamp())", node.ltree(), purpose.name(), p.enabled(),
                p.maxResidency().wire(), p.locked(), p.queueAfterPublish(), by, changeId);
    }
}
