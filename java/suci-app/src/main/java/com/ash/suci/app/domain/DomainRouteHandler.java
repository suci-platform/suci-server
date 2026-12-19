// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.domain;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.change.ChangeHandler;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * {@code graph.domain.route}: a Domain KG's routes become exactly the ontologies named. Routes decide which statements of later Editions
 * reach the KG, so a second person approves the change. Routes are closed in transaction time, never deleted, so what a KG routed at any
 * time stays answerable; Editions already routed keep their slices (a slice is the Edition's, and goes with it). Payload: see
 * {@link DomainChanges}.
 */
@Component
public class DomainRouteHandler implements ChangeHandler {

    public static final String KIND = "graph.domain.route";
    /** The permission a proposer holds at the KG's node. */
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
        return DomainChanges.parse(payloadJson, false).node();
    }

    @Override
    public Optional<String> subject(String payloadJson) {
        DomainChanges.parse(payloadJson, false);
        return Optional.empty();
    }

    @Override
    public Description describe(Connection c, String payloadJson) throws SQLException {
        DomainChanges.Payload p = DomainChanges.parse(payloadJson, false);
        DomainChanges.Kg kg = kg(c, p, false);
        List<String> before = DomainChanges.routes(c, kg.kgId());
        if (before.equals(p.routes())) {
            throw new IllegalArgumentException("The Domain KG " + p.iri() + " routes exactly these ontologies already.");
        }
        DomainChanges.ontologiesExist(c, p.routes());
        List<String> added = new ArrayList<>(p.routes());
        added.removeAll(before);
        List<String> removed = new ArrayList<>(before);
        removed.removeAll(p.routes());
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("before", Map.of("kg", p.iri(), "routes", before));
        diff.put("after", Map.of("kg", p.iri(), "routes", p.routes()));
        return new Description("Change the routes of the Domain KG " + p.iri() + ": add " + added.size() + ", remove " + removed.size() + ".",
                DomainChanges.json(diff));
    }

    @Override
    public String basis(Connection c, String payloadJson) throws SQLException {
        DomainChanges.Payload p = DomainChanges.parse(payloadJson, false);
        Map<String, Object> b = new TreeMap<>();
        Optional<DomainChanges.Kg> kg = DomainChanges.kg(c, p.slug(), false);
        b.put("kg", kg.map(k -> k.kgId().toString()).orElse(null));
        b.put("kgNode", kg.map(k -> k.nodeId().toString()).orElse(null));
        b.put("node", DomainChanges.node(c, p.node()).map(UUID::toString).orElse(null));
        b.put("routes", kg.isEmpty() ? List.of() : DomainChanges.routes(c, kg.get().kgId()));
        return DomainChanges.sha256(DomainChanges.json(b));
    }

    @Override
    public void apply(Connection c, String payloadJson, String approver) throws SQLException {
        DomainChanges.Payload p = DomainChanges.parse(payloadJson, false);
        DomainChanges.Kg kg = kg(c, p, true);                // locked: two route changes of one KG apply one after the other
        DomainChanges.ontologiesExist(c, p.routes());
        String change = DomainChanges.applying(c, KIND, payloadJson)
                .orElseThrow(() -> new IllegalStateException("The change being applied is not on record."))[0];
        try (PreparedStatement ps = c.prepareStatement("UPDATE domain_routes SET tx_to = now() WHERE kg_id = ? AND tx_to IS NULL "
                + "AND NOT (ontology_iri = ANY(?))")) {
            ps.setObject(1, kg.kgId());
            ps.setArray(2, c.createArrayOf("text", p.routes().toArray()));
            ps.executeUpdate();
        }
        List<String> kept = DomainChanges.routes(c, kg.kgId());
        List<String> added = new ArrayList<>(p.routes());
        added.removeAll(kept);
        insertRoutes(c, kg.kgId(), added, change);
    }

    /**
     * The current KG of the payload's slug, defined at the payload's node. A KG elsewhere and no KG at all get the same sentence, so a
     * proposer learns nothing about KGs at nodes they did not name.
     */
    private static DomainChanges.Kg kg(Connection c, DomainChanges.Payload p, boolean lock) throws SQLException {
        java.util.Optional<DomainChanges.Kg> kg = DomainChanges.kg(c, p.slug(), lock);
        if (kg.isEmpty() || !DomainChanges.node(c, p.node()).map(kg.get().nodeId()::equals).orElse(false)) {
            throw new IllegalArgumentException("There is no Domain KG " + p.slug() + " at " + p.node() + ".");
        }
        return kg.get();
    }

    static void insertRoutes(Connection c, UUID kgId, List<String> routes, String changeId) throws SQLException {
        if (routes.isEmpty()) {
            return;
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO domain_routes (kg_id, ontology_iri, change_id) SELECT ?, o, ?::uuid FROM unnest(?::text[]) o")) {
            ps.setObject(1, kgId);
            ps.setString(2, changeId);
            ps.setArray(3, c.createArrayOf("text", routes.toArray()));
            ps.executeUpdate();
        }
    }
}
