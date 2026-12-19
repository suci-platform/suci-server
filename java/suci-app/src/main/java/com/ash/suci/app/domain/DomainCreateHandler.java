// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.domain;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * {@code graph.domain.create}: defines a Domain KG at a Directory node, with its first routes. A KG widens what readers of that subtree
 * can query as one graph, so a second person approves it (maker-checker, Sprint 9). Payload: see {@link DomainChanges}.
 */
@Component
public class DomainCreateHandler implements ChangeHandler {

    public static final String KIND = "graph.domain.create";
    /** The permission a proposer holds at the node. */
    public static final String PERMISSION = DomainChanges.PERMISSION;

    @Override
    public String proposePermission() {
        return PERMISSION;
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public CallNumber scope(String payloadJson) {
        return DomainChanges.parse(payloadJson, true).node();
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        DomainChanges.parse(payloadJson, true);
        return Optional.empty();                         // it concerns no one principal
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        DomainChanges.Payload p = check(c, payloadJson);
        Map<String, Object> after = new TreeMap<>();
        after.put("kg", p.iri());
        after.put("displayName", p.displayName());
        after.put("node", p.node().toString());
        after.put("routes", p.routes());
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("before", null);
        diff.put("after", after);
        String routes = p.routes().size() == 1 ? "1 ontology" : p.routes().size() + " ontologies";
        return new Description("Define the Domain KG " + p.iri() + " (" + p.displayName() + ") at " + p.node() + ", routing " + routes + ".",
                DomainChanges.json(diff));
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        DomainChanges.Payload p = DomainChanges.parse(payloadJson, true);
        Map<String, Object> b = new TreeMap<>();
        b.put("slugTaken", DomainChanges.slugTaken(c, p.slug()));
        b.put("node", DomainChanges.node(c, p.node()).map(UUID::toString).orElse(null));
        return DomainChanges.sha256(DomainChanges.json(b));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        DomainChanges.Payload p = check(c, payloadJson);
        String[] change = DomainChanges.applying(c, KIND, payloadJson)
                .orElseThrow(() -> new IllegalStateException("The change being applied is not on record."));
        UUID node = DomainChanges.node(c, p.node()).orElseThrow();
        UUID kgId;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO domain_kgs (slug, iri, display_name, node_id, created_by, change_id) "
                + "VALUES (?, ?, ?, ?, ?, ?::uuid) RETURNING kg_id")) {
            ps.setString(1, p.slug());
            ps.setString(2, p.iri());
            ps.setString(3, p.displayName());
            ps.setObject(4, node);
            ps.setString(5, change[1]);
            ps.setString(6, change[0]);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                kgId = rs.getObject(1, UUID.class);
            }
        }
        DomainRouteHandler.insertRoutes(c, kgId, p.routes(), change[0]);
    }

    /** The payload, checked against the database: a free slug, an existing node, published ontologies. */
    private static DomainChanges.Payload check(Connection c, String payloadJson) throws SQLException {
        DomainChanges.Payload p = DomainChanges.parse(payloadJson, true);
        if (DomainChanges.node(c, p.node()).isEmpty()) {
            throw new IllegalArgumentException("There is no node " + p.node() + ".");
        }
        if (DomainChanges.slugTaken(c, p.slug())) {
            // slugs are one namespace for the whole installation: the sentence says nothing of where, or whether, the slug is in use
            throw new IllegalStateException("The Domain KG slug " + p.slug() + " cannot be used; choose another.");
        }
        DomainChanges.ontologiesExist(c, p.routes());
        return p;
    }
}
