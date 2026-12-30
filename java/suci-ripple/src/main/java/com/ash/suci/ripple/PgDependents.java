// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import com.ash.suci.diff.DiffItem;
import com.ash.suci.diff.Ref;
import com.ash.suci.diff.Section;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.model.TermIds;
import com.ash.suci.persistence.ReaderSql;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * {@link Dependents} on PostgreSQL: one hop, current Editions only ({@link ReaderSql#publishedNow}: the Edition readers see of each
 * dependent now), never the source Volume itself.
 * <ul>
 * <li><b>Quotes.</b> For each changed or removed number, its old fact (side a, the previous card): another Volume's fact with the same
 * concept, the same subject when both have one, the same kind, unit and currency, and the same value, upper value and date. A fact with no
 * concept, or with no value and no date, ripples nothing.</li>
 * <li><b>Citations.</b> Another Volume's Edition graph with a statement whose object is the source Volume (an IRI that is the Edition IRI of
 * any of its Editions, or that IRI without its {@code @version}), for every changed item; or whose object is an entity (an IRI) that a changed
 * or removed statement of the previous Edition names and that the new Edition no longer states as subject or object, for the items naming it.</li>
 * <li><b>Pins.</b> A current Shelf member pinned to the previous Edition: an edge about the source Volume, with its Shelf, for every changed
 * item. Members that follow the newest Edition need nothing.</li>
 * </ul>
 * Edges are merged per (dependent, kind, Shelf) and given in node id order, hidden ones included. It writes nothing and keeps no state.
 */
public final class PgDependents implements Dependents {

    private record Key(UUID node, TaskKind kind, UUID shelf) {
    }

    private static final Comparator<Key> ORDER = Comparator.comparing(Key::node, RippleSql.UUID_ORDER).thenComparing(Key::kind)
            .thenComparing(k -> k.shelf() == null ? new UUID(0, 0) : k.shelf(), RippleSql.UUID_ORDER);

    /** One edge being gathered. */
    private static final class Gather {
        final UUID card;
        final Set<TaskDetail.Item> items = new LinkedHashSet<>();
        final Set<TaskDetail.FactKey> facts = new LinkedHashSet<>();
        final Set<Ref.Quad> quads = new LinkedHashSet<>();

        Gather(UUID card) {
            this.card = card;
        }
    }

    @Override
    public List<Edge> of(Connection c, RippleRun run, List<DiffItem> changed, int most) throws SQLException {
        List<DiffItem> rippling = changed.stream().filter(DiffItem::ripples).toList();
        if (rippling.isEmpty() || most <= 0) {
            return List.of();
        }
        UUID source = volumeOf(c, run.card());
        Map<Key, Gather> edges = new TreeMap<>(ORDER);
        quotes(c, run, source, rippling, most, edges);
        citations(c, run, source, rippling, most, edges);
        pins(c, run, source, rippling, edges);
        List<Edge> out = new ArrayList<>();
        for (Map.Entry<Key, Gather> e : edges.entrySet()) {
            if (out.size() == most) {
                break;
            }
            Key k = e.getKey();
            Gather g = e.getValue();
            out.add(new Edge(k.kind(), k.node(), k.shelf(), g.card, List.copyOf(g.items), List.copyOf(g.facts), List.copyOf(g.quads)));
        }
        return out;
    }

