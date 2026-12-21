// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.persistence.SearchSwitch;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * {@code search.index.on}: search turned on again at the node where it was turned off. It widens what can be found, so a second person
 * approves it; turning search off applies at once ({@link SearchIndexingController}).
 */
@Component
public class SearchOnChange implements ChangeHandler {

    static final String KIND = "search.index.on";
    static final String MANAGE = "search.manage";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public String proposePermission() {
        return MANAGE;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        try {
            JsonNode n = JSON.readTree(payloadJson);
            if (n.isObject() && n.size() == 1 && n.path("node").isTextual()) {
                return CallNumber.parse(n.get("node").asText());
            }
        } catch (JsonProcessingException | RuntimeException e) {
            // refused below, in one sentence
        }
        throw new IllegalArgumentException("The change names one node by its Call Number.");
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.empty();
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        CallNumber node = scope(payloadJson);
        requireOffHere(c, node);
        return new Description("Turn search on again at " + node + ".", "{\"before\":{\"indexed\":false},\"after\":{\"indexed\":true}}");
    }

    /** Where search is turned off at or above the node now. */
    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        String at = SearchSwitch.offAt(c, scope(payloadJson)).map(CallNumber::toString).orElse("on");
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(at.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        CallNumber node = scope(payloadJson);
        requireOffHere(c, node);
        SearchSwitch.on(c, node);
    }

    /** The higher node is not named: whoever asks may not see it. */
    private static void requireOffHere(Connection c, CallNumber node) throws SQLException {
        Optional<CallNumber> off = SearchSwitch.offAt(c, node);
        if (off.isEmpty()) {
            throw new IllegalStateException("Search is on at " + node + " already.");
        }
        if (!off.get().equals(node)) {
            throw new IllegalStateException("Search is turned off higher up, so it cannot be turned on at " + node + ".");
        }
    }

    static String payload(CallNumber node) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("node", node.toString());
        try {
            return JSON.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
