// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.walls;

import static com.ash.suci.records.walls.Barriers.exec;
import static com.ash.suci.records.walls.Barriers.exists;
import static com.ash.suci.records.walls.Barriers.strings;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.persistence.FlatJson;
import com.ash.suci.records.RecordsSettings;
import com.ash.suci.records.RecordsVocabulary;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The maker-checker kinds of walls, crossings and break-glass (S17 §0): what loosens waits for a second person. Each payload is a flat JSON
 * object (the change store's form) and names its scope, the deepest node that holds the wall's nodes, so the approver needs their approving
 * permission there. A row written by {@link ChangeHandler#apply} carries the change's id, which the schema checks is an approved change of its
 * kind ({@code records_change_check}, {@code barrier_grants_check}).
 *
 * <ul>
 * <li>{@code wall.open}: the first insiders of a wall opened at once (ruling 8). Nobody approves their own place inside.</li>
 * <li>{@code wall.insider.add}: one person or group inside; the subject may not approve it.</li>
 * <li>{@code wall.node.remove}: a node no longer walled, from now; the past keeps it.</li>
 * <li>{@code wall.close}: the wall stops; closed in transaction time, so an as-of view before the close still sees it.</li>
 * <li>{@code wall.cross}: a crossing for one person, approved with wall.cross.approve, never by the person; its reason sealed in the payload.</li>
 * <li>{@code breakglass.open}: a READ grant at one node, asked with breakglass.request and opened with breakglass.approve, never by the
 * requester; its reason sealed in the payload.</li>
 * </ul>
 * Stateless: every handler keeps only final configuration.
 */
public final class WallChanges {

    private WallChanges() {
    }

    /** Every handler of the kinds this lane owns. */
    public static List<ChangeHandler> all(String node, RecordsSettings settings) {
        return List.of(open(node), insiderAdd(node), nodeRemove(node), close(node), cross(node, settings), breakGlassOpen(node, settings));
    }

    public static ChangeHandler open(String node) {
        return new Open(node);
    }

    public static ChangeHandler insiderAdd(String node) {
        return new InsiderAdd(node);
    }

    public static ChangeHandler nodeRemove(String node) {
        return new NodeRemove(node);
    }

    public static ChangeHandler close(String node) {
        return new Close(node);
    }

    public static ChangeHandler cross(String node, RecordsSettings settings) {
        return new Cross(node, settings);
    }

    public static ChangeHandler breakGlassOpen(String node, RecordsSettings settings) {
        return new BreakGlassOpen(node, settings);
    }

    /** Insiders as a payload keeps them: ids joined by a newline (an id never holds one). */
    static String join(List<String> ids) {
        return String.join("\n", ids);
    }

    static List<String> split(String joined) {
        return joined == null || joined.isEmpty() ? List.of() : Arrays.asList(joined.split("\n"));
    }

    /** What every wall kind shares: the wall, its scope, and a basis over the wall's state, nodes and insiders now. */
    abstract static class OnWall implements ChangeHandler {
        final String node;

        OnWall(String node) {
            this.node = node;
        }

        static Map<String, Object> read(String payload) {
            return FlatJson.read(payload);
        }

        static UUID wall(Map<String, Object> p) {
            try {
                return UUID.fromString(String.valueOf(FlatJson.text(p, "wall")));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("there is no such wall");
            }
        }

        @Override
        public CallNumber scope(String payloadJson) {
            String s = FlatJson.text(read(payloadJson), "scope");
            return s == null || s.isBlank() ? null : CallNumber.parse(s);
        }

        @Override
        public Optional<String> subject(String payloadJson) {
            return Optional.empty();
        }

        /** The wall's code and whether it is OPEN now; refuses a wall that does not exist. */
        static String[] state(Connection c, UUID wall) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement("SELECT w.code, s.state FROM walls w JOIN wall_states s ON s.wall_id = w.wall_id AND s.tx_to IS NULL "
                    + "WHERE w.wall_id = ?")) {
                ps.setObject(1, wall);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalArgumentException("there is no such wall");
                    }
                    return new String[] {rs.getString(1), rs.getString(2)};
                }
            }
        }

        static void open(Connection c, UUID wall) throws SQLException {
            if (!"OPEN".equals(state(c, wall)[1])) {
                throw new IllegalStateException("the wall is closed");
            }
        }

        @Override
        public String basis(Connection c, String payloadJson) throws SQLException {
            UUID wall = wall(read(payloadJson));
            String[] s = state(c, wall);
            List<String> nodes = strings(c, "SELECT n.call_number FROM wall_nodes wn JOIN library_nodes n ON n.node_id = wn.node_id WHERE wn.wall_id = ? "
                    + "AND wn.tx_to IS NULL AND wn.valid_to IS NULL ORDER BY 1", wall);
            List<String> inside = strings(c, "SELECT COALESCE('p:' || principal_id, 'g:' || group_id) FROM wall_insiders WHERE wall_id = ? "
                    + "AND tx_to IS NULL AND valid_to IS NULL ORDER BY 1", wall);
            return Barriers.sha256(s[1] + "|" + String.join(",", nodes) + "|" + String.join(",", inside));
        }

        void audit(Connection c, String by, String action, String target, String kind) throws SQLException {
            exec(c, "INSERT INTO audit_log (principal_id, action, target, outcome, detail, node_id) VALUES (?, ?, ?, 'ALLOWED', "
                    + "jsonb_build_object('kind', ?::text), ?)", by, action, target, kind, node);
        }

        /** Inserts one insider row for the change being applied, unless already inside. */
        static void insider(Connection c, UUID wall, String person, String group, String setBy, UUID change) throws SQLException {
            if (exists(c, "SELECT 1 FROM wall_insiders WHERE wall_id = ? AND principal_id IS NOT DISTINCT FROM ? AND group_id IS NOT DISTINCT FROM ? "
                    + "AND tx_to IS NULL AND valid_to IS NULL", wall, person, group)) {
                return;
            }
            exec(c, "INSERT INTO wall_insiders (wall_id, principal_id, group_id, set_by, change_id) VALUES (?, ?, ?, ?, ?)", wall, person, group, setBy, change);
        }

        /** Refuses a person or group that is not one (an agent is never named inside). */
        static void insiderKind(Connection c, String person, String group) throws SQLException {
            String kind = Barriers.kindOf(c, person != null ? person : group);
            if (!(person != null ? "USER" : "GROUP").equals(kind)) {
                throw new IllegalArgumentException("an insider is an active person or group");
            }
        }
    }

    /** {@code wall.open}: payload {@code {"wall","scope","persons","groups"}}. */
    static final class Open extends OnWall {
        Open(String node) {
            super(node);
        }

        @Override
        public String kind() {
            return RecordsVocabulary.CHANGE_WALL_OPEN;
        }

        @Override
        public Description describe(Connection c, String payloadJson) throws SQLException {
            Map<String, Object> p = read(payloadJson);
            UUID wall = wall(p);
            String code = state(c, wall)[0];
            List<String> persons = split(FlatJson.text(p, "persons")), groups = split(FlatJson.text(p, "groups"));
            if (persons.isEmpty() && groups.isEmpty()) {
                throw new IllegalArgumentException("name at least one insider");
            }
            for (String x : persons) {
                insiderKind(c, x, null);
            }
            for (String g : groups) {
                insiderKind(c, null, g);
            }
            return new Description("Name the first insiders of wall " + code + ".", FlatJson.object("before", FlatJson.object("insiders", "[]"),
                    "after", FlatJson.object("persons", FlatJson.array(persons), "groups", FlatJson.array(groups))));
        }

        @Override
        public void apply(Connection c, String payloadJson, String approver) throws SQLException {
            Map<String, Object> p = read(payloadJson);
            UUID wall = wall(p);
            open(c, wall);
            Applying a = ChangeHandler.applying(c);
            List<String> persons = split(FlatJson.text(p, "persons")), groups = split(FlatJson.text(p, "groups"));
            for (String x : persons) {
                if (exists(c, "SELECT 1 WHERE same_person(?, ?)", approver, x)) {
                    throw new IllegalStateException("nobody approves their own place inside a wall");
                }
            }
            if (!groups.isEmpty() && exists(c, "SELECT 1 FROM identities_at(?, now(), now()) i WHERE i = ANY (?)", approver,
                    c.createArrayOf("text", groups.toArray()))) {
                throw new IllegalStateException("nobody approves their own place inside a wall");
            }
            for (String x : persons) {
                insiderKind(c, x, null);
                insider(c, wall, x, null, a.proposer(), a.changeId());
            }
            for (String g : groups) {
                insiderKind(c, null, g);
                insider(c, wall, null, g, a.proposer(), a.changeId());
            }
            audit(c, approver, RecordsVocabulary.AUDIT_WALL_CHANGE, wall.toString(), kind());
        }
    }

    /** {@code wall.insider.add}: payload {@code {"wall","scope","person"}} or {@code {"wall","scope","group"}}. */
    static final class InsiderAdd extends OnWall {
        InsiderAdd(String node) {
            super(node);
        }

        @Override
        public String kind() {
            return RecordsVocabulary.CHANGE_WALL_INSIDER_ADD;
        }

        @Override
        public Optional<String> subject(String payloadJson) {
            Map<String, Object> p = read(payloadJson);
            String person = FlatJson.text(p, "person");
            return Optional.ofNullable(person != null ? person : FlatJson.text(p, "group"));
        }

        @Override
        public Description describe(Connection c, String payloadJson) throws SQLException {
            Map<String, Object> p = read(payloadJson);
            String code = state(c, wall(p))[0];
            String person = FlatJson.text(p, "person"), group = FlatJson.text(p, "group");
            if ((person == null) == (group == null)) {
                throw new IllegalArgumentException("an insider is a person or a group");
            }
            insiderKind(c, person, group);
            String who = person != null ? person : group;
            return new Description("Put " + who + " inside wall " + code + ".", FlatJson.object("before", FlatJson.object("inside", "false"),
                    "after", FlatJson.object("insider", FlatJson.quote(who), "inside", "true")));
        }

        @Override
        public void apply(Connection c, String payloadJson, String approver) throws SQLException {
            Map<String, Object> p = read(payloadJson);
            UUID wall = wall(p);
            open(c, wall);
            String person = FlatJson.text(p, "person"), group = FlatJson.text(p, "group");
            insiderKind(c, person, group);
            Applying a = ChangeHandler.applying(c);
            insider(c, wall, person, group, a.proposer(), a.changeId());
            audit(c, approver, RecordsVocabulary.AUDIT_WALL_CHANGE, wall.toString(), kind());
        }
    }

    /** {@code wall.node.remove}: payload {@code {"wall","scope","node"}} (a Call Number). */
    static final class NodeRemove extends OnWall {
        NodeRemove(String node) {
            super(node);
        }

        @Override
        public String kind() {
            return RecordsVocabulary.CHANGE_WALL_NODE_REMOVE;
        }

        private static CallNumber target(Map<String, Object> p) {
            String s = FlatJson.text(p, "node");
            if (s == null || s.isBlank()) {
                throw new IllegalArgumentException("name the node to take out of the wall");
            }
            return CallNumber.parse(s);
        }

        @Override
        public Description describe(Connection c, String payloadJson) throws SQLException {
            Map<String, Object> p = read(payloadJson);
            String code = state(c, wall(p))[0];
            CallNumber n = target(p);
            return new Description("Take " + n + " out of wall " + code + ".", FlatJson.object("before", FlatJson.object("walled", "true"),
                    "after", FlatJson.object("node", FlatJson.quote(n.toString()), "walled", "false")));
        }

        @Override
        public void apply(Connection c, String payloadJson, String approver) throws SQLException {
            Map<String, Object> p = read(payloadJson);
            UUID wall = wall(p);
            CallNumber n = target(p);
            Applying a = ChangeHandler.applying(c);
            int moved = exec(c, "WITH old AS (UPDATE wall_nodes SET tx_to = now() WHERE wall_id = ? AND tx_to IS NULL AND valid_to IS NULL "
                    + "AND node_id = (SELECT node_id FROM library_nodes WHERE ltree_path = ?::ltree) RETURNING *) "
                    + "INSERT INTO wall_nodes (wall_id, node_id, valid_from, valid_to, set_by, change_id) "
                    + "SELECT wall_id, node_id, valid_from, now(), ?, ? FROM old", wall, n.ltree(), a.proposer(), a.changeId());
            if (moved != 1) {
                throw new IllegalStateException("the node is not inside the wall");
            }
            audit(c, approver, RecordsVocabulary.AUDIT_WALL_CHANGE, wall.toString(), kind());
        }
    }

    /** {@code wall.close}: payload {@code {"wall","scope"}}. */
    static final class Close extends OnWall {
        Close(String node) {
            super(node);
        }

        @Override
        public String kind() {
            return RecordsVocabulary.CHANGE_WALL_CLOSE;
        }

        @Override
        public Description describe(Connection c, String payloadJson) throws SQLException {
            String code = state(c, wall(read(payloadJson)))[0];
            return new Description("Close wall " + code + ".", FlatJson.object("before", FlatJson.object("state", FlatJson.quote("OPEN")),
                    "after", FlatJson.object("state", FlatJson.quote("CLOSED"))));
        }

        @Override
        public void apply(Connection c, String payloadJson, String approver) throws SQLException {
            UUID wall = wall(read(payloadJson));
            Applying a = ChangeHandler.applying(c);
            int moved = exec(c, "WITH old AS (UPDATE wall_states SET tx_to = now() WHERE wall_id = ? AND tx_to IS NULL AND state = 'OPEN' RETURNING *) "
                    + "INSERT INTO wall_states (wall_id, state, valid_from, set_by, change_id) SELECT wall_id, 'CLOSED', now(), ?, ? FROM old",
                    wall, a.proposer(), a.changeId());
            if (moved != 1) {
                throw new IllegalStateException("the wall is closed");
            }
            audit(c, approver, RecordsVocabulary.AUDIT_WALL_CHANGE, wall.toString(), kind());
        }
    }

    /**
     * {@code wall.cross}: payload {@code {"wall","scope","person","crossing","seconds","reasonEnc","keyEnc"}}. The crossing's id is chosen at
     * the proposal so its sealed reason is bound to it; one approval opens one crossing (the schema's unique change_id).
     */
    static final class Cross extends OnWall {
        private final RecordsSettings settings;

        Cross(String node, RecordsSettings settings) {
            super(node);
            this.settings = settings;
        }

        @Override
        public String kind() {
            return RecordsVocabulary.CHANGE_WALL_CROSS;
        }

        @Override
        public String approvePermission() {
            return RecordsVocabulary.WALL_CROSS_APPROVE;
        }

        @Override
        public Optional<String> subject(String payloadJson) {
            return Optional.ofNullable(FlatJson.text(read(payloadJson), "person"));
        }

        long seconds(Map<String, Object> p) {
            long s;
            try {
                s = Long.parseLong(String.valueOf(FlatJson.text(p, "seconds")));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("a crossing has a length");
            }
            if (s < 1 || s > settings.crossingMax().toSeconds()) {
                throw new IllegalArgumentException("a crossing lasts at most " + settings.crossingMaxDays() + " days");
            }
            return s;
        }

        @Override
        public Description describe(Connection c, String payloadJson) throws SQLException {
            Map<String, Object> p = read(payloadJson);
            UUID wall = wall(p);
            String code = state(c, wall)[0];
            String person = FlatJson.text(p, "person");
            if (!Barriers.person(c, person)) {
                throw new IllegalArgumentException("only a person may cross a wall");
            }
            long s = seconds(p);
            return new Description("Let " + person + " cross wall " + code + " for " + Math.max(1, s / 3600) + " hours.",
                    FlatJson.object("before", FlatJson.object("crossing", "false"), "after", FlatJson.object("person", FlatJson.quote(person),
                            "seconds", Long.toString(s))));
        }

        @Override
        public void apply(Connection c, String payloadJson, String approver) throws SQLException {
            Map<String, Object> p = read(payloadJson);
            UUID wall = wall(p);
            open(c, wall);
            String person = FlatJson.text(p, "person");
            UUID crossing = UUID.fromString(String.valueOf(FlatJson.text(p, "crossing")));
            Applying a = ChangeHandler.applying(c);
            exec(c, "INSERT INTO wall_crossings (crossing_id, wall_id, principal_id, reason_enc, key_enc, expires_at, change_id) "
                    + "VALUES (?, ?, ?, ?, ?, now() + make_interval(secs => ?), ?)", crossing, wall, person, Barriers.unb64(FlatJson.text(p, "reasonEnc")),
                    Barriers.unb64(FlatJson.text(p, "keyEnc")), (double) seconds(p), a.changeId());
            // its review is owed when it ends: the task is made now, for whoever holds breakglass.review (no sweep waits for the end)
            exec(c, "INSERT INTO tasks (kind, subject_id, by_permission, due_at) SELECT ?, ?, ?, expires_at FROM wall_crossings WHERE crossing_id = ?",
                    RecordsVocabulary.TASK_CROSSING_REVIEW, crossing, RecordsVocabulary.BREAKGLASS_REVIEW, crossing);
            audit(c, approver, RecordsVocabulary.AUDIT_WALL_CROSS, crossing.toString(), kind());
        }
    }

    /**
     * {@code breakglass.open}: payload {@code {"grant","node","scope","person","hours","reasonEnc","keyEnc"}}. Proposed with breakglass.request
     * over the node, approved with breakglass.approve; the requester is its subject, so never its approver.
     */
    static final class BreakGlassOpen implements ChangeHandler {
        private final String node;
        private final RecordsSettings settings;

        BreakGlassOpen(String node, RecordsSettings settings) {
            this.node = node;
            this.settings = settings;
        }

        @Override
        public String kind() {
            return RecordsVocabulary.CHANGE_BREAKGLASS_OPEN;
        }

        @Override
        public String proposePermission() {
            return RecordsVocabulary.BREAKGLASS_REQUEST;
        }

        @Override
        public String approvePermission() {
            return RecordsVocabulary.BREAKGLASS_APPROVE;
        }

        @Override
        public CallNumber scope(String payloadJson) {
            String s = FlatJson.text(FlatJson.read(payloadJson), "node");
            if (s == null || s.isBlank()) {
                throw new IllegalArgumentException("name the node to read");
            }
            return CallNumber.parse(s);
        }

        @Override
        public Optional<String> subject(String payloadJson) {
            return Optional.ofNullable(FlatJson.text(FlatJson.read(payloadJson), "person"));
        }

        int hours(Map<String, Object> p) {
            int h;
            try {
                h = Integer.parseInt(String.valueOf(FlatJson.text(p, "hours")));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("a break-glass read has a length");
            }
            if (h < 1 || h > settings.breakGlassHours()) {
                throw new IllegalArgumentException("a break-glass read lasts at most " + settings.breakGlassHours() + " hours");
            }
            return h;
        }

        @Override
        public Description describe(Connection c, String payloadJson) throws SQLException {
            Map<String, Object> p = FlatJson.read(payloadJson);
            String person = FlatJson.text(p, "person");
            if (!Barriers.person(c, person)) {
                throw new IllegalArgumentException("only a person may break the glass");
            }
            CallNumber n = scope(payloadJson);
            int h = hours(p);
            return new Description("Let " + person + " read " + n + " for " + h + " hours (break-glass).", FlatJson.object("before",
                    FlatJson.object("read", "false"), "after", FlatJson.object("person", FlatJson.quote(person), "node", FlatJson.quote(n.toString()),
                            "hours", Integer.toString(h))));
        }

        @Override
        public String basis(Connection c, String payloadJson) throws SQLException {
            Map<String, Object> p = FlatJson.read(payloadJson);
            CallNumber n = scope(payloadJson);
            String person = FlatJson.text(p, "person");
            return Barriers.sha256(n.ltree() + "|" + Barriers.person(c, person) + "|" + (Barriers.node(c, n) != null));
        }

        @Override
        public void apply(Connection c, String payloadJson, String approver) throws SQLException {
            Map<String, Object> p = FlatJson.read(payloadJson);
            Barriers.Node n = Barriers.node(c, scope(payloadJson));
            String person = FlatJson.text(p, "person");
            // a node gone, or behind a wall the person is now outside of, is the missing node (S17 review B3)
            if (n == null || PgBreakGlass.walled(c, person, n.path())) {
                throw new IllegalStateException("There is no such node.");
            }
            UUID grant = UUID.fromString(String.valueOf(FlatJson.text(p, "grant")));
            Applying a = ChangeHandler.applying(c);
            exec(c, "INSERT INTO break_glass_grants (grant_id, principal_id, node_id, reason_enc, key_enc, mode, expires_at, change_id) "
                    + "VALUES (?, ?, ?, ?, ?, 'APPROVED', now() + make_interval(hours => ?), ?)", grant, person, n.id(),
                    Barriers.unb64(FlatJson.text(p, "reasonEnc")), Barriers.unb64(FlatJson.text(p, "keyEnc")), hours(p), a.changeId());
            // due when the grant ends: the console shows a review task only once it may be closed (review L6w)
            exec(c, "INSERT INTO tasks (kind, subject_id, by_permission, due_at) SELECT ?, ?, ?, expires_at FROM break_glass_grants WHERE grant_id = ?",
                    RecordsVocabulary.TASK_BREAKGLASS_REVIEW, grant, RecordsVocabulary.BREAKGLASS_REVIEW, grant);
            exec(c, "INSERT INTO audit_log (principal_id, action, target, outcome, detail, node_id) VALUES (?, ?, ?, 'ALLOWED', "
                    + "jsonb_build_object('kind', ?::text), ?)", approver, RecordsVocabulary.AUDIT_BREAKGLASS_OPEN, grant.toString(), kind(), node);
        }
    }

    /** The ids of the persons (or of the groups) among {@code insiders}, for a payload. */
    static List<String> ids(List<Insider> insiders, boolean persons) {
        List<String> out = new ArrayList<>();
        for (Insider i : insiders) {
            if (persons && i instanceof Insider.Person x) {
                out.add(x.principalId());
            } else if (!persons && i instanceof Insider.Group g) {
                out.add(g.groupId());
            }
        }
        return out;
    }
}
