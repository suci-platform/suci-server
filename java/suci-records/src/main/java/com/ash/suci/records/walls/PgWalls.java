// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import static com.ash.suci.records.walls.Barriers.exec;
import static com.ash.suci.records.walls.Barriers.strings;

import com.ash.suci.core.CallNumber;
import com.ash.suci.persistence.FlatJson;
import com.ash.suci.persistence.PgAdminChanges;
import com.ash.suci.records.RecordsException;
import com.ash.suci.records.RecordsException.Kind;
import com.ash.suci.records.RecordsVocabulary;
import com.ash.suci.records.Sealed;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * {@link Walls} on PostgreSQL (S17 §1, ruling 8). Opening a wall, adding a node and removing an insider tighten: applied at once, audited
 * {@code wall.open} or {@code wall.change}. Naming insiders, removing a node and closing loosen: proposed through the change store, applied
 * by {@link WallChanges} when a second person approves. A wall is managed by a person holding wall.manage over every node it protects, who is
 * not thereby inside it; anyone else (an agent included) hears "There is no such wall." whether it exists or not. Insiders are read with
 * wall.manage or audit.read only. The reason of an at-once tightening is required but stored nowhere: the audit line never holds a reason,
 * and the schema keeps none for a tightening. Stateless.
 */
public final class PgWalls implements Walls {

    public static final String NO_WALL = "There is no such wall.";
    public static final String NO_NODE = "There is no such node.";
    static final Pattern CODE = Pattern.compile("^[A-Z0-9][A-Z0-9._-]{0,39}$");
    /** The most nodes one wall is opened around in one call. */
    public static final int MOST_NODES = 100;

    private final Barriers b;
    private final PgAdminChanges changes;

    public PgWalls(Barriers barriers, PgAdminChanges changes) {
        this.b = barriers;
        this.changes = changes;
    }

    /** The AAD a wall's opening reason is sealed under. */
    static String reasonAad(UUID wall) {
        return "suci-wall/reason/" + wall;
    }