    private static UUID volumeOf(Connection c, UUID card) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT volume_node_id FROM catalog_cards WHERE card_id = ?")) {
            ps.setObject(1, card);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("The ripple's Edition is not in the catalogue.");
                }
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static TaskDetail.Item item(DiffItem d) {
        return new TaskDetail.Item(d.section(), d.ordinal());
    }

    /** Adds to the edge of this key, unless {@code most} distinct dependents of this kind of search are already held and this is a new one. */
    private static Gather gather(Map<Key, Gather> edges, Set<UUID> seen, int most, Key key, UUID card) {
        Gather g = edges.get(key);
        if (g != null) {
            return g;
        }
        if (!seen.contains(key.node()) && seen.size() >= most) {
            return null;
        }
        seen.add(key.node());
        g = new Gather(card);
        edges.put(key, g);
        return g;
    }

    /**
     * A fact's subject as the quote rule reads it (SQL over fact {@code f} and its card {@code cc}): null when there is none, or when it is local
     * to its own Edition (the Dock mints a table row's subject as {@code <edition_graph_uri>#<row>}), else the subject.
     */
    static String global(String f, String cc) {
        return "(CASE WHEN " + f + ".subject_iri IS NULL OR starts_with(" + f + ".subject_iri, " + cc + ".edition_graph_uri || '#') THEN NULL ELSE "
                + f + ".subject_iri END)";
    }

    private static void quotes(Connection c, RippleRun run, UUID source, List<DiffItem> rippling, int most, Map<Key, Gather> edges) throws SQLException {
        List<Integer> items = new ArrayList<>(), tiers = new ArrayList<>(), ordinals = new ArrayList<>();
        Map<Integer, DiffItem> byOrdinal = new HashMap<>();
        for (DiffItem d : rippling) {
            if (d.section() == Section.NUMBERS && d.a() instanceof Ref.Fact f) {
                items.add(d.ordinal());
                tiers.add(f.tier());
                ordinals.add(f.ordinal());
                byOrdinal.put(d.ordinal(), d);
            }
        }
        if (items.isEmpty()) {
            return;
        }
        // ordered by dependent, so the first `most` dependents are the first `most` in node id order
        try (PreparedStatement ps = c.prepareStatement("SELECT cc.volume_node_id, f.card_id, f.tier, f.ordinal, i.item "
                + "FROM unnest(?::int[], ?::int[], ?::int[]) AS i(item, tier, ord) "
                + "JOIN facts o ON o.card_id = ? AND o.tier = i.tier AND o.ordinal = i.ord "
                + "JOIN catalog_cards oc ON oc.card_id = o.card_id "
                + "JOIN facts f ON f.concept_iri = o.concept_iri AND f.kind = o.kind AND f.currency IS NOT DISTINCT FROM o.currency "
                + "AND f.unit_ucum IS NOT DISTINCT FROM o.unit_ucum "
                + "AND f.value IS NOT DISTINCT FROM o.value AND f.value_hi IS NOT DISTINCT FROM o.value_hi AND f.value_date IS NOT DISTINCT FROM o.value_date "
                + "JOIN catalog_cards cc ON cc.card_id = f.card_id "
                // §3.1's subject clause, with a subject minted inside its own Edition (<edition graph>#...) counted as no subject: it names
                // nothing another Volume could name (leakage v10 review, ruling 3)
                + "WHERE (" + global("o", "oc") + " IS NULL OR " + global("f", "cc") + " IS NULL OR " + global("f", "cc") + " = " + global("o", "oc") + ") "
                + "AND o.concept_iri IS NOT NULL AND (o.value IS NOT NULL OR o.value_date IS NOT NULL) AND cc.volume_node_id <> ? AND "
                + ReaderSql.publishedNow("f") + " ORDER BY cc.volume_node_id, f.card_id, f.tier, f.ordinal, i.item")) {
            ps.setArray(1, c.createArrayOf("integer", items.toArray()));
            ps.setArray(2, c.createArrayOf("integer", tiers.toArray()));
            ps.setArray(3, c.createArrayOf("integer", ordinals.toArray()));
            ps.setObject(4, run.previousCard());
            ps.setObject(5, source);
            Set<UUID> seen = new LinkedHashSet<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID node = rs.getObject(1, UUID.class), card = rs.getObject(2, UUID.class);
                    Gather g = gather(edges, seen, most, new Key(node, TaskKind.QUOTE, null), card);
                    if (g == null) {
                        break;
                    }
                    g.facts.add(new TaskDetail.FactKey(card, rs.getInt(3), rs.getInt(4)));
                    g.items.add(item(byOrdinal.get(rs.getInt(5))));
                }
            }
        }
    }

    private static void citations(Connection c, RippleRun run, UUID source, List<DiffItem> rippling, int most, Map<Key, Gather> edges) throws SQLException {
        Set<Long> volumeTerms = volumeTerms(c, source, run.card());
        Map<Long, Set<TaskDetail.Item>> entityItems = entities(c, run, rippling);
        Set<Long> objects = new LinkedHashSet<>(volumeTerms);
        objects.addAll(entityItems.keySet());
        if (objects.isEmpty()) {
            return;
        }
        List<TaskDetail.Item> all = rippling.stream().map(PgDependents::item).toList();
        try (PreparedStatement ps = c.prepareStatement("SELECT cc.volume_node_id, g.card_id, q.g, q.s, q.p, q.o FROM rdf_quads q "
                + "JOIN rdf_graphs g ON g.graph_id = q.g JOIN catalog_cards cc ON cc.card_id = g.card_id "
                + "WHERE q.o = ANY (?::bigint[]) AND q.tx_to IS NULL AND g.tier = 'EDITION' AND g.dropped_at IS NULL AND cc.volume_node_id <> ? AND "
                + ReaderSql.publishedNow("g") + " ORDER BY cc.volume_node_id, q.g, q.s, q.p, q.o")) {
            ps.setArray(1, c.createArrayOf("bigint", objects.toArray()));
            ps.setObject(2, source);
            Set<UUID> seen = new LinkedHashSet<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID node = rs.getObject(1, UUID.class), card = rs.getObject(2, UUID.class);
                    Gather g = gather(edges, seen, most, new Key(node, TaskKind.CITATION, null), card);
                    if (g == null) {
                        break;
                    }
                    long o = rs.getLong(6);
                    g.quads.add(new Ref.Quad(rs.getLong(3), rs.getLong(4), rs.getLong(5), o));
                    if (volumeTerms.contains(o)) {
                        g.items.addAll(all);
                    }
                    g.items.addAll(entityItems.getOrDefault(o, Set.of()));
                }
            }
        }
    }

    static final String RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";

    /** The term id of an IRI, or null when it is no term. */
    private static Long term(Connection c, String iri) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT term_id FROM rdf_terms WHERE term_hash = decode(?, 'hex')")) {
            ps.setString(1, HexFormat.of().formatHex(TermIds.hash(new Term.Iri(iri))));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    /**
     * The term ids of the source Volume's IRIs, as far as they are terms at all: the IRI of every Edition up to the previous one (below the run's
     * card), and each without its {@code @version}. The new Edition's own {@code @n} is left out: a dependent that already cites it is not stale
     * (review L4). The IRIs are the percent-encoded form the catalogue stores in {@code edition_graph_uri}.
     */
    private static Set<Long> volumeTerms(Connection c, UUID source, UUID card) throws SQLException {
        Set<String> iris = new LinkedHashSet<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT p.edition_graph_uri FROM catalog_cards p WHERE p.volume_node_id = ? "
                + "AND p.version_num < (SELECT n.version_num FROM catalog_cards n WHERE n.card_id = ?) ORDER BY p.version_num")) {
            ps.setObject(1, source);
            ps.setObject(2, card);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String iri = rs.getString(1);
                    iris.add(iri);
                    iris.add(iri.replaceFirst("@[0-9]+$", ""));
                }
            }
        }
        List<String> hashes = new ArrayList<>();
        for (String iri : iris) {
            hashes.add(HexFormat.of().formatHex(TermIds.hash(new Term.Iri(iri))));
        }
        Set<Long> out = new LinkedHashSet<>();
        if (hashes.isEmpty()) {
            return out;
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT term_id FROM rdf_terms WHERE term_hash = ANY (SELECT decode(h, 'hex') FROM unnest(?::text[]) h) ORDER BY 1")) {
            ps.setArray(1, RippleSql.texts(c, hashes));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getLong(1));
                }
            }
        }
        return out;
    }

    /**
     * The entities (IRIs) that a changed or removed statement of the previous Edition names as subject or object and that the new Edition no
     * longer states as subject or object, each with the items naming it.
     */
    private static Map<Long, Set<TaskDetail.Item>> entities(Connection c, RippleRun run, List<DiffItem> rippling) throws SQLException {
        Map<Long, Set<TaskDetail.Item>> named = new HashMap<>();
        Long type = term(c, RDF_TYPE);
        for (DiffItem d : rippling) {
            if (d.section() == Section.TRIPLES && d.a() instanceof Ref.Quad q) {
                named.computeIfAbsent(q.subject(), x -> new LinkedHashSet<>()).add(item(d));
                if (type == null || q.predicate() != type) {
                    // the class of an rdf:type statement is no entity: removing the last "x a C" would flag every Volume with a C (review L8)
                    named.computeIfAbsent(q.object(), x -> new LinkedHashSet<>()).add(item(d));
                }
            }
        }
        Map<Long, Set<TaskDetail.Item>> out = new TreeMap<>();
        if (named.isEmpty()) {
            return out;
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT t.term_id FROM rdf_terms t WHERE t.term_id = ANY (?::bigint[]) AND t.kind = 1 "
                + "AND NOT EXISTS (SELECT 1 FROM rdf_graphs g JOIN rdf_quads q ON q.g = g.graph_id AND q.tx_to IS NULL "
                + "WHERE g.card_id = ? AND g.tier = 'EDITION' AND g.dropped_at IS NULL AND q.s = t.term_id) "
                + "AND NOT EXISTS (SELECT 1 FROM rdf_graphs g JOIN rdf_quads q ON q.g = g.graph_id AND q.tx_to IS NULL "
                + "WHERE g.card_id = ? AND g.tier = 'EDITION' AND g.dropped_at IS NULL AND q.o = t.term_id) ORDER BY 1")) {
            ps.setArray(1, c.createArrayOf("bigint", named.keySet().toArray()));
            ps.setObject(2, run.card());
            ps.setObject(3, run.card());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long t = rs.getLong(1);
                    out.put(t, named.get(t));
                }
            }
        }
        return out;
    }

    private static void pins(Connection c, RippleRun run, UUID source, List<DiffItem> rippling, Map<Key, Gather> edges) throws SQLException {
        List<TaskDetail.Item> all = rippling.stream().map(PgDependents::item).toList();
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT m.shelf_id FROM shelf_members m WHERE m.node_id = ? AND m.pinned_card = ? "
                + "AND m.tx_to IS NULL AND m.valid_from <= now() AND (m.valid_to IS NULL OR m.valid_to > now()) ORDER BY 1")) {
            ps.setObject(1, source);
            ps.setObject(2, run.previousCard());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Gather g = new Gather(run.previousCard());
                    g.items.addAll(all);
                    edges.put(new Key(source, TaskKind.PIN, rs.getObject(1, UUID.class)), g);
                }
            }
        }
    }
}
