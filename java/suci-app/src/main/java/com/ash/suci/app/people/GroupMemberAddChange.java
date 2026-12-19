// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.people;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * {@code group.member.add}: putting a principal into a group that holds a role, itself or through a group it is in. Membership there is a
 * grant of that role, so it waits for a second person, as a role assignment does (the pattern of {@code scim.member.add}); otherwise an
 * administrator with role.assign could put themselves into a group and gain its role alone. Payload {@code {"group", "member", "scope"}}:
 * {@code scope} is the group's Library when every role the group reaches is held inside it, and absent (the whole installation) when not,
 * so its approver covers everything the membership grants. The basis is whether each is active, whether the member is in already, the
 * roles the group reaches now and, when the member is itself a group, everyone inside it now ({@code membersGaining}): each of them gains
 * the roles, so a join to the member group while the change waits makes it STALE rather than a grant its approver never saw.
 */
@Component
public class GroupMemberAddChange implements ChangeHandler {

    public static final String KIND = "group.member.add";
    private static final ObjectMapper JSON = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    /** The groups {@code group} is in, itself included, followed upwards as access control follows them. */
    static final String UPWARDS = "WITH RECURSIVE up(id, depth) AS (SELECT ?::text, 0 UNION SELECT gm.group_id, up.depth + 1 FROM group_members gm "
            + "JOIN up ON gm.member_id = up.id WHERE gm.tx_to IS NULL AND gm.valid_from <= now() AND (gm.valid_to IS NULL OR gm.valid_to > now()) "
            + "AND up.depth < 16) ";

