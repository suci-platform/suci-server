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
import java.util.regex.Pattern;

/**
 * {@code setting.change}: an Admin override row (config_overrides) set or reset. A setting reaches the whole installation, so its approver
 * holds change.approve over the whole installation. Payload {@code {"key", "value", "reset"}}. Which keys may be changed at all (never a
 * secret, the node, the database or sign-in) is decided before the proposal; the basis is the row in force for the key.
 */
public final class SettingChange implements ChangeHandler {

    public static final String KIND = "setting.change";
    private static final Pattern KEY = Pattern.compile("^(suci|console)\\.[a-z0-9_.-]+$");

    public static String payload(String key, String value) {
        return FlatJson.object("key", FlatJson.quote(key), "value", FlatJson.quote(value), "reset", Boolean.toString(value == null));
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        key(FlatJson.read(payloadJson));
        return null;
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.empty();
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        Map<String, Object> p = FlatJson.read(payloadJson);
        String key = key(p), value = reset(p) ? null : FlatJson.text(p, "value");
        if (!reset(p) && value == null) {
            throw new IllegalArgumentException("a value, or reset: true");
        }
        String now = current(c, key)[0];
        return new Description(value == null ? "Reset " + key + " to the value in the settings files" : "Set " + key + " to " + value,
                FlatJson.object("before", FlatJson.object("key", FlatJson.quote(key), "value", FlatJson.quote(now)),
                        "after", FlatJson.object("key", FlatJson.quote(key), "value", FlatJson.quote(value))));
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        String key = key(FlatJson.read(payloadJson));
        String[] row = current(c, key);
        return RoleAssignChange.sha256("setting.change/1\n" + key + "\n" + (row[1] == null ? "none" : row[1] + "\n" + row[0]));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        Map<String, Object> p = FlatJson.read(payloadJson);
        String key = key(p);
        Applying change = ChangeHandler.applying(c);
        exec(c, "UPDATE config_overrides SET tx_to = now() WHERE key = ? AND tx_to IS NULL", key);
        if (!reset(p)) {
            exec(c, "INSERT INTO config_overrides (key, value, proposed_by, approved_by, change_id) VALUES (?, ?, ?, ?, ?)", key, FlatJson.text(p, "value"),
                    change.proposer(), approver, change.changeId());
        }
    }

    /** The value in force and when it was set, or nulls. */
    private static String[] current(Connection c, String key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT value, tx_from::text FROM config_overrides WHERE key = ? AND tx_to IS NULL")) {
            bind(ps, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new String[] {rs.getString(1), rs.getString(2)} : new String[] {null, null};
            }
        }
    }

    private static String key(Map<String, Object> p) {
        String k = FlatJson.text(p, "key");
        if (k == null || !KEY.matcher(k).matches()) {
            throw new IllegalArgumentException("a setting key is suci.* or console.*");
        }
        return k;
    }

    private static boolean reset(Map<String, Object> p) {
        return Boolean.TRUE.equals(p.get("reset"));
    }

    private static void exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            ps.executeUpdate();
        }
    }
}
