// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.PgAccessControl.bind;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;

/**
 * {@code scim.member.add}: the identity provider asked to put a person into a group that holds a PLATFORM role. SCIM never grants rights,
 * so the membership waits for a second person holding change.approve over the whole installation (a platform role reaches everywhere).
 * Payload {@code {"group", "member"}}. The basis is whether each is still active and whether the person is already in the group.
 */
public final class ScimMemberAddChange implements ChangeHandler {

    public static final String KIND = "scim.member.add";

    public static String payload(String group, String member) {
        return FlatJson.object("group", FlatJson.quote(group), "member", FlatJson.quote(member));
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        field(FlatJson.read(payloadJson), "group");
        return null;
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.of(field(FlatJson.read(payloadJson), "member"));
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        Map<String, Object> p = FlatJson.read(payloadJson);
        String group = field(p, "group"), member = field(p, "member");
        String groupName = name(c, group, "GROUP"), memberName = name(c, member, "USER");
        boolean in = member(c, group, member);
        return new Description("Add " + memberName + " (" + member + ") to the group " + groupName + ", which holds a platform role",
                FlatJson.object("before", FlatJson.object("group", FlatJson.quote(group), "member", FlatJson.quote(member), "inGroup", Boolean.toString(in)),
                        "after", FlatJson.object("group", FlatJson.quote(group), "member", FlatJson.quote(member), "inGroup", "true")));
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        Map<String, Object> p = FlatJson.read(payloadJson);
        String group = field(p, "group"), member = field(p, "member");
        return RoleAssignChange.sha256("scim.member.add/1\ngroup=" + active(c, group) + "\nmember=" + active(c, member) + "\nin=" + member(c, group, member));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        Map<String, Object> p = FlatJson.read(payloadJson);
        String group = field(p, "group"), member = field(p, "member");
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM principals WHERE principal_id = ? AND kind = 'GROUP' AND active FOR UPDATE")) {
            bind(ps, group);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("the group is no longer active");
                }
            }
        }
        if (!"true".equals(active(c, member))) {
            throw new IllegalStateException("the person is no longer active");
        }
        if (!member(c, group, member)) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO group_members (group_id, member_id, valid_from, source) VALUES (?, ?, now(), 'SCIM')")) {
                bind(ps, group, member);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT bump_epoch('acl'), bump_epoch('library-card-scope')")) {
                ps.execute();
            }
        }
    }

    private static String name(Connection c, String id, String kind) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT display_name FROM principals WHERE principal_id = ? AND kind = ? AND active")) {
            bind(ps, id, kind);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("there is no active " + kind.toLowerCase() + " " + id);
                }
                return rs.getString(1);
            }
        }
    }

    private static String active(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT active FROM principals WHERE principal_id = ?")) {
            bind(ps, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Boolean.toString(rs.getBoolean(1)) : "missing";
            }
        }
    }

    private static boolean member(Connection c, String group, String member) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM group_members WHERE group_id = ? AND member_id = ? AND tx_to IS NULL "
                + "AND valid_from <= now() AND (valid_to IS NULL OR valid_to > now())")) {
            bind(ps, group, member);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static String field(Map<String, Object> p, String key) {
        String s = FlatJson.text(p, key);
        if (s == null || s.isBlank()) {
            throw new IllegalArgumentException("a membership change names its " + key);
        }
        return s;
    }
}