    static String payload(String group, String member, CallNumber scope) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("group", group);
        p.put("member", member);
        if (scope != null) {
            p.put("scope", scope.toString());
        }
        try {
            return JSON.writeValueAsString(p);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The current role assignments ({@code role@scope}) that {@code group} reaches, itself or through the groups it is in; sorted. */
    static List<String> rolesReached(Connection c, String group) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(UPWARDS + "SELECT DISTINCT ra.role_id || '@' || ra.scope_path::text FROM role_assignments ra "
                + "WHERE ra.principal_id IN (SELECT id FROM up) AND ra.tx_to IS NULL AND ra.valid_from <= now() "
                + "AND (ra.valid_to IS NULL OR ra.valid_to > now()) ORDER BY 1")) {
            ps.setString(1, group);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    /** Everyone inside {@code group}, followed downwards through nested groups (itself excluded); sorted. */
    static final String DOWNWARDS = "WITH RECURSIVE down(id, depth) AS (SELECT ?::text, 0 UNION SELECT gm.member_id, down.depth + 1 FROM group_members gm "
            + "JOIN down ON gm.group_id = down.id WHERE gm.tx_to IS NULL AND gm.valid_from <= now() AND (gm.valid_to IS NULL OR gm.valid_to > now()) "
            + "AND down.depth < 16) ";

    /** The member's current transitive members when it is a group (the people who gain the roles with it); empty for anyone else. */
    static List<String> membersGaining(Connection c, String member) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(DOWNWARDS + "SELECT DISTINCT id FROM down WHERE id <> ? AND EXISTS "
                + "(SELECT 1 FROM principals WHERE principal_id = ? AND kind = 'GROUP') ORDER BY 1")) {
            ps.setString(1, member);
            ps.setString(2, member);
            ps.setString(3, member);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    /** Whether {@code group}, or a group it is in, is the member of a {@code group.member.add} still waiting for approval. */
    static boolean pendingAsMember(Connection c, String group) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(UPWARDS + "SELECT EXISTS (SELECT 1 FROM admin_changes WHERE kind = '" + KIND + "' "
                + "AND state = 'PROPOSED' AND payload->>'member' IN (SELECT id FROM up))")) {
            ps.setString(1, group);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /** Whether every role the group reaches is held inside {@code library} (then its approver needs to cover only that Library). */
    static boolean allWithin(Connection c, String group, CallNumber library) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(UPWARDS + "SELECT NOT EXISTS (SELECT 1 FROM role_assignments ra WHERE ra.principal_id IN "
                + "(SELECT id FROM up) AND ra.tx_to IS NULL AND ra.valid_from <= now() AND (ra.valid_to IS NULL OR ra.valid_to > now()) "
                + "AND NOT (nlevel(ra.scope_path) > 0 AND ra.scope_path <@ ?::ltree))")) {
            ps.setString(1, group);
            ps.setString(2, library.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        String s = text(read(payloadJson), "scope", false);
        try {
            return s == null ? null : CallNumber.parse(s);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("A membership change's scope is a Call Number.");
        }
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.of(text(read(payloadJson), "member", true));
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        JsonNode p = read(payloadJson);
        String group = text(p, "group", true), member = text(p, "member", true);
        String groupName = name(c, group, true), memberName = name(c, member, false);
        if (member(c, group, member)) {
            throw new IllegalStateException(member + " is in " + group + " already.");
        }
        List<String> roles = rolesReached(c, group);
        Map<String, Object> before = new LinkedHashMap<>(), after = new LinkedHashMap<>();
        before.put("group", group);
        before.put("member", member);
        before.put("inGroup", false);
        after.putAll(before);
        after.put("inGroup", true);
        after.put("rolesGained", roles);
        boolean memberIsGroup = isGroup(c, member);
        List<String> gaining = membersGaining(c, member);
        if (memberIsGroup) {
            after.put("membersGaining", gaining);
        }
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("before", before);
        diff.put("after", after);
        try {
            return new Description("Add " + memberName + " (" + member + ") to the group " + groupName + ", which holds " + roles.size()
                    + (roles.size() == 1 ? " role" : " roles") + (memberIsGroup ? "; " + gaining.size() + (gaining.size() == 1
                    ? " principal inside it gains them" : " principals inside it gain them") : "") + ".", JSON.writeValueAsString(diff));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        JsonNode p = read(payloadJson);
        String group = text(p, "group", true), member = text(p, "member", true);
        return sha256("group.member.add/1\ngroup=" + active(c, group) + "\nmember=" + active(c, member) + "\nin=" + member(c, group, member)
                + "\nroles=" + String.join(",", rolesReached(c, group))
                + (isGroup(c, member) ? "\nmembersGaining=" + String.join(",", membersGaining(c, member)) : ""));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        JsonNode p = read(payloadJson);
        String group = text(p, "group", true), member = text(p, "member", true);
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM principals WHERE principal_id = ? AND kind = 'GROUP' AND active FOR UPDATE")) {
            ps.setString(1, group);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("The group is no longer active.");
                }
            }
        }
        if (!"true".equals(active(c, member))) {
            throw new IllegalStateException("The new member is no longer active.");
        }
        try (PreparedStatement ps = c.prepareStatement(UPWARDS + "SELECT 1 FROM up WHERE id = ?")) {
            ps.setString(1, group);
            ps.setString(2, member);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw new IllegalStateException("The group is already inside " + member + ", so adding it would make a cycle.");
                }
            }
        }
        if (!member(c, group, member)) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO group_members (group_id, member_id, valid_from, source) VALUES (?, ?, now(), 'MANUAL')")) {
                ps.setString(1, group);
                ps.setString(2, member);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT bump_epoch('acl'), bump_epoch('library-card-scope')")) {
                ps.execute();
            }
        }
    }

    private static String name(Connection c, String id, boolean group) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT display_name FROM principals WHERE principal_id = ? AND active AND "
                + (group ? "kind = 'GROUP'" : "kind <> 'SERVICE'"))) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("There is no active " + (group ? "group " : "principal ") + id + ".");
                }
                return rs.getString(1);
            }
        }
    }

    private static boolean isGroup(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM principals WHERE principal_id = ? AND kind = 'GROUP'")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static String active(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT active FROM principals WHERE principal_id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Boolean.toString(rs.getBoolean(1)) : "missing";
            }
        }
    }

    private static boolean member(Connection c, String group, String member) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM group_members WHERE group_id = ? AND member_id = ? AND tx_to IS NULL "
                + "AND valid_from <= now() AND (valid_to IS NULL OR valid_to > now())")) {
            ps.setString(1, group);
            ps.setString(2, member);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static JsonNode read(String payloadJson) {
        try {
            JsonNode p = JSON.readTree(payloadJson);
            if (p == null || !p.isObject()) {
                throw new IllegalArgumentException("A membership change is a JSON object.");
            }
            return p;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("A membership change is a JSON object.");
        }
    }

    private static String text(JsonNode p, String field, boolean required) {
        JsonNode v = p.get(field);
        String s = v != null && v.isTextual() ? v.asText() : null;
        if (required && (s == null || s.isBlank())) {
            throw new IllegalArgumentException("A membership change names its " + field + ".");
        }
        return s;
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
