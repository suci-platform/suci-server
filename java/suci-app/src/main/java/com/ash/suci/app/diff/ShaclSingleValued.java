// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.diff;

import com.ash.suci.diff.SideReader;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.RiotException;
import org.apache.jena.sparql.graph.GraphFactory;

/**
 * The predicates an ontology Edition's shapes limit to one value, read from its SHACL ({@code ontology_editions.shacl}): the path of a
 * property shape ({@code sh:property}) whose {@code sh:maxCount} is 1. Shapes nested in {@code sh:or}, {@code sh:not} and the like are
 * conditions, not limits, so only direct property shapes count.
 *
 * <ul>
 * <li>A predicate limited under one class and not under another is many-valued: a CHANGED row is only claimed where the ontology promises
 * one value, so the conservative reading is "many".</li>
 * <li>Across several bound ontologies the same rule holds: single in one and unlimited in another is many.</li>
 * <li>A SHACL text that does not parse limits nothing (the pair then shows a removal and an addition, which is never wrong).</li>
 * </ul>
 * An ontology Edition never changes, so what one says is kept (bounded) and shared by every thread.
 */
final class ShaclSingleValued implements SideReader.SingleValued {

    static final String SH = "http://www.w3.org/ns/shacl#";
    static final int MOST_KEPT = 1024;
    private static final Node PROPERTY = NodeFactory.createURI(SH + "property"), PATH = NodeFactory.createURI(SH + "path"),
            MAX = NodeFactory.createURI(SH + "maxCount");

    /** What one ontology Edition says: the paths limited to one value, and the paths some shape leaves unlimited. */
    record Limits(Set<String> single, Set<String> many) {
    }

    private final DataSource ds;
    private final Map<String, Limits> kept = new ConcurrentHashMap<>();

    ShaclSingleValued(DataSource ds) {
        this.ds = ds;
    }

    @Override
    public Set<String> predicates(List<String> ontologyVersions) {
        Set<String> single = new HashSet<>(), many = new HashSet<>();
        for (String v : ontologyVersions) {
            Limits l = limits(v);
            single.addAll(l.single());
            many.addAll(l.many());
        }
        single.removeAll(many);
        return Set.copyOf(single);
    }

    private Limits limits(String version) {
        Limits l = kept.get(version);
        if (l != null) {
            return l;
        }
        l = of(read(version));
        if (kept.size() >= MOST_KEPT) {
            kept.clear();
        }
        kept.put(version, l);
        return l;
    }

    private String read(String version) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT shacl FROM ontology_editions WHERE version_iri = ?")) {
            ps.setString(1, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The ontology's shapes could not be read.", e);
        }
    }

    /** The limits one SHACL text states. */
    static Limits of(String turtle) {
        if (turtle == null || turtle.isBlank()) {
            return new Limits(Set.of(), Set.of());
        }
        Graph g = GraphFactory.createDefaultGraph();
        try {
            RDFParser.create().fromString(turtle).lang(Lang.TURTLE).parse(g);
        } catch (RiotException e) {
            return new Limits(Set.of(), Set.of());
        }
        Set<String> single = new HashSet<>(), many = new HashSet<>();
        g.find(Node.ANY, PROPERTY, Node.ANY).forEachRemaining(t -> {
            Node shape = t.getObject();
            List<Node> paths = g.find(shape, PATH, Node.ANY).mapWith(x -> x.getObject()).toList();
            if (paths.size() != 1 || !paths.getFirst().isURI()) {
                return;                                                   // a path expression is not one predicate
            }
            String p = paths.getFirst().getURI();
            List<Node> max = g.find(shape, MAX, Node.ANY).mapWith(x -> x.getObject()).toList();
            boolean one = max.size() == 1 && max.getFirst().isLiteral() && "1".equals(max.getFirst().getLiteralLexicalForm().strip());
            (one ? single : many).add(p);
        });
        return new Limits(Set.copyOf(single), Set.copyOf(many));
    }
}
