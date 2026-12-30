// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.core.CallNumber;
import com.ash.suci.hosted.Residencies;
import com.ash.suci.persistence.PgEmbedPolicies;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code embed_policies} (S15 §2): per subtree, how far its passages may travel to be embedded; bitemporal, the shape of {@code llm_policies}.
 * The nearest policy in force above a node decides, except that a {@code locked} policy caps every policy below it at its own residency; no
 * policy on the path means {@code local}. Sealed content is not this class's business: {@link EmbedPolicy#allows} refuses it first.
 *
 * <p>One SQL expression ({@link #FURTHEST}) says what a node's policy allows, and every reader uses it: a single Edition
 * ({@link EmbedPolicy}), the policy screen, and the counts a model proposal and a switch are judged by. Static and stateless.
 */
public final class EmbedPolicies {

    /** A policy as set at one node. */
    public record Policy(String maxResidency, boolean locked) {
        public Policy {
            maxResidency = Residencies.of(maxResidency);
        }

        public static final Policy LOCAL = new Policy(Residencies.LOCAL, false);
    }

    /**
     * The policy in force at a node.
     *
     * @param furthest how far its passages may travel ({@code local} when no policy is on the path)
     * @param from     the Call Number (or the path, for a node since removed) whose policy decided it; empty with no policy
     * @param lockedAt the highest locked node on the path, if any
     */
    public record Effective(String furthest, Optional<String> from, Optional<String> lockedAt) {
    }

    /** A policy row is in force now. */
    static final String CURRENT = PgEmbedPolicies.CURRENT;

    /** See {@link PgEmbedPolicies#furthest}: {@code %s} is a column or {@code ?::ltree}. */
    static final String FURTHEST = PgEmbedPolicies.furthest("%s");

    private EmbedPolicies() {
    }

    /** The policy in force at {@code at}. */
    public static Effective effective(Connection c, CallNumber at) throws SQLException {
        String furthest = furthest(c, at);
        String from = null, lockedAt = null;
        try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE((SELECT n.call_number FROM library_nodes n WHERE n.ltree_path = p.scope_path), "
                + "p.scope_path::text), p.locked FROM embed_policies p WHERE p.scope_path @> ?::ltree AND " + CURRENT + " ORDER BY nlevel(p.scope_path)")) {
            ps.setString(1, at.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    from = rs.getString(1);                              // the last one read is the nearest
                    if (rs.getBoolean(2) && lockedAt == null) {
                        lockedAt = from;                                 // the first locked one read is the highest
                    }
                }
            }
        }
        return new Effective(furthest, Optional.ofNullable(from), Optional.ofNullable(lockedAt));
    }

    /** How far the passages at {@code at} may travel: {@link Effective#furthest()} alone, in one query. */
    public static String furthest(Connection c, CallNumber at) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + FURTHEST.formatted("?::ltree"))) {
            ps.setString(1, at.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return Residencies.ALL.get(rs.getInt(1));
            }
        }
    }

    /** The policies in force strictly below a node: how many, and the furthest residency among them ({@code local} with none). */
    public record Below(int count, String furthest) {
    }

    public static Below below(Connection c, CallNumber node) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*), COALESCE(max(CASE p.max_residency WHEN 'local' THEN 0 WHEN 'bank-cloud' THEN 1 ELSE 2 END), 0) "
                + "FROM embed_policies p WHERE p.scope_path <@ ?::ltree AND p.scope_path <> ?::ltree AND " + CURRENT)) {
            ps.setString(1, node.ltree());
            ps.setString(2, node.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new Below(rs.getInt(1), Residencies.ALL.get(rs.getInt(2)));
            }
        }
    }

    /** The policy set at exactly this node, if any. */
    public static Optional<Policy> own(Connection c, CallNumber node, boolean lock) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT max_residency, locked FROM embed_policies p WHERE scope_path = ?::ltree AND p.tx_to IS NULL "
                + "AND p.valid_to IS NULL" + (lock ? " FOR UPDATE" : ""))) {
            ps.setString(1, node.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new Policy(rs.getString(1), rs.getBoolean(2))) : Optional.empty();
            }
        }
    }

    /**
     * What setting {@code next} at {@code node} would let its passages do: whether it lets any passage travel further than now. A further
     * residency than the one in force, or a lock lifted, widens and waits for a second person (embed.policy.set); anything else narrows and
     * applies at once.
     */
    public static boolean widens(Effective now, Optional<Policy> own, Policy next) {
        if (own.isPresent() && own.get().locked() && !next.locked()) {
            return true;
        }
        return Residencies.rank(next.maxResidency()) > Residencies.rank(now.furthest());
    }

    /**
     * Sets the policy at {@code node} in the caller's transaction: the row in force there is closed (transaction time) and the new one written.
     * Narrowing stops new sends at once and deletes no vector already made. A policy below a locked one may be set, and is capped by it.
     */
    public static void set(Connection c, CallNumber node, Policy p, String by, UUID changeId) throws SQLException {
        own(c, node, true);
        exec(c, "UPDATE embed_policies SET tx_to = clock_timestamp() WHERE scope_path = ?::ltree AND tx_to IS NULL AND valid_to IS NULL", node.ltree());
        exec(c, "INSERT INTO embed_policies (scope_path, max_residency, locked, set_by, change_id, tx_from, valid_from) "
                + "VALUES (?::ltree, ?, ?, ?, ?, clock_timestamp(), clock_timestamp())", node.ltree(), p.maxResidency(), p.locked(), by, changeId);
    }

    private static void exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            ps.executeUpdate();
        }
    }

    /**
     * The passages an embedder of {@code residency} may be sent, installation-wide, and how many of them already have a vector of
     * {@code model} (null: not counted). Rule 1 first: a passage of an Edition whose protection is not {@code NONE} counts only for a
     * {@code local} embedder; then each Edition's node policy. The counts are of passages, never per node, so they say nothing about a node.
     */
    public static Counts allowed(Connection c, String residency, String model) throws SQLException {
        int rank = Residencies.rank(residency);
        String sql = "SELECT count(*), COALESCE(sum(length(COALESCE(k.content, ''))), 0), "
                + (model == null ? "0" : "count(*) FILTER (WHERE EXISTS (SELECT 1 FROM chunk_vectors v WHERE v.chunk_id = k.chunk_id AND v.model_id = ?))")
                + " FROM catalog_chunks k JOIN catalog_cards cc ON cc.card_id = k.card_id"
                + (rank == 0 ? "" : " JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE TRUE" + PgEmbedPolicies.allowed(rank));
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            if (model != null) {
                ps.setString(1, model);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new Counts(rs.getLong(1), rs.getLong(2), rs.getLong(3));
            }
        }
    }

    /**
     * @param passages   passages that may be sent
     * @param characters their characters in the clear (a sealed passage counts 0: only a local embedder gets it, and costs no tokens)
     * @param covered    of them, those with a vector of the model asked about
     */
    public record Counts(long passages, long characters, long covered) {
        /** What a provider would charge, roughly: four characters a token. */
        public long tokens() {
            return (characters + 3) / 4;
        }

        /** Whether at least 99% of the passages have a vector (all of none do). */
        public boolean enough() {
            return covered * 100 >= passages * 99;
        }

        /** Coverage in percent, one decimal, for people. */
        public double percent() {
            return passages == 0 ? 100.0 : Math.floor(covered * 1000.0 / passages) / 10.0;
        }
    }
}
