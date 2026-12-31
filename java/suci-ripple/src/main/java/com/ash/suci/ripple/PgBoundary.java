// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.core.access.Permission;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The boundary rule (S16 §3, owner decision 3, ruling 2) on the Library Cards: an edge counts only when the new Edition of the source may be
 * read now ({@link RippleSql#openNow}) and
 * <ul>
 * <li>for a quote or a citation, the dependent's owner (a person or a group) holds content.read over the source Volume now, or, with no owner,
 * at least one person or group holding content.curate at the dependent does;</li>
 * <li>for a pin (no owner: {@code owner} is null), at least one of the Shelf's editors does: a holder of content.curate at a homed Shelf's
 * home, a Study Table's owner when a person, or anyone with a current EDIT share.</li>
 * </ul>
 * A holder of {@code system-admin} (directly or through a group) never counts as such a curator, for the no-owner rule or a homed Shelf's
 * home: its reach is privileged, not a duty to curate (ruling, S16 review). A named owner, a Study Table's owner and an EDIT share still count,
 * administrator or not. An agent or a service never makes an edge count, nor does a principal no longer active. The rule reads Library Cards only, never what the
 * dependent says, so how many dependents there are changes what it reads, not what it answers.
 *
 * <p>{@link #forRun()} gives the {@link Boundary} of one run, which remembers the cards it has read for the run's length: one thread, one run.
 * This class itself keeps no state.
 */
public final class PgBoundary {

    /** Candidates for content.curate looked at a node, at most, before the edge is held not to count. */
    static final int MOST_CANDIDATES = 2_000;
    private static final int PAGE = 200;

    private final AccessControl access;

    public PgBoundary(AccessControl access) {
        this.access = Objects.requireNonNull(access, "access");
    }

    /** A boundary for one run, used by one thread. */
    public Boundary forRun() {
        return new RunBoundary(access);
    }

    /** One run's boundary: its caches live as long as the run. Not thread-safe; never shared. */
    private static final class RunBoundary implements Boundary {

        private record Source(CallNumber volume, boolean open) {
        }

        private final AccessControl access;
        private final AsOf asOf = AsOf.now();
        private final Map<UUID, Source> sources = new HashMap<>();
        private final Map<UUID, CallNumber> nodes = new HashMap<>();
        private final Map<String, Boolean> eligible = new HashMap<>();
        private final Map<String, CardScope> reads = new HashMap<>(), curates = new HashMap<>();
        private final Map<String, Boolean> curatorReads = new HashMap<>();
        /** Who holds system-admin now, directly or through a group (its members, to any depth): read once per run. */
        private Set<String> admins;

        RunBoundary(AccessControl access) {
            this.access = access;
        }

        @Override
        public boolean counts(Connection c, Edge edge, Owner owner, UUID newCard) throws SQLException {
            Source s = source(c, newCard);
            if (s == null || !s.open()) {
                return false;
            }
            if (edge.kind() == TaskKind.PIN) {
                return editorReads(c, edge.shelf(), s.volume());
            }
            Objects.requireNonNull(owner, "owner");
            return switch (owner) {
                case Owner.Person p -> reads(c, p.principal(), s.volume());
                case Owner.Group g -> reads(c, g.group(), s.volume());
                case Owner.Curators k -> {
                    CallNumber dep = node(c, edge.node());
                    yield dep != null && anyCuratorReads(c, dep, s.volume());
                }
            };
        }

        private Source source(Connection c, UUID card) throws SQLException {
            if (sources.containsKey(card)) {
                return sources.get(card);
            }
            Source s = null;
            try (PreparedStatement ps = c.prepareStatement("SELECT n.call_number, " + RippleSql.openNow("cc.card_id") + " FROM catalog_cards cc "
                    + "JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE cc.card_id = ?")) {
                ps.setObject(1, card);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        s = new Source(CallNumber.parse(rs.getString(1)), rs.getBoolean(2));
                    }
                }
            }
            sources.put(card, s);
            return s;
        }

        private CallNumber node(Connection c, UUID id) throws SQLException {
            if (nodes.containsKey(id)) {
                return nodes.get(id);
            }
            CallNumber cn = null;
            try (PreparedStatement ps = c.prepareStatement("SELECT call_number FROM library_nodes WHERE node_id = ?")) {
                ps.setObject(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        cn = CallNumber.parse(rs.getString(1));
                    }
                }
            }
            nodes.put(id, cn);
            return cn;
        }

        /** A person or a group, active: only they may make an edge count. */
        private boolean eligible(Connection c, String principal) throws SQLException {
            Boolean known = eligible.get(principal);
            if (known != null) {
                return known;
            }
            boolean ok;
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM principals WHERE principal_id = ? AND kind IN ('USER', 'GROUP') AND active")) {
                ps.setString(1, principal);
                try (ResultSet rs = ps.executeQuery()) {
                    ok = rs.next();
                }
            }
            eligible.put(principal, ok);
            return ok;
        }

        private boolean reads(Connection c, String principal, CallNumber source) throws SQLException {
            return eligible(c, principal) && reads.computeIfAbsent(principal, p -> access.scope(p, Permission.READ, asOf)).covers(source);
        }

        private boolean curates(String principal, CallNumber node) {
            return curates.computeIfAbsent(principal, p -> access.scope(p, Permission.CURATE, asOf)).covers(node);
        }

        /** At least one person or group holding content.curate at {@code node} reads the source now. */
        private boolean anyCuratorReads(Connection c, CallNumber node, CallNumber source) throws SQLException {
            String key = node.ltree();
            Boolean known = curatorReads.get(key);
            if (known != null) {
                return known;
            }
            boolean found = false;
            String after = null;
            int seen = 0;
            while (!found && seen < MOST_CANDIDATES) {
                List<String> page = access.candidates(node, Permission.CURATE, asOf, null, after, PAGE);
                for (String p : page) {
                    seen++;                                       // an administrator still counts toward the candidates looked at
                    if (admins(c).contains(p)) {
                        continue;
                    }
                    if (eligible(c, p) && curates(p, node) && reads(c, p, source)) {
                        found = true;
                        break;
                    }
                }
                if (page.size() < PAGE) {
                    break;
                }
                after = page.getLast();
            }
            curatorReads.put(key, found);
            return found;
        }

        private Set<String> admins(Connection c) throws SQLException {
            if (admins != null) {
                return admins;
            }
            Set<String> direct = access.holders("system-admin", asOf);
            Set<String> out = new HashSet<>(direct);
            if (!direct.isEmpty()) {
                try (PreparedStatement ps = c.prepareStatement("WITH RECURSIVE m(id, depth) AS (SELECT unnest(?::text[]), 0 UNION "
                        + "SELECT gm.member_id, m.depth + 1 FROM group_members gm JOIN m ON gm.group_id = m.id WHERE m.depth < 16 AND gm.tx_to IS NULL "
                        + "AND gm.valid_from <= now() AND (gm.valid_to IS NULL OR gm.valid_to > now())) SELECT DISTINCT id FROM m")) {
                    ps.setArray(1, c.createArrayOf("text", direct.toArray()));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(rs.getString(1));
                        }
                    }
                }
            }
            admins = out;
            return out;
        }

        /** At least one of the Shelf's editors reads the source now. */
        private boolean editorReads(Connection c, UUID shelf, CallNumber source) throws SQLException {
            String kind = null, owner = null, home = null;
            try (PreparedStatement ps = c.prepareStatement("SELECT s.kind, s.owner, h.call_number FROM shelves s LEFT JOIN library_nodes h ON h.node_id = s.home_node_id "
                    + "WHERE s.shelf_id = ?")) {
                ps.setObject(1, shelf);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return false;
                    }
                    kind = rs.getString(1);
                    owner = rs.getString(2);
                    home = rs.getString(3);
                }
            }
            if ("SHELF".equals(kind) && home != null && anyCuratorReads(c, CallNumber.parse(home), source)) {
                return true;
            }
            if ("STUDY_TABLE".equals(kind) && reads(c, owner, source)) {
                return true;
            }
            List<String> editors = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT principal_id FROM shelf_shares WHERE shelf_id = ? AND role = 'EDIT' AND tx_to IS NULL "
                    + "AND valid_from <= now() AND (valid_to IS NULL OR valid_to > now()) ORDER BY principal_id")) {
                ps.setObject(1, shelf);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        editors.add(rs.getString(1));
                    }
                }
            }
            for (String e : editors) {
                if (reads(c, e, source)) {
                    return true;
                }
            }
            return false;
        }
    }
}
