// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.query.lexical.Analyzer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** {@code search.stats.set}: ranks every search with another version of the word statistics. It changes everyone's answers, so two people agree. */
@Component
public class SearchStatsChange implements ChangeHandler {

    static final String KIND = "search.stats.set";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public String proposePermission() {
        return SearchOnChange.MANAGE;
    }

    /** The whole installation. */
    @Override
    public CallNumber scope(String payloadJson) {
        version(payloadJson);
        return null;
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.empty();
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        String version = version(payloadJson);
        try (PreparedStatement ps = c.prepareStatement("SELECT v.source, (SELECT sum(passages) FROM lex_stats_languages l WHERE l.stats_version = v.stats_version), "
                + "(SELECT count(*) FROM lex_stats s WHERE s.stats_version = v.stats_version) FROM lex_stats_versions v WHERE stats_version = ? AND analyzer = ?")) {
            ps.setString(1, version);
            ps.setString(2, Analyzer.VERSION);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("There are no word statistics " + version + " for the way words are read now.");
                }
                Map<String, Object> before = new LinkedHashMap<>(), after = new LinkedHashMap<>();
                before.put("version", LexStats.used(c).orElse(null));
                after.put("version", version);
                after.put("builtFrom", rs.getString(1));
                after.put("passages", rs.getLong(2));
                after.put("words", rs.getLong(3));
                return new Description("Rank every search with the word statistics " + version + ", built from " + rs.getString(1) + ".",
                        write(Map.of("before", before, "after", after)));
            }
        }
    }

    /** The version in use now. */
    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(LexStats.used(c).orElse("none").getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        describe(c, payloadJson);                                    // still there, and for the analyzer this node runs
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO lex_stats_used (stats_version, change_id) VALUES (?, ?)")) {
            ps.setString(1, version(payloadJson));
            ps.setObject(2, ChangeHandler.applying(c).changeId());
            ps.executeUpdate();
        }
    }

    static String payload(String version) {
        return write(Map.of("version", version));
    }

    private static String version(String payloadJson) {
        try {
            JsonNode n = JSON.readTree(payloadJson);
            if (n.isObject() && n.size() == 1 && n.path("version").isTextual()) {
                return n.get("version").asText();
            }
        } catch (JsonProcessingException e) {
            // refused below, in one sentence
        }
        throw new IllegalArgumentException("The change names one version of the word statistics.");
    }

    private static String write(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
