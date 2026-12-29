// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.shelves;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import com.ash.suci.llm.Hashes;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.ShelfVocabulary;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * {@code shelf.share}: a share that widens (to a group or an agent, any EDIT, or to someone who cannot read the home) waits for a second
 * person holding shelf.share over the Shelf's home (over the installation for a personal Study Table). Payload
 * {@code {"shelf", "principal", "role", "scope"?}}; the grantee may not approve it.
 */
@Component
public class ShelfShareChange implements ChangeHandler {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PgShelves shelves;
    private final ShelfViewers viewers;

    public ShelfShareChange(PgShelves shelves, ShelfViewers viewers) {
        this.shelves = shelves;
        this.viewers = viewers;
    }

    static String payload(UUID shelf, String principal, String role, CallNumber home) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("shelf", shelf.toString());
        p.put("principal", principal);
        p.put("role", role);
        if (home != null) {
            p.put("scope", home.toString());
        }
        return json(p);
    }

    @Override
    public String kind() {
        return ShelfVocabulary.SHARE_CHANGE;
    }

    @Override
    public String approvePermission() {
        return ShelfVocabulary.SHARE;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        JsonNode s = read(payloadJson).get("scope");
        return s == null ? null : CallNumber.parse(s.asText());
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        return Optional.of(read(payloadJson).path("principal").asText());
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        JsonNode p = read(payloadJson);
        PgShelves.Facts f = facts(c, p);
        String who = p.path("principal").asText(), role = p.path("role").asText();
        String kind = principalState(c, who);
        if (kind.equals("missing") || kind.startsWith("false") || kind.endsWith("SERVICE")) {
            throw new IllegalArgumentException("there is no active principal " + who + ".");
        }
        Map<String, Object> before = new LinkedHashMap<>(), after = new LinkedHashMap<>();
        before.put("shelf", f.name());
        before.put("principal", who);
        after.putAll(before);
        after.put("role", role);
        return new Description("Share " + (f.kind().equals("SHELF") ? "the Shelf " : "the Study Table ") + f.name() + " with " + who + " (" + role + ").",
                json(Map.of("before", before, "after", after)));
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        JsonNode p = read(payloadJson);
        return Hashes.sha256(shelves.basis(c, shelf(p)) + ":" + principalState(c, p.path("principal").asText()));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        JsonNode p = read(payloadJson);
        PgShelves.Facts f = facts(c, p);
        if (!Objects.equals(f.home(), scope(payloadJson))) {
            throw new IllegalStateException("The shelf's home is not the one approved.");
        }
        String who = p.path("principal").asText();
        if (!principalState(c, who).startsWith("true")) {
            throw new IllegalStateException("The grantee is no longer active.");
        }
        shelves.applyShare(c, shelf(p), viewers.grantee(who), p.path("role").asText(), ChangeHandler.applying(c).proposer(),
                ChangeHandler.applying(c).changeId());
    }

    private PgShelves.Facts facts(Connection c, JsonNode p) throws SQLException {
        PgShelves.Facts f = shelves.facts(c, shelf(p));
        if (f == null) {
            throw new IllegalArgumentException("there is no shelf " + p.path("shelf").asText() + ".");
        }
        return f;
    }

    private static String principalState(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT active, kind FROM principals WHERE principal_id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getBoolean(1) + ":" + rs.getString(2) : "missing";
            }
        }
    }

    private static UUID shelf(JsonNode p) {
        return UUID.fromString(p.path("shelf").asText());
    }

    static JsonNode read(String payloadJson) {
        try {
            JsonNode p = JSON.readTree(payloadJson);
            if (p == null || !p.isObject() || !p.path("shelf").isTextual()) {
                throw new IllegalArgumentException("A shelf change names its shelf.");
            }
            return p;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("A shelf change is a JSON object.");
        }
    }

    static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
