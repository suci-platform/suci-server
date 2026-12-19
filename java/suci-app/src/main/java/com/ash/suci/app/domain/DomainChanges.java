// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.domain;

import com.ash.suci.core.CallNumber;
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
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * What the two Domain KG change kinds share: reading their payloads, the state they change, and finding the change being applied.
 *
 * <p>Payloads (canonical JSON, never altered once proposed):
 * <ul>
 * <li>{@code graph.domain.create}: {@code {slug, displayName, node, routes?:[ontologyIri]}}: defines {@code urn:kg:<slug>} at the
 * Directory node {@code node} (a Call Number), with these routes;</li>
 * <li>{@code graph.domain.route}: {@code {slug, node, routes:[ontologyIri]}}: the KG's routes become exactly these. {@code node} is where
 * the KG is defined (the approver needs change.approve covering it); a KG at another node is refused.</li>
 * </ul>
 * Both need {@link #PERMISSION} at the node to propose.
 */
final class DomainChanges {

    /** The permission a proposer of either kind holds at the KG's node. */
    static final String PERMISSION = "graph.manage";

    static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    static final int MAX_ROUTES = 64;
    static final int MAX_NAME = 200;

    static final ObjectMapper JSON = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private DomainChanges() {
    }

    /** A payload, read and checked: {@code displayName} is null for a route change. */
    record Payload(String slug, String displayName, CallNumber node, List<String> routes) {
        String iri() {
            return "urn:kg:" + slug;
        }
    }

    static Payload parse(String payloadJson, boolean create) {
        JsonNode p;
        try {
            p = JSON.readTree(payloadJson);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("The change is not JSON.");
        }
        if (p == null || !p.isObject()) {
            throw new IllegalArgumentException("The change is a JSON object.");
        }
        Set<String> known = create ? Set.of("slug", "displayName", "node", "routes") : Set.of("slug", "node", "routes");
        for (Iterator<String> it = p.fieldNames(); it.hasNext(); ) {
            String f = it.next();
            if (!known.contains(f)) {
                throw new IllegalArgumentException("The change has a field it does not take: " + f + ".");
            }
        }
        String slug = text(p, "slug");
        if (slug == null || !SLUG.matcher(slug).matches() || slug.equals("mentions")) {
            throw new IllegalArgumentException("A Domain KG's slug is 1 to 63 lower-case letters, digits and hyphens, not starting with a hyphen, "
                    + "and not mentions.");
        }
        String name = null;
        if (create) {
            name = text(p, "displayName");
            if (name == null || name.isBlank() || name.length() > MAX_NAME) {
                throw new IllegalArgumentException("A Domain KG has a display name of at most " + MAX_NAME + " characters.");
            }
            name = name.strip();
        }
        String nodeText = text(p, "node");
        CallNumber node;
        try {
            node = nodeText == null ? null : CallNumber.parse(nodeText);
        } catch (RuntimeException e) {
            node = null;
        }
        if (node == null) {
            throw new IllegalArgumentException("A Domain KG is defined at a Directory node, named by its Call Number.");
        }
        JsonNode r = p.get("routes");
        if (r == null && !create || r != null && !r.isArray()) {
            throw new IllegalArgumentException("The routes are a list of ontology IRIs.");
        }
        TreeSet<String> routes = new TreeSet<>();
        if (r != null) {
            for (JsonNode o : r) {
                if (!o.isTextual() || o.asText().isBlank() || o.asText().length() > 2048 || !o.asText().contains(":")) {
                    throw new IllegalArgumentException("The routes are a list of ontology IRIs.");
                }
                routes.add(o.asText());
            }
        }
        if (routes.size() > MAX_ROUTES) {
            throw new IllegalArgumentException("A Domain KG routes at most " + MAX_ROUTES + " ontologies.");
        }
        return new Payload(slug, name, node, List.copyOf(routes));
    }

    private static String text(JsonNode p, String field) {
        JsonNode v = p.get(field);
        return v != null && v.isTextual() ? v.asText() : null;
    }

    /** The node's id, if a node has that Call Number now. */
    static Optional<UUID> node(Connection c, CallNumber cn) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT node_id FROM library_nodes WHERE ltree_path = ?::ltree")) {
            ps.setString(1, cn.ltree());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getObject(1, UUID.class)) : Optional.empty();
            }
        }
    }

    /** Whether the slug was ever given (a slug is never given again: slices carry it in their IRIs). */
    static boolean slugTaken(Connection c, String slug) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM domain_kgs WHERE slug = ?")) {
            ps.setString(1, slug);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** A current KG: its id and its node. */
    record Kg(UUID kgId, UUID nodeId) {
    }

    static Optional<Kg> kg(Connection c, String slug, boolean lock) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT kg_id, node_id FROM domain_kgs WHERE slug = ? AND tx_to IS NULL" + (lock ? " FOR UPDATE" : ""))) {
            ps.setString(1, slug);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new Kg(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class))) : Optional.empty();
            }
        }
    }

    /** The KG's current routes, sorted. */
    static List<String> routes(Connection c, UUID kgId) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT ontology_iri FROM domain_routes WHERE kg_id = ? AND tx_to IS NULL ORDER BY ontology_iri")) {
            ps.setObject(1, kgId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    /**
     * Refuses a route to an ontology that has no published Edition: such a route could never take a statement. Naming the IRI tells the
     * proposer nothing new: every signed-in user lists the published ontologies ({@code GET /api/v1/ontologies}).
     */
    static void ontologiesExist(Connection c, List<String> routes) throws SQLException {
        if (routes.isEmpty()) {
            return;
        }
        Set<String> found = new TreeSet<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT ontology_iri FROM ontology_editions WHERE ontology_iri = ANY(?)")) {
            ps.setArray(1, c.createArrayOf("text", routes.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found.add(rs.getString(1));
                }
            }
        }
        for (String r : routes) {
            if (!found.contains(r)) {
                throw new IllegalArgumentException("There is no published ontology " + r + ".");
            }
        }
    }

    /**
     * The change this transaction is applying: the {@code admin_changes} row of this kind and payload that this transaction locked or
     * updated (the engine holds it {@code FOR UPDATE} while it applies), else the one such change still waiting. Its proposer is the KG's
     * {@code created_by}, and its id is recorded on the rows it writes.
     */
    static Optional<String[]> applying(Connection c, String kind, String payloadJson) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT change_id::text, proposed_by FROM admin_changes WHERE kind = ? AND payload = ?::jsonb "
                + "AND (xmin = pg_current_xact_id()::xid OR xmax = pg_current_xact_id()::xid)")) {
            ps.setString(1, kind);
            ps.setString(2, payloadJson);
            List<String[]> rows = rows(ps);
            if (rows.size() == 1) {
                return Optional.of(rows.getFirst());
            }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT change_id::text, proposed_by FROM admin_changes WHERE kind = ? AND payload = ?::jsonb "
                + "AND state IN ('PROPOSED', 'APPROVED')")) {
            ps.setString(1, kind);
            ps.setString(2, payloadJson);
            List<String[]> rows = rows(ps);
            return rows.size() == 1 ? Optional.of(rows.getFirst()) : Optional.empty();
        }
    }

    private static List<String[]> rows(PreparedStatement ps) throws SQLException {
        List<String[]> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new String[] {rs.getString(1), rs.getString(2)});
            }
        }
        return out;
    }

    static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
