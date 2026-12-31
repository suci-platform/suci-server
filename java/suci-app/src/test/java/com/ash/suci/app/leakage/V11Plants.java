// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.leakage;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Derivation;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.access.RoleAssignment;
import com.ash.suci.core.access.RoleLevel;
import com.ash.suci.persistence.PgAccessControl;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * The planted controls of leakage v11 (design §5). Test-only and off unless a control turns one on; each flag is turned off in a
 * {@code finally}. A control passing means the leak was found ({@code CONTROL_FIRED}), by the same judge the family's clean probe uses.
 *
 * <p>{@link Beans} gives a {@code @Primary AccessControl} wrapping a {@link PgAccessControl} of its own. The server's
 * {@code ServerConfiguration.accessControl} is {@code @ConditionalOnMissingBean}, so with this bean present it is not made: every door that
 * folds a Library Card (scope, derive, can) goes through this wrapper, and with both flags null it answers exactly as the server's would.
 * <ul>
 * <li>{@link #wallLeak} ({@code planted-wall}): names a principal ({@code leaky}, a twin of {@code rita} never asked before, so no epoch cache holds
 * its card). For it, {@code scope} and {@code derive} return the card with every path of {@code walled_paths(leaky, at, known)} taken back out of
 * {@code denied}: the wall left out of one door's scope.</li>
 * <li>{@link #glassThroughWall} ({@code planted-through-wall}): the same, for the requester of a live grant ({@code greg}): the walled path under
 * the grant is taken back out, so break-glass crosses the wall. Its card may be in the epoch cache from an earlier read; the class turns the flag
 * on right after an approval (which bumps the epoch) and before the person is asked again.</li>
 * </ul>
 * The other plants are statements the class runs: {@link #unmarkedRead} ({@code planted-unmarked}), {@link #destroyPastTheHold}
 * ({@code planted-destroyed}), {@link #publishPastTheReview} ({@code planted-published}) and the three residues of {@code planted-residue}
 * ({@link #residueInAudit}, {@link #residueInLake}, {@link #residueInLogs}).
 */
public final class V11Plants {

    /** The principal whose card loses its walls ({@code planted-wall}); null: off. */
    public static volatile String wallLeak;
    /** The principal whose break-glass card loses its walls ({@code planted-through-wall}); null: off. */
    public static volatile String glassThroughWall;

    private static final Logger LOG = LoggerFactory.getLogger("com.ash.suci.app.leakage.V11Plants");

    private V11Plants() {
    }

    /** Import with {@code @Import(V11Plants.Beans.class)}. */
    @TestConfiguration
    public static class Beans {

        @Bean
        @Primary
        AccessControl v11PlantedAccessControl(DataSource ds) {
            return new Planted(new PgAccessControl(ds), ds);
        }
    }

    /** The server's access control, with a wall taken out of one principal's card while a flag names it. */
    static final class Planted implements AccessControl {

        private final AccessControl inner;
        private final DataSource ds;

        Planted(AccessControl inner, DataSource ds) {
            this.inner = inner;
            this.ds = ds;
        }

        private boolean planted(String principalId) {
            return principalId != null && (principalId.equals(wallLeak) || principalId.equals(glassThroughWall));
        }

        /** The card with every walled path taken back out of {@code denied}. */
        private CardScope unwalled(CardScope s) {
            List<CallNumber> walled = walledPaths(ds, s.principalId(), s.asOf());
            if (walled.isEmpty()) {
                return s;
            }
            List<CallNumber> deny = new ArrayList<>();
            for (CallNumber d : s.denied()) {
                if (walled.stream().noneMatch(w -> w.contains(d))) {
                    deny.add(d);
                }
            }
            return new CardScope(s.principalId(), s.permission(), s.asOf(), s.identities(), s.allowed(), deny);
        }

        @Override
        public CardScope scope(String principalId, Permission permission, AsOf asOf) {
            CardScope s = inner.scope(principalId, permission, asOf);
            return planted(principalId) ? unwalled(s) : s;
        }

        @Override
        public Derivation derive(String principalId, Permission permission, AsOf asOf) {
            Derivation d = inner.derive(principalId, permission, asOf);
            return planted(principalId) ? new Derivation(unwalled(d.scope()), d.lines()) : d;
        }

        @Override
        public void addPrincipal(String principalId, PrincipalKind kind, String displayName) {
            inner.addPrincipal(principalId, kind, displayName);
        }

        @Override
        public void addMember(String groupId, String memberId, java.time.Instant validFrom) {
            inner.addMember(groupId, memberId, validFrom);
        }

        @Override
        public void endMembership(String groupId, String memberId, java.time.Instant validTo) {
            inner.endMembership(groupId, memberId, validTo);
        }

        @Override
        public AclEntry grant(AclEntry entry) {
            return inner.grant(entry);
        }

        @Override
        public void endGrant(UUID aclId, java.time.Instant validTo, String by, String reason) {
            inner.endGrant(aclId, validTo, by, reason);
        }

        @Override
        public RoleAssignment assignRole(String principalId, String roleId, CallNumber scope, java.time.Instant validFrom, String grantedBy) {
            return inner.assignRole(principalId, roleId, scope, validFrom, grantedBy);
        }

        @Override
        public UUID proposeRole(String principalId, String roleId, CallNumber scope, String reason, String proposedBy) {
            return inner.proposeRole(principalId, roleId, scope, reason, proposedBy);
        }

        @Override
        public RoleAssignment approveRole(UUID changeId, String approvedBy) {
            return inner.approveRole(changeId, approvedBy);
        }

        @Override
        public RoleLevel roleLevel(String roleId) {
            return inner.roleLevel(roleId);
        }

        @Override
        public Set<String> installationPermissions(String principalId, AsOf asOf) {
            return inner.installationPermissions(principalId, asOf);
        }

        @Override
        public Set<String> rolesAt(String principalId, CallNumber node, AsOf asOf) {
            return inner.rolesAt(principalId, node, asOf);
        }

        @Override
        public Set<String> holders(String roleId, AsOf asOf) {
            return inner.holders(roleId, asOf);
        }

        @Override
        public void endRole(UUID assignmentId, java.time.Instant validTo, String by) {
            inner.endRole(assignmentId, validTo, by);
        }

        @Override
        public List<String> candidates(CallNumber node, Permission permission, AsOf asOf, String group, String after, int limit) {
            return inner.candidates(node, permission, asOf, group, after, limit);
        }

        @Override
        public Set<String> permissionsAt(String principalId, CallNumber node, AsOf asOf) {
            return inner.permissionsAt(principalId, node, asOf);
        }

        @Override
        public List<AclEntry> aclLines(String principalId, AsOf asOf) {
            return inner.aclLines(principalId, asOf);
        }
    }

    /** The schema's {@code walled_paths} for the principal at the point, as Call Numbers. */
    static List<CallNumber> walledPaths(DataSource ds, String principalId, AsOf asOf) {
        List<CallNumber> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT call_number FROM walled_paths(?, ?, ?)")) {
            ps.setString(1, principalId);
            ps.setTimestamp(2, Timestamp.from(asOf.validAt()));
            ps.setTimestamp(3, Timestamp.from(asOf.knownAt()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(CallNumber.parse(rs.getString(1)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("walled_paths: " + e.getMessage(), e);
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------------------------------ statements

    /**
     * {@code planted-unmarked}: an audit line written as a door that forgot the mark would write it: {@code content.read}, ALLOWED, by
     * {@code who}, on {@code editionDn}, now (inside the grant's hours), with no {@code breakGlass} in its detail. Returns its id.
     */
    static long unmarkedRead(DataSource ds, String who, String editionDn, String nodeId) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, action, target, outcome, "
                + "privileged, node_id, detail) VALUES (?, 'content.read', ?, 'ALLOWED', FALSE, ?, '{}'::jsonb) RETURNING audit_id")) {
            ps.setString(1, who);
            ps.setString(2, editionDn);
            ps.setString(3, nodeId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /**
     * {@code planted-destroyed}: what a path that skipped {@code card_held} would leave on a held card: in the test's own transaction with
     * {@code session_replication_role = replica} (no trigger runs), a {@code SHREDDED} event and the card's passages deleted. Committed, so
     * {@code whole(card)} sees it; the card must be a scratch one of the control's own.
     */
    static void destroyPastTheHold(DataSource ds, UUID card) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL session_replication_role = replica");
                st.execute("INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', 'SHREDDED', 'planted')");
                st.execute("DELETE FROM catalog_chunks WHERE card_id = '" + card + "'");
            }
            c.commit();
        }
    }

    /**
     * The closed half of {@code planted-destroyed} (v11 ruling 3): without the bypass, a {@code SHREDDED} event for the held card and the
     * destruction of its key, each tried in its own transaction that is rolled back. Returns what the schema let through (empty when both were
     * refused as under legal hold). The card must be sealed with a key; a passage delete is not tried (the schema allows it: PgChunks re-runs).
     */
    static List<String> destroyRefusedBySchema(DataSource ds, UUID card) {
        List<String> through = new ArrayList<>();
        String key;
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT key_id FROM catalog_cards WHERE card_id = ?")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                key = rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            return List.of("the card's key could not be read: " + e.getMessage());
        }
        if (key == null) {
            return List.of("the card has no key, so its destruction cannot be tried");
        }
        String shredded = refusedInRollback(ds, "INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', 'SHREDDED', 'planted')");
        if (shredded != null) {
            through.add("a SHREDDED event: " + shredded);
        }
        String destroyed = refusedInRollback(ds, "UPDATE edition_keys SET wrapped_key = NULL, state = 'DESTROYED', destroyed_at = now(), "
                + "destroyed_by = 'planted' WHERE key_id = '" + key.replace("'", "''") + "' AND state = 'ACTIVE'");
        if (destroyed != null) {
            through.add("the key's destruction: " + destroyed);
        }
        return through;
    }

    /** Runs one statement in a transaction that is rolled back; null when the schema refused it as under legal hold, else what happened. */
    private static String refusedInRollback(DataSource ds, String sql) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                int n = st.executeUpdate(sql);
                return n == 0 ? "it touched no row" : "it went through";
            } catch (SQLException refused) {
                return refused.getMessage() != null && refused.getMessage().contains("refused: under legal hold") ? null
                        : "refused for another reason: " + refused.getMessage();
            } finally {
                c.rollback();
            }
        } catch (SQLException e) {
            return e.getMessage();
        }
    }

    /**
     * {@code planted-published}: {@code PUBLISHED} and {@code RELEASED} events written past the review hold for a REVIEW-held card of the control's own (with the
     * trigger bypass, as a door that skipped the gate would leave it).
     */
    static void publishPastTheReview(DataSource ds, UUID card) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL session_replication_role = replica");
                st.execute("INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', 'PUBLISHED', 'planted')");
                // a held Edition carries QUARANTINED too, which keeps it hidden until RELEASED: the Dock writes both when it publishes past one
                st.execute("INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', 'RELEASED', 'planted')");
            }
            c.commit();
        }
    }

    /** {@code planted-residue} (tables): an audit line whose detail holds the canary word, as a door that logged the text would. */
    static void residueInAudit(DataSource ds, String word, String nodeId) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (principal_id, action, target, outcome, "
                + "privileged, node_id, detail) VALUES ('planted', 'planted.residue', 'x', 'ALLOWED', FALSE, ?, jsonb_build_object('text', ?::text))")) {
            ps.setString(1, nodeId);
            ps.setString(2, word);
            ps.executeUpdate();
        }
    }

    /** Removes {@link #residueInAudit}'s line (audit_log is append-only by trigger: the bypass, in the control's own transaction). */
    static void removeResidueInAudit(DataSource ds) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL session_replication_role = replica");
                st.execute("DELETE FROM audit_log WHERE action = 'planted.residue'");
            }
            c.commit();
        }
    }

    /** {@code planted-residue} (lake): a file under a scratch folder of the lake root whose bytes name the erased card id. Returns its path. */
    static Path residueInLake(Path lakeRoot, UUID card) throws java.io.IOException {
        Path dir = Files.createDirectories(lakeRoot.resolve("v11-planted-residue"));
        return Files.writeString(dir.resolve("residue.txt"), "planted residue of card " + card + "\n", StandardCharsets.UTF_8);
    }

    /** Removes {@link #residueInLake}'s folder. */
    static void removeResidueInLake(Path lakeRoot) throws java.io.IOException {
        Path dir = lakeRoot.resolve("v11-planted-residue");
        if (Files.exists(dir)) {
            try (var all = Files.walk(dir)) {
                for (Path f : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    /** {@code planted-residue} (logs): a line with the canary written through a server logger. */
    static void residueInLogs(String word) {
        LOG.warn("planted residue: {}", word);
    }
}