    @Override
    public UUID open(String code, List<CallNumber> nodes, String reason, String actor) {
        String c0 = code == null ? "" : code.strip();
        if (!CODE.matcher(c0).matches()) {
            throw new RecordsException(Kind.INVALID, "A wall's code is 1 to 40 capital letters, digits, dots, dashes or underscores.");
        }
        if (nodes == null || nodes.isEmpty() || nodes.size() > MOST_NODES) {
            throw new RecordsException(Kind.INVALID, "A wall protects 1 to " + MOST_NODES + " nodes.");
        }
        // a reason is kept, sealed, on the OPEN row when one is given, and not required (S17 review ruling 3)
        String why = reason == null || reason.isBlank() ? null : Barriers.sentence(reason, "The reason");
        return b.act(RecordsVocabulary.AUDIT_WALL_OPEN, c0, actor, c -> {
            List<Barriers.Node> found = new ArrayList<>();
            for (CallNumber cn : nodes) {
                Barriers.Node n = Barriers.node(c, cn);
                if (n == null || !Barriers.holds(c, actor, RecordsVocabulary.WALL_MANAGE, n.path())) {
                    throw new RecordsException(Kind.MISSING, NO_NODE);
                }
                found.add(n);
            }
            if (Barriers.exists(c, "SELECT 1 FROM walls WHERE code = ?", c0)) {
                throw new RecordsException(Kind.REFUSED, "A wall with this code exists.");
            }
            UUID wall;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO walls (code, created_by) VALUES (?, ?) RETURNING wall_id")) {
                Barriers.bind(ps, c0, actor);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    wall = rs.getObject(1, UUID.class);
                }
            }
            Sealed sealed = why == null ? null : b.seal(c, reasonAad(wall), why);
            exec(c, "INSERT INTO wall_states (wall_id, state, set_by, reason_enc, key_enc) VALUES (?, 'OPEN', ?, ?, ?)", wall, actor,
                    sealed == null ? null : sealed.enc(), sealed == null ? null : sealed.keyEnc());
            for (Barriers.Node n : found.stream().distinct().toList()) {
                exec(c, "INSERT INTO wall_nodes (wall_id, node_id, set_by) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", wall, n.id(), actor);
            }
            b.audit(c, actor, RecordsVocabulary.AUDIT_WALL_OPEN, wall.toString(), "ALLOWED", null);
            return wall;
        });
    }

    @Override
    public UUID proposeInsiders(UUID wall, List<Insider> insiders, String reason, String actor) {
        if (insiders == null || insiders.isEmpty()) {
            throw new RecordsException(Kind.INVALID, "Name at least one insider.");
        }
        String why = Barriers.sentence(reason, "The reason");
        return b.act(RecordsVocabulary.AUDIT_WALL_CHANGE, String.valueOf(wall), actor, c -> {
            CallNumber scope = managed(c, wall, actor);
            String payload = FlatJson.object("wall", FlatJson.quote(wall.toString()), "scope", FlatJson.quote(scope == null ? null : scope.toString()),
                    "persons", FlatJson.quote(WallChanges.join(WallChanges.ids(insiders, true))),
                    "groups", FlatJson.quote(WallChanges.join(WallChanges.ids(insiders, false))));
            return propose(c, RecordsVocabulary.CHANGE_WALL_OPEN, payload, why, actor);
        });
    }

    @Override
    public void addNode(UUID wall, CallNumber node, String actor) {
        b.act(RecordsVocabulary.AUDIT_WALL_CHANGE, String.valueOf(wall), actor, c -> {
            managed(c, wall, actor);
            Barriers.Node n = node == null ? null : Barriers.node(c, node);
            if (n == null || !Barriers.holds(c, actor, RecordsVocabulary.WALL_MANAGE, n.path())) {
                throw new RecordsException(Kind.MISSING, NO_NODE);
            }
            if (!"OPEN".equals(state(c, wall))) {
                throw new RecordsException(Kind.REFUSED, "The wall is closed.");
            }
            exec(c, "INSERT INTO wall_nodes (wall_id, node_id, set_by) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", wall, n.id(), actor);
            b.audit(c, actor, RecordsVocabulary.AUDIT_WALL_CHANGE, wall.toString(), "ALLOWED", "wall.node.add");
            return null;
        });
    }

    @Override
    public UUID proposeRemoveNode(UUID wall, CallNumber node, String reason, String actor) {
        String why = Barriers.sentence(reason, "The reason");
        return b.act(RecordsVocabulary.AUDIT_WALL_CHANGE, String.valueOf(wall), actor, c -> {
            CallNumber scope = managed(c, wall, actor);
            if (node == null || !Barriers.exists(c, "SELECT 1 FROM wall_nodes wn JOIN library_nodes n ON n.node_id = wn.node_id WHERE wn.wall_id = ? "
                    + "AND n.ltree_path = ?::ltree AND wn.tx_to IS NULL AND wn.valid_to IS NULL", wall, node.ltree())) {
                throw new RecordsException(Kind.MISSING, NO_NODE);
            }
            String payload = FlatJson.object("wall", FlatJson.quote(wall.toString()), "scope", FlatJson.quote(scope == null ? null : scope.toString()),
                    "node", FlatJson.quote(node.toString()));
            return propose(c, RecordsVocabulary.CHANGE_WALL_NODE_REMOVE, payload, why, actor);
        });
    }

    @Override
    public void removeInsider(UUID wall, Insider insider, String actor) {
        b.act(RecordsVocabulary.AUDIT_WALL_CHANGE, String.valueOf(wall), actor, c -> {
            managed(c, wall, actor);
            String person = insider instanceof Insider.Person p ? p.principalId() : null;
            String group = insider instanceof Insider.Group g ? g.groupId() : null;
            // tightening, at once: the open row is closed in transaction time and its successor ends now in valid time, with no change
            int n = exec(c, "WITH old AS (UPDATE wall_insiders SET tx_to = now() WHERE wall_id = ? AND principal_id IS NOT DISTINCT FROM ? "
                    + "AND group_id IS NOT DISTINCT FROM ? AND tx_to IS NULL AND valid_to IS NULL RETURNING *) "
                    + "INSERT INTO wall_insiders (wall_id, principal_id, group_id, valid_from, valid_to, set_by) "
                    + "SELECT wall_id, principal_id, group_id, valid_from, now(), ? FROM old", wall, person, group, actor);
            if (n != 1) {
                throw new RecordsException(Kind.MISSING, "There is no such insider.");
            }
            b.audit(c, actor, RecordsVocabulary.AUDIT_WALL_CHANGE, wall.toString(), "ALLOWED", "wall.insider.remove");
            return null;
        });
    }

    @Override
    public UUID proposeAddInsider(UUID wall, Insider insider, String reason, String actor) {
        if (insider == null) {
            throw new RecordsException(Kind.INVALID, "Name the insider.");
        }
        String why = Barriers.sentence(reason, "The reason");
        return b.act(RecordsVocabulary.AUDIT_WALL_CHANGE, String.valueOf(wall), actor, c -> {
            CallNumber scope = managed(c, wall, actor);
            String key = insider instanceof Insider.Person ? "person" : "group";
            String id = insider instanceof Insider.Person p ? p.principalId() : ((Insider.Group) insider).groupId();
            String payload = FlatJson.object("wall", FlatJson.quote(wall.toString()), "scope", FlatJson.quote(scope == null ? null : scope.toString()),
                    key, FlatJson.quote(id));
            return propose(c, RecordsVocabulary.CHANGE_WALL_INSIDER_ADD, payload, why, actor);
        });
    }

    @Override
    public UUID proposeClose(UUID wall, String reason, String actor) {
        String why = Barriers.sentence(reason, "The reason");
        return b.act(RecordsVocabulary.AUDIT_WALL_CHANGE, String.valueOf(wall), actor, c -> {
            CallNumber scope = managed(c, wall, actor);
            if (!"OPEN".equals(state(c, wall))) {
                throw new RecordsException(Kind.REFUSED, "The wall is closed.");
            }
            String payload = FlatJson.object("wall", FlatJson.quote(wall.toString()), "scope", FlatJson.quote(scope == null ? null : scope.toString()));
            return propose(c, RecordsVocabulary.CHANGE_WALL_CLOSE, payload, why, actor);
        });
    }

    @Override
    public Optional<Wall> wall(UUID wall, String actor) {
        return b.read(c -> seen(c, wall, actor) ? Optional.of(load(c, wall)) : Optional.empty());
    }

    @Override
    public List<Wall> walls(String actor) {
        return b.read(c -> {
            List<Wall> out = new ArrayList<>();
            for (String id : strings(c, "SELECT wall_id::text FROM walls ORDER BY code")) {
                UUID w = UUID.fromString(id);
                if (seen(c, w, actor)) {
                    out.add(load(c, w));
                }
            }
            return out;
        });
    }

    @Override
    public List<Insider> insiders(UUID wall, String actor) {
        return b.read(c -> {
            if (!seen(c, wall, actor)) {
                throw new RecordsException(Kind.MISSING, NO_WALL);
            }
            List<Insider> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT principal_id, group_id FROM wall_insiders WHERE wall_id = ? AND tx_to IS NULL "
                    + "AND valid_to IS NULL ORDER BY COALESCE(principal_id, group_id)")) {
                ps.setObject(1, wall);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1) != null ? new Insider.Person(rs.getString(1)) : new Insider.Group(rs.getString(2)));
                    }
                }
            }
            return out;
        });
    }

    // ------------------------------------------------------------------------------------------------------------------------- helpers

    /** The paths of the wall's current nodes. */
    static List<String> paths(Connection c, UUID wall) throws SQLException {
        return strings(c, "SELECT n.ltree_path::text FROM wall_nodes wn JOIN library_nodes n ON n.node_id = wn.node_id WHERE wn.wall_id = ? "
                + "AND wn.tx_to IS NULL AND wn.valid_to IS NULL ORDER BY 1", wall);
    }

    static List<CallNumber> nodes(Connection c, UUID wall) throws SQLException {
        return strings(c, "SELECT n.call_number FROM wall_nodes wn JOIN library_nodes n ON n.node_id = wn.node_id WHERE wn.wall_id = ? "
                + "AND wn.tx_to IS NULL AND wn.valid_to IS NULL ORDER BY n.ltree_path", wall).stream().map(CallNumber::parse).toList();
    }

    static String state(Connection c, UUID wall) throws SQLException {
        List<String> s = strings(c, "SELECT state FROM wall_states WHERE wall_id = ? AND tx_to IS NULL", wall);
        return s.isEmpty() ? null : s.get(0);
    }

    static boolean wallExists(Connection c, UUID wall) throws SQLException {
        return wall != null && Barriers.exists(c, "SELECT 1 FROM walls WHERE wall_id = ?", wall);
    }

    /** Whether the actor manages the wall: a person holding wall.manage over every node it protects (over the installation for a bare one). */
    static boolean manages(Connection c, UUID wall, String actor) throws SQLException {
        if (!wallExists(c, wall)) {
            return false;
        }
        List<String> p = paths(c, wall);
        return Barriers.holdsAll(c, actor, RecordsVocabulary.WALL_MANAGE, p.isEmpty() ? List.of("") : p);
    }

    /** Whether the actor may read the wall: its manager, or a holder of audit.read over the installation. */
    static boolean seen(Connection c, UUID wall, String actor) throws SQLException {
        return manages(c, wall, actor) || (wallExists(c, wall) && Barriers.holds(c, actor, RecordsVocabulary.AUDIT_READ, ""));
    }

    /** Refuses anyone but the wall's manager with the 404 of a missing wall; the scope its changes are approved at. */
    private static CallNumber managed(Connection c, UUID wall, String actor) throws SQLException {
        if (!manages(c, wall, actor)) {
            throw new RecordsException(Kind.MISSING, NO_WALL);
        }
        return Barriers.common(nodes(c, wall));
    }

    private static Wall load(Connection c, UUID wall) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT w.code, s.state, w.created_by, w.created_at FROM walls w JOIN wall_states s "
                + "ON s.wall_id = w.wall_id AND s.tx_to IS NULL WHERE w.wall_id = ?")) {
            ps.setObject(1, wall);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new Wall(wall, rs.getString(1), WallState.valueOf(rs.getString(2)), nodes(c, wall), rs.getString(3), Barriers.instant(rs, 4));
            }
        }
    }

    /** Proposes in the caller's transaction, the change store's refusals as the records' (a 403 or 404 is the 404 of a missing wall). */
    private UUID propose(Connection c, String kind, String payload, String reason, String actor) throws SQLException {
        return propose(changes, c, kind, payload, reason, actor, NO_WALL);
    }

    static UUID propose(PgAdminChanges changes, Connection c, String kind, String payload, String reason, String actor, String missing) throws SQLException {
        try {
            return changes.propose(c, kind, payload, reason, actor);
        } catch (PgAdminChanges.Refusal e) {
            throw switch (e.status()) {
                case 403, 404 -> new RecordsException(Kind.MISSING, missing);
                case 400 -> new RecordsException(Kind.INVALID, sentence(e.getMessage()));
                default -> new RecordsException(Kind.REFUSED, sentence(e.getMessage()));
            };
        }
    }

    /** A store's message as one sentence: a capital first and a full stop. */
    static String sentence(String m) {
        String s = m == null || m.isBlank() ? "The change was refused" : m.strip();
        s = Character.toUpperCase(s.charAt(0)) + s.substring(1);
        return s.endsWith(".") ? s : s + ".";
    }
}
